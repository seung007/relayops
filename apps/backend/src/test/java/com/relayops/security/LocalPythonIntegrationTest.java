package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.cstype.TypeSuggestions;
import com.relayops.crm.synthetic.LocalPythonClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Java → 로컬 Python 실제 호출(합성 설정 `f0,crm,crm-synthetic`, 부록 B-8 "정책 내용 검증 첫 구현", 5부 3장).
 * 이 시험이 apps/ai를 uvicorn으로 띄운다(유료 LLM 없음, 묶음 모델과 SQLite 색인만). 정책 판 빌드 → 사용 중 판 교체 → 검색 → 관련성 기각 →
 * Java 최종 검사(원문 변경·폐기 거절), 상담 유형 그림자 실행이 승인된 모델 묶음으로 예측을 남기고 직원에게는 보이지 않는지 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"relayops.crm.synthetic.acknowledged=true",
        "relayops.crm.policy-index.initial-delay=PT1H"})
@ActiveProfiles({F0Profile.NAME, "crm", "crm-synthetic"})
@Testcontainers
class LocalPythonIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String TOKEN = "local-synthetic-service-token-0001";
    static Process python;
    static int pythonPort;

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            pythonPort = socket.getLocalPort();
        }
        Path index = Files.createTempDirectory("policy-index").resolve("index.db");
        ProcessBuilder builder = new ProcessBuilder("uv", "run", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(pythonPort))
                .directory(new File("../ai")).redirectErrorStream(true).redirectOutput(Files.createTempFile("python", ".log").toFile());
        builder.environment().put("RELAYOPS_AI_INTERNAL_CREDENTIALS", TOKEN + "=*");
        builder.environment().put("RELAYOPS_POLICY_INDEX_PATH", index.toString());
        python = builder.start();
        long deadline = System.currentTimeMillis() + 60_000;
        while (!healthy()) {
            if (System.currentTimeMillis() > deadline || !python.isAlive()) throw new IllegalStateException("local python did not start");
            Thread.sleep(300);
        }
        registry.add("relayops.ai.base-url", () -> "http://127.0.0.1:" + pythonPort);
        registry.add("relayops.ai.service-token", () -> TOKEN);
    }

    static boolean healthy() {
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + pythonPort + "/health").toURL().openConnection();
            connection.setConnectTimeout(500);
            return connection.getResponseCode() == 200;
        } catch (IOException e) {
            return false;
        }
    }

    @AfterAll
    static void stop() {
        if (python != null) python.destroy();
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired TypeSuggestions suggestions;
    @Autowired LocalPythonClient client;
    @Autowired com.relayops.crm.policy.PolicyWorkflow workflow;
    @Autowired com.relayops.crm.synthetic.ShadowClassifications classifications;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    long policy(String title, String body) {
        long document = db.queryForObject("INSERT INTO policy_documents(organization_id, title) VALUES (?, ?) RETURNING id", Long.class, orgA, title);
        return db.queryForObject("""
                INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, body) VALUES (?, ?, 1, 'APPROVED', now() - interval '1 day', ?)
                RETURNING id""", Long.class, orgA, document, body);
    }

    @Test
    void policyGenerationsAreBuiltLocallyAndOnlyVerifiedRelevantEvidenceComesBack() {
        long cancel = policy("출고 전 취소", "출고 전 주문은 담당자 승인 후 취소합니다.\n\n맞춤 제작 상품은 위약금 10%가 있습니다.");
        policy("상품권", "위약금 위약금 상품권 환급 기준");
        Session admin = as(ADMIN);
        HttpProbe.Reply rebuilt = admin.post("/api/console/crm/policy-index/rebuild", Map.of());
        assertThat(rebuilt.status()).as(rebuilt.body()).isEqualTo(200);
        assertThat(rebuilt.json().get("result").asText()).isEqualTo("ACTIVATED");

        Session manager = as(MANAGER);
        JsonNode found = manager.post("/api/console/crm/policy-search", Map.of("query", "출고 전 주문 취소 위약금")).json();
        System.out.println("[P4-SEARCH] " + found);
        assertThat(found.get("evidence")).isNotEmpty();
        assertThat(found.get("evidence").get(0).get("policyVersionId").asLong()).isEqualTo(cancel);
        assertThat(found.get("evidence").get(0).get("sourceRef").asText()).contains("#chunk-");
        assertThat(found.get("rejectedByRelevance").asInt()).as("드문 낱말 하나만 겹친 상품권 조각은 기각").isGreaterThanOrEqualTo(1);

        // 다른 문단만 바뀌면 그 근거 조각은 그대로 맞고, 근거 조각의 글이 바뀌면(같은 판 번호인데 본문 변경) Java 최종 검사가 거절, 폐기도 거절
        db.update("UPDATE policy_versions SET body = body || ' (끝 문단 수정)' WHERE id = ?", cancel);
        assertThat(manager.post("/api/console/crm/policy-search", Map.of("query", "출고 전 주문 취소")).json().get("evidence")).as("근거 조각은 그대로").isNotEmpty();
        db.update("UPDATE policy_versions SET body = replace(body, '담당자', '팀장') WHERE id = ?", cancel);
        JsonNode changed = manager.post("/api/console/crm/policy-search", Map.of("query", "출고 전 주문 취소")).json();
        assertThat(changed.get("evidence")).isEmpty();
        assertThat(changed.get("rejectedByVerification").get(0).get("reason").asText()).isEqualTo("SOURCE_CHANGED");
        db.update("UPDATE policy_versions SET status = 'RETIRED' WHERE id = ?", cancel);
        assertThat(manager.post("/api/console/crm/policy-search", Map.of("query", "출고 전 주문 취소")).json().get("rejectedByVerification").get(0)
                .get("reason").asText()).isEqualTo("NOT_EFFECTIVE");
        assertThat(as(OWNER).post("/api/console/crm/policy-search", Map.of("query", "출고")).status()).isEqualTo(403);
    }

    @Test
    void anApprovedTextPolicyIsPublishedToTheRealIndexAndBecomesSearchableThenExpiresOut() {
        Session admin = as(ADMIN);
        HttpProbe.Reply created = admin.post("/api/console/crm/policies", Map.of("title", "합성 선물 포장", "kind", "CS_OPERATIONS",
                "body", "선물 포장은 주문 메모로 요청하면 무료로 해 드립니다.", "effectiveFrom", "2026-10-01"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Session manager = as(MANAGER);
        assertThat(manager.post("/api/console/crm/policies/" + created.json().get("policyId").asText() + "/versions/" + created.json().get("versionId").asText()
                + "/decision", Map.of("decision", "APPROVE", "reason", "응대 순서 확인")).status()).isEqualTo(200);
        com.relayops.crm.policy.PolicyWorkflow.Processed done = workflow.process(orgA, client);
        System.out.println("[E16-PUBLISH] " + done);
        assertThat(done.outcome().result().name()).isEqualTo("ACTIVATED");
        JsonNode found = manager.post("/api/console/crm/policy-search", Map.of("query", "선물 포장 주문 메모 무료")).json();
        System.out.println("[E16-SEARCH] " + found);
        assertThat(found.get("evidence").findValuesAsText("policyVersionId")).contains(created.json().get("versionId").asText());

        // 만료 시각이 지나면 유효 집합 차이로 요청 → 새 판에서 빠지고, 그 전에도 Java 최종 검사가 만료 근거를 거절
        db.update("UPDATE policy_versions SET effective_until = now() - interval '1 second' WHERE id = ?", Long.parseLong(created.json().get("versionId").asText()));
        assertThat(manager.post("/api/console/crm/policy-search", Map.of("query", "선물 포장 주문 메모 무료")).json().get("evidence")
                .findValuesAsText("policyVersionId")).doesNotContain(created.json().get("versionId").asText());
        assertThat(workflow.enqueueIfChanged(orgA)).isTrue();
        assertThat(workflow.process(orgA, client).outcome().result().name()).isEqualTo("ACTIVATED");
        assertThat(admin.http().get("/api/console/crm/policy-index").json().get("behind").asBoolean()).isFalse();
    }

    long conversation(long org, String text) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "suggest-" + System.nanoTime());
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, assigned_user_id) VALUES (?, ?, '합성', ?) RETURNING id""",
                Long.class, org, customer, org == orgA ? userId(db, AGENT) : null);
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?)", org, conversation, text);
        return conversation;
    }

    @Test
    void theSyntheticSuggestScopeShowsSuggestionsInOneCompanyAndStaffConfirmOrModify() {
        String model = "cstype-char_tfidf_lr-20261026-3845fdcf";
        Session admin = as(ADMIN);
        long before = conversation(orgA, "사이즈가 안 맞아서 반품하고 싶어요");
        classifications.runOnce(orgA);
        assertThat(db.queryForObject("SELECT status FROM ml_predictions WHERE conversation_id = ?", String.class, before)).as("켜기 전은 그림자").isEqualTo("SHADOW");
        assertThat(admin.post("/api/console/crm/ml/suggest-scope", Map.of("modelVersion", model, "stage", "SUGGEST")).status()).as("사유 없음").isEqualTo(400);
        HttpProbe.Reply enabled = admin.post("/api/console/crm/ml/suggest-scope", Map.of("modelVersion", model, "stage", "SUGGEST", "reason", "합성 데모 시연"));
        assertThat(enabled.status()).as(enabled.body()).isEqualTo(200);
        JsonNode evaluation = enabled.json().get("models").get(0).get("evaluation");
        System.out.println("[E15-SCOPE] " + enabled.body());
        assertThat(evaluation.get("testAccuracy").asDouble()).isEqualTo(0.567);
        assertThat(evaluation.get("acceptedAccuracy").asDouble()).isEqualTo(0.9462);
        assertThat(evaluation.get("coverage").asDouble()).isEqualTo(0.083);
        assertThat(db.queryForObject("SELECT stage FROM ml_model_versions WHERE model_version = ?", String.class, model)).as("전체 단계는 그대로").isEqualTo("SHADOW");
        assertThat(as(MANAGER).post("/api/console/crm/ml/suggest-scope", Map.of("modelVersion", model, "stage", "SUGGEST", "reason", "x")).status()).isEqualTo(403);

        long accepted = conversation(orgA, "사이즈가 안 맞아서 반품하고 싶어요");
        long doubtful = conversation(orgA, "쿠폰이 적용이 안 돼요");
        long foreign = conversation(Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B)), "사이즈가 안 맞아서 반품하고 싶어요");
        classifications.runOnce(orgA);
        classifications.runOnce(Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B)));
        assertThat(db.queryForObject("SELECT status FROM ml_predictions WHERE conversation_id = ?", String.class, foreign)).as("다른 회사는 그림자 그대로").isEqualTo("SHADOW");

        Session agent = as(AGENT);
        JsonNode view = agent.http().get("/api/console/conversations/" + accepted + "/type-suggestion").json();
        System.out.println("[E15-SUGGEST] " + view);
        assertThat(view.get("suggestion").get("suggestedType").asText()).isEqualTo("C1");
        assertThat(view.get("suggestion").get("rejected").asBoolean()).isFalse();
        assertThat(view.get("suggestion").get("evaluation").get("synthetic").asBoolean()).isTrue();
        HttpProbe.Reply confirmed = agent.post("/api/console/conversations/" + accepted + "/type-decisions", Map.of("type", "C1",
                "sourceRevision", view.get("sourceRevision").asLong(), "predictionId", view.get("suggestion").get("predictionId").asText()));
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(201);
        assertThat(confirmed.json().get("decision").asText()).isEqualTo("ACCEPTED");

        JsonNode low = agent.http().get("/api/console/conversations/" + doubtful + "/type-suggestion").json();
        assertThat(low.get("suggestion").get("rejected").asBoolean()).as("확신이 낮으면 기각으로 보임").isTrue();
        String other = low.get("suggestion").get("suggestedType").asText().equals("E2") ? "E3" : "E2";
        HttpProbe.Reply modified = agent.post("/api/console/conversations/" + doubtful + "/type-decisions", Map.of("type", other,
                "sourceRevision", low.get("sourceRevision").asLong(), "predictionId", low.get("suggestion").get("predictionId").asText(), "reason", "쿠폰 사용 문의"));
        assertThat(modified.json().get("decision").asText()).isEqualTo("MODIFIED");

        // 고객이 새 글을 쓰면 지난 제안은 보이지 않고, 지난 판으로 확정하면 거절
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', '아 그리고 교환도 돼요?')",
                orgA, accepted);
        JsonNode moved = agent.http().get("/api/console/conversations/" + accepted + "/type-suggestion").json();
        assertThat(moved.get("suggestion").isNull()).isTrue();
        HttpProbe.Reply stale = agent.post("/api/console/conversations/" + accepted + "/type-decisions", Map.of("type", "C1",
                "sourceRevision", view.get("sourceRevision").asLong(), "predictionId", view.get("suggestion").get("predictionId").asText()));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asText()).isEqualTo("STALE_REVISION");
        assertThat(agent.http().get("/api/console/conversations/" + foreign + "/type-suggestion").status()).as("다른 회사 상담").isEqualTo(404);

        long pending = conversation(orgA, "사이즈가 안 맞아서 반품하고 싶어요");
        classifications.runOnce(orgA);
        JsonNode pendingView = agent.http().get("/api/console/conversations/" + pending + "/type-suggestion").json();
        assertThat(pendingView.get("suggestion").isNull()).as("켜져 있을 때 보임").isFalse();

        assertThat(admin.post("/api/console/crm/ml/suggest-scope", Map.of("modelVersion", model, "stage", "SHADOW", "reason", "시연 끝")).status()).isEqualTo(200);
        assertThat(agent.http().get("/api/console/conversations/" + pending + "/type-suggestion").json().get("suggestion").isNull())
                .as("끈 뒤에는 이미 저장된 제안도 숨김").isTrue();
        HttpProbe.Reply afterOff = agent.post("/api/console/conversations/" + pending + "/type-decisions", Map.of("type", "C1",
                "sourceRevision", pendingView.get("sourceRevision").asLong(), "predictionId", pendingView.get("suggestion").get("predictionId").asText()));
        assertThat(afterOff.status()).as("끈 뒤 지난 제안으로 확정 거절").isEqualTo(422);
        HttpProbe.Reply manualAfterOff = agent.post("/api/console/conversations/" + pending + "/type-decisions", Map.of("type", "C1",
                "sourceRevision", pendingView.get("sourceRevision").asLong()));
        assertThat(manualAfterOff.json().get("decision").asText()).as("수동 확정은 됨").isEqualTo("MANUAL");
        long after = conversation(orgA, "사이즈가 안 맞아서 반품하고 싶어요");
        classifications.runOnce(orgA);
        assertThat(db.queryForObject("SELECT status FROM ml_predictions WHERE conversation_id = ?", String.class, after)).as("끄면 다시 그림자").isEqualTo("SHADOW");
    }

    @Test
    void aShadowRunRecordsLocalModelPredictionsThatStaffDoNotSee() {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "shadow-" + System.nanoTime());
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, assigned_user_id) VALUES (?, ?, '합성', ?) RETURNING id""",
                Long.class, orgA, customer, userId(db, AGENT));
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?)",
                orgA, conversation, "주문한 지 열흘이 넘었는데 아직 배송이 안 왔어요");
        assertThat(db.queryForObject("SELECT stage FROM ml_model_versions WHERE model_version = 'cstype-char_tfidf_lr-20261026-3845fdcf'", String.class))
                .as("그림자 단계 유지").isEqualTo("SHADOW");

        HttpProbe.Reply run = as(ADMIN).post("/api/console/crm/type-shadow-runs", Map.of());
        assertThat(run.status()).as(run.body()).isEqualTo(200);
        System.out.println("[P5-SHADOW] " + run.body());
        Map<String, Object> prediction = db.queryForMap("SELECT model_version, status, suggested_type, input_hash, rejected FROM ml_predictions WHERE conversation_id = ?",
                conversation);
        System.out.println("[P5-SHADOW-ROW] " + prediction);
        assertThat(prediction.get("status")).isEqualTo("SHADOW");
        assertThat(prediction.get("model_version")).isEqualTo("cstype-char_tfidf_lr-20261026-3845fdcf");
        assertThat(as(AGENT).http().get("/api/console/conversations/" + conversation + "/type-suggestion").json().get("suggestion").isNull())
                .as("그림자 예측은 직원에게 보이지 않음").isTrue();
        assertThat(as(ADMIN).post("/api/console/crm/type-shadow-runs", Map.of()).json().get("results").size()).as("같은 원천 판은 다시 부르지 않음").isZero();
        assertThat(suggestions.suggest(orgA, conversation, client).result()).as("같은 원천 판·모델 판 재요청은 같은 행").isEqualTo(TypeSuggestions.Result.STORED);
        assertThat(db.queryForObject("SELECT count(*) FROM ml_predictions WHERE conversation_id = ?", Integer.class, conversation)).isEqualTo(1);
    }
}
