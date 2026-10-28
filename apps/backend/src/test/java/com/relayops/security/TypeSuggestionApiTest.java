package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.cstype.TypeSuggestions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 상담 유형 예측·직원 확정 기록(설계서 5부 3장 "Java 쪽 예측·확정 기록"). 두 스택 입력 요약값 일치, 응답 대조, 그림자 숨김,
 * 늦은 예측 STALE, 확정 ACCEPTED·MODIFIED·MANUAL, 원천 판 충돌 409, 역할·담당 범위. 분류기는 시험용(실제 호출 없음).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class TypeSuggestionApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String MODEL = "cstype-char_tfidf_lr-20261026-3845fdcf";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired TypeSuggestions suggestions;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        db.update("UPDATE ml_model_versions SET stage = 'SUGGEST' WHERE model_version = ?", MODEL);
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    long conversation(String assignee, String... customerTexts) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "type-" + System.nanoTime());
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, assigned_user_id) VALUES (?, ?, '합성', ?) RETURNING id""",
                Long.class, orgA, customer, assignee == null ? null : userId(db, assignee));
        for (String text : customerTexts) message(conversation, text);
        return conversation;
    }

    void message(long conversation, String text) {
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?)",
                orgA, conversation, text);
    }

    /** 요청을 그대로 되돌려 주는 시험용 분류기. 입력 요약값은 Python과 같은 규칙으로 계산한다. */
    static TypeSuggestions.Classifier echo(String type) {
        return request -> new TypeSuggestions.Reply(request.requestId(), type, List.of(new TypeSuggestions.Score(type, 0.91)), false, null, MODEL,
                TypeSuggestions.inputHash(request.sourceId(), request.sourceRevision(), request.inputCutoff(), request.texts()), 3.0);
    }

    @Test
    void theInputHashMatchesThePythonSide() {
        assertThat(TypeSuggestions.inputHash("42", 7, "2026-10-26T01:02:03Z", List.of("배송이 \"아직\" 안 와요\n언제 와요?", "tab\there \u0001 끝\\")))
                .isEqualTo("226666915f9cb304f9aa83d319f3443d52c3bd319977bb99aa32306b5508ec3f");
    }

    @Test
    void anAgentSeesTheSuggestionAndRecordsAcceptOrModify() {
        long c = conversation(AGENT, "주문한 지 열흘인데 아직 안 왔어요");
        TypeSuggestions.Outcome stored = suggestions.suggest(orgA, c, echo("B1"));
        assertThat(stored.result()).isEqualTo(TypeSuggestions.Result.STORED);
        Session agent = as(AGENT);
        JsonNode view = agent.http().get("/api/console/conversations/" + c + "/type-suggestion").json();
        System.out.println("[P5-SUGGEST] " + view);
        assertThat(view.get("suggestion").get("suggestedType").asText()).isEqualTo("B1");
        assertThat(view.get("types").size()).as("27종 + 모름").isEqualTo(28);
        assertThat(view.toString()).as("처리 경로는 싣지 않음").doesNotContain("HUMAN_HANDOFF").doesNotContain("AUTO_ANSWER");
        long revision = view.get("sourceRevision").asLong();
        String prediction = view.get("suggestion").get("predictionId").asText();

        HttpProbe.Reply accepted = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B1", "predictionId", prediction, "sourceRevision", revision), CSRF_HEADER, agent.token());
        assertThat(accepted.status()).as(accepted.body()).isEqualTo(201);
        assertThat(accepted.json().get("decision").asText()).isEqualTo("ACCEPTED");
        HttpProbe.Reply modified = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B2", "predictionId", prediction, "sourceRevision", revision, "reason", "택배사 분실 확인"), CSRF_HEADER, agent.token());
        assertThat(modified.json().get("decision").asText()).isEqualTo("MODIFIED");
        assertThat(db.queryForObject("SELECT count(*) FROM ml_type_decisions WHERE conversation_id = ?", Integer.class, c)).isEqualTo(2);

        message(c, "그리고 상자도 찌그러져 있었어요");
        HttpProbe.Reply stale = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B3", "sourceRevision", revision), CSRF_HEADER, agent.token());
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asText()).isEqualTo("STALE_REVISION");
        assertThat(agent.http().get("/api/console/conversations/" + c + "/type-suggestion").json().get("suggestion").isNull())
                .as("새 글이 오면 옛 판 제안은 보이지 않음").isTrue();
        HttpProbe.Reply manual = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B3", "sourceRevision", stale.json().get("details").get("sourceRevision").asLong()), CSRF_HEADER, agent.token());
        assertThat(manual.json().get("decision").asText()).isEqualTo("MANUAL");
    }

    @Test
    void lateOrMismatchedPredictionsDoNotBecomeSuggestions() {
        long changed = conversation(AGENT, "환불이 아직이에요");
        TypeSuggestions.Outcome late = suggestions.suggest(orgA, changed, request -> {
            message(changed, "카드 취소로 받고 싶어요"); // 분류 도중 새 고객 글
            return echo("C4").classify(request);
        });
        assertThat(late.result()).isEqualTo(TypeSuggestions.Result.STALE);

        long decided = conversation(AGENT, "가품 같아요");
        Session agent = as(AGENT);
        long revision = suggestions.currentRevision(orgA, decided);
        TypeSuggestions.Outcome afterDecision = suggestions.suggest(orgA, decided, request -> {
            agent.http().post("/api/console/conversations/" + decided + "/type-decisions",
                    Map.of("type", "E1", "sourceRevision", revision), CSRF_HEADER, agent.token());
            return echo("E1").classify(request);
        });
        assertThat(afterDecision.result()).as("요청 뒤 직원 확정이 있으면 덮지 않음").isEqualTo(TypeSuggestions.Result.STALE);

        long other = conversation(AGENT, "배송비가 두 번 나갔어요");
        assertThat(suggestions.suggest(orgA, other, request -> new TypeSuggestions.Reply(request.requestId(), "B5", List.of(), false, null, MODEL,
                "0".repeat(64), 1)).result()).as("입력 요약값 불일치").isEqualTo(TypeSuggestions.Result.MISMATCH);
        assertThat(suggestions.suggest(orgA, other, request -> new TypeSuggestions.Reply(request.requestId(), "B5", List.of(), false, null,
                "unknown-model", TypeSuggestions.inputHash(request.sourceId(), request.sourceRevision(), request.inputCutoff(), request.texts()), 1))
                .result()).as("허용되지 않은 모델 판").isEqualTo(TypeSuggestions.Result.MISMATCH);
        assertThat(suggestions.suggest(orgA, other, echo("Z9")).result()).as("유형 체계 밖").isEqualTo(TypeSuggestions.Result.MISMATCH);
        assertThat(suggestions.suggest(orgA, other, request -> { throw new IllegalStateException("timeout"); }).result())
                .isEqualTo(TypeSuggestions.Result.CLASSIFIER_FAILED);
        assertThat(db.queryForObject("SELECT count(*) FROM ml_predictions WHERE conversation_id = ?", Integer.class, other)).isZero();
    }

    @Test
    void aStoredSuggestionIsHiddenAndNotAcceptedOnceTheModelLeavesSuggest() {
        long c = conversation(AGENT, "주문한 지 열흘인데 아직 안 왔어요");
        assertThat(suggestions.suggest(orgA, c, echo("B1")).result()).isEqualTo(TypeSuggestions.Result.STORED);
        Session agent = as(AGENT);
        JsonNode view = agent.http().get("/api/console/conversations/" + c + "/type-suggestion").json();
        String prediction = view.get("suggestion").get("predictionId").asText();
        long revision = view.get("sourceRevision").asLong();

        db.update("UPDATE ml_model_versions SET stage = 'SHADOW' WHERE model_version = ?", MODEL);
        assertThat(agent.http().get("/api/console/conversations/" + c + "/type-suggestion").json().get("suggestion").isNull())
                .as("제안을 끈 뒤에는 저장된 제안도 보이지 않음").isTrue();
        HttpProbe.Reply accepted = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B1", "predictionId", prediction, "sourceRevision", revision), CSRF_HEADER, agent.token());
        assertThat(accepted.status()).isEqualTo(422);
        assertThat(accepted.json().get("code").asText()).isEqualTo("PREDICTION_NOT_APPLICABLE");
        HttpProbe.Reply manual = agent.http().post("/api/console/conversations/" + c + "/type-decisions",
                Map.of("type", "B1", "sourceRevision", revision), CSRF_HEADER, agent.token());
        assertThat(manual.status()).as(manual.body()).isEqualTo(201);
        assertThat(manual.json().get("decision").asText()).isEqualTo("MANUAL");
        assertThat(db.queryForObject("SELECT status FROM ml_predictions WHERE id = ?", String.class, Long.parseLong(prediction)))
                .as("예측 이력은 그대로").isEqualTo("SUGGESTED");
    }

    @Test
    void shadowPredictionsAreRecordedButHidden() {
        db.update("UPDATE ml_model_versions SET stage = 'SHADOW' WHERE model_version = ?", MODEL);
        long c = conversation(null, "사이즈가 안 맞아 반품할게요");
        Map<String, Object> seen = new HashMap<>();
        TypeSuggestions.Outcome shadow = suggestions.suggest(orgA, c, request -> {
            seen.put("allowed", request.allowedModelVersions());
            return echo("C1").classify(request);
        });
        assertThat(shadow.status()).isEqualTo("SHADOW");
        assertThat(seen.get("allowed")).isEqualTo(List.of(MODEL));
        Session manager = as(MANAGER);
        assertThat(manager.http().get("/api/console/conversations/" + c + "/type-suggestion").json().get("suggestion").isNull()).isTrue();
        assertThat(as(AGENT).http().get("/api/console/conversations/" + c + "/type-suggestion").status()).as("담당 아님").isEqualTo(404);
        assertThat(as(OWNER).http().get("/api/console/conversations/" + c + "/type-suggestion").status()).isEqualTo(403);

        db.update("UPDATE ml_model_versions SET stage = 'BLOCKED' WHERE model_version = ?", MODEL);
        assertThat(suggestions.suggest(orgA, conversation(null, "x 문의"), echo("C1")).result()).isEqualTo(TypeSuggestions.Result.NO_ALLOWED_MODEL);
    }
}
