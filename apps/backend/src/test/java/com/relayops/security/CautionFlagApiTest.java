package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.caution.CustomerCaution;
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

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 수동 주의 표시·재검토·해제와 인수인계(설계서 부록 B-3). CS 팀장만 바꾸고, 표시는 자동화만 막으며, 해제해도 다른 이유의 자동화 제외는 남는다.
 * 보호 대상 직원에게는 배정·인계하지 않고, 이력은 고객 타임라인에 남되 마케팅 담당자에게는 보이지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class CautionFlagApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;
    long agent;
    long manager;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        agent = userId(db, AGENT);
        manager = userId(db, MANAGER);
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

    HttpProbe.Reply post(Session session, String path, Object body) {
        return session.http().post(path, body, CSRF_HEADER, session.token());
    }

    long customer(long org, boolean automationExcluded) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name, automation_excluded) VALUES (?, ?, '합성 고객', ?) RETURNING id",
                Long.class, org, "caution-" + System.nanoTime(), automationExcluded);
    }

    long conversation(long org, long customer, Long assignee) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, assigned_user_id) VALUES (?, ?, '합성 상담', 'IN_PROGRESS', ?) RETURNING id""",
                Long.class, org, customer, assignee);
    }

    boolean excluded(long customer) {
        return Boolean.TRUE.equals(db.queryForObject(CustomerCaution.AUTOMATION_EXCLUDED_SQL, Boolean.class, orgA, customer));
    }

    Map<String, Object> setBody(long conversation) {
        Map<String, Object> body = new HashMap<>();
        body.put("reasonCode", "ABUSIVE_LANGUAGE");
        body.put("evidenceConversationId", Long.toString(conversation));
        body.put("description", "상담 중 반복된 폭언(상담 기록 근거)");
        body.put("protectedUserId", Long.toString(agent));
        return body;
    }

    @Test
    void aManagerSetsReviewsAndReleasesWithReasonsAndOnlyAutomationIsAffected() {
        long customer = customer(orgA, false);
        long conv = conversation(orgA, customer, agent);
        Session mgr = as(MANAGER);
        String base = "/api/console/crm/customers/" + customer + "/caution";

        // 담당자·마케팅 담당자는 등록하지 못함, 필수 칸이 빠지면 거절
        assertThat(post(as(AGENT), base, setBody(conv)).status()).isEqualTo(403);
        assertThat(post(as(MARKETER), base, setBody(conv)).status()).isEqualTo(403);
        Map<String, Object> missing = setBody(conv);
        missing.remove("protectedUserId");
        assertThat(post(mgr, base, missing).json().get("code").asText()).isEqualTo("CAUTION_FIELDS_REQUIRED");
        long otherCustomerConv = conversation(orgA, customer(orgA, false), null);
        Map<String, Object> wrongEvidence = setBody(otherCustomerConv);
        assertThat(post(mgr, base, wrongEvidence).json().get("code").asText()).as("다른 고객 상담은 근거가 아님").isEqualTo("CAUTION_EVIDENCE_INVALID");

        assertThat(excluded(customer)).isFalse();
        HttpProbe.Reply set = post(mgr, base, setBody(conv));
        assertThat(set.status()).as(set.body()).isEqualTo(201);
        JsonNode flag = set.json();
        assertThat(flag.get("reviewDueOn").asText()).isEqualTo(LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(30).toString());
        assertThat(excluded(customer)).as("자동화 제외").isTrue();
        assertThat(post(mgr, base, setBody(conv)).json().get("code").asText()).as("활성 표시는 하나").isEqualTo("CAUTION_ALREADY_ACTIVE");

        // 보호 대상 직원에게는 일반 배정·인계 모두 거절
        HttpProbe.Reply assign = post(mgr, "/api/console/crm/conversations/" + conv + "/assignee", Map.of("assigneeId", agent, "reason", "다시 배정"));
        assertThat(assign.status()).isEqualTo(409);
        assertThat(assign.json().get("code").asText()).isEqualTo("CAUTION_PROTECTED_USER");
        Map<String, Object> handoffToProtected = Map.of("toUserId", Long.toString(agent), "reason", "x", "request", "x", "doneSoFar", "x");
        assertThat(post(mgr, "/api/console/crm/conversations/" + conv + "/handoff", handoffToProtected).json().get("code").asText())
                .isEqualTo("CAUTION_PROTECTED_USER");
        long internalBefore = internalNotes(conv);
        assertThat(internalNotes(conv)).as("거절된 인계는 메모를 남기지 않음").isEqualTo(internalBefore);

        // 팀장 대기열로 인계: 내부 메모 + 구조화된 기록 + 담당 해제
        HttpProbe.Reply handoff = post(mgr, "/api/console/crm/conversations/" + conv + "/handoff", Map.of("reason", "보호 조치: 담당자 교체",
                "request", "환불 문의 이어서 처리", "doneSoFar", "주문 확인, 환불 정책 안내", "cautions", "응대 한계 지침 적용", "evidenceRefs", "상담 " + conv));
        assertThat(handoff.status()).as(handoff.body()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT assigned_user_id FROM conversations WHERE id = ?", Long.class, conv)).isNull();
        assertThat(internalNotes(conv)).isEqualTo(internalBefore + 1);
        JsonNode handoffs = as(AGENT).http().get("/api/console/crm/conversations/" + conv + "/handoffs").json();
        assertThat(handoffs.has("items")).as("담당이 풀린 담당자는 근거가 없으면 볼 수 없음(404 본문)").isFalse();
        JsonNode mine = mgr.http().get("/api/console/crm/conversations/" + conv + "/handoffs").json().get("items");
        assertThat(mine.get(0).get("request").asText()).isEqualTo("환불 문의 이어서 처리");

        // 일반 상담·권리 처리는 그대로: 팀장이 답변을 쓸 수 있음
        assertThat(post(mgr, "/api/console/crm/conversations/" + conv + "/messages", Map.of("body", "안내드립니다", "internal", false)).status()).isEqualTo(200);

        // 재검토(행 판 필요) → 해제(사유 필요)
        String flagId = flag.get("id").asText();
        assertThat(post(mgr, base + "/" + flagId + "/review", Map.of("rowVersion", 0)).json().get("code").asText()).isEqualTo("CAUTION_NOTE_REQUIRED");
        HttpProbe.Reply reviewed = post(mgr, base + "/" + flagId + "/review", Map.of("rowVersion", 0, "note", "같은 행동 반복, 유지"));
        assertThat(reviewed.status()).as(reviewed.body()).isEqualTo(200);
        assertThat(post(mgr, base + "/" + flagId + "/release", Map.of("rowVersion", 0, "reason", "늦은 요청")).json().get("code").asText())
                .as("오래된 판").isEqualTo("CAUTION_CONCURRENTLY_CHANGED");
        assertThat(post(mgr, base + "/" + flagId + "/release", Map.of("rowVersion", 1)).json().get("code").asText()).isEqualTo("CAUTION_RELEASE_REASON_REQUIRED");
        HttpProbe.Reply released = post(mgr, base + "/" + flagId + "/release", Map.of("rowVersion", 1, "reason", "3개월간 정상 응대"));
        assertThat(released.status()).isEqualTo(200);
        assertThat(released.json().get("status").asText()).isEqualTo("RELEASED");
        assertThat(excluded(customer)).as("해제 뒤 자동화 다시 허용").isFalse();

        // 이력: 같은 고객 타임라인에 등록·재검토·해제. 마케팅 담당자 타임라인에는 없음
        JsonNode timeline = mgr.http().get("/api/console/customers/" + customer + "/timeline?limit=50").json().get("items");
        assertThat(timeline.findValuesAsText("type")).contains("CAUTION_FLAG_SET", "CAUTION_FLAG_REVIEWED", "CAUTION_FLAG_RELEASED");
        JsonNode marketerTimeline = as(MARKETER).http().get("/api/console/customers/" + customer + "/timeline?limit=50").json();
        if (marketerTimeline.has("items")) assertThat(marketerTimeline.get("items").findValuesAsText("type")).noneMatch(t -> t.startsWith("CAUTION_"));
        JsonNode history = mgr.http().get(base).json().get("history");
        assertThat(history.findValuesAsText("action")).containsExactly("RELEASED", "REVIEWED", "SET");
    }

    @Test
    void releasingDoesNotLiftAnotherExclusionReasonAndOtherCompaniesAreRefused() {
        long visitorLike = customer(orgA, true);
        long conv = conversation(orgA, visitorLike, null);
        Session mgr = as(MANAGER);
        String base = "/api/console/crm/customers/" + visitorLike + "/caution";
        JsonNode flag = post(mgr, base, setBody(conv)).json();
        assertThat(post(mgr, base + "/" + flag.get("id").asText() + "/release", Map.of("rowVersion", 0, "reason", "확인 끝")).status()).isEqualTo(200);
        assertThat(excluded(visitorLike)).as("다른 이유의 제외는 남음").isTrue();
        assertThat(mgr.http().get(base).json().get("automationExcluded").asBoolean()).isTrue();

        long other = customer(orgB, false);
        long otherConv = conversation(orgB, other, null);
        assertThat(post(mgr, "/api/console/crm/customers/" + other + "/caution", setBody(otherConv)).status()).as("다른 회사 고객").isEqualTo(404);
        assertThat(mgr.http().get("/api/console/crm/customers/" + other + "/caution").status()).isEqualTo(404);
    }

    @Test
    void dueReviewsListOnlyActiveFlagsWhoseReviewDateHasCome() {
        long customer = customer(orgA, false);
        long conv = conversation(orgA, customer, null);
        Session mgr = as(MANAGER);
        Map<String, Object> body = setBody(conv);
        body.put("reviewDueOn", LocalDate.now(ZoneId.of("Asia/Seoul")).toString());
        JsonNode flag = post(mgr, "/api/console/crm/customers/" + customer + "/caution", body).json();
        JsonNode due = mgr.http().get("/api/console/crm/caution-reviews").json().get("items");
        assertThat(due.findValuesAsText("id")).contains(flag.get("id").asText());
        assertThat(as(AGENT).http().get("/api/console/crm/caution-reviews").status()).isEqualTo(403);
        Map<String, Object> late = setBody(conv);
        late.put("reviewDueOn", LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(31).toString());
        long another = customer(orgA, false);
        assertThat(post(mgr, "/api/console/crm/customers/" + another + "/caution", late).status()).isEqualTo(400);
    }

    long internalNotes(long conversation) {
        return db.queryForObject("SELECT count(*) FROM messages WHERE conversation_id = ? AND is_internal", Long.class, conversation);
    }
}
