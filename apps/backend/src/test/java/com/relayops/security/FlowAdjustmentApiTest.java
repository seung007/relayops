package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 흐름 기준 조정 주소의 직책 경계(E10). CS 팀장은 문의 층만 보고 의견을 붙여 제안하며 결정하지 못하고, 마케팅 담당자는 대조군 비교까지 보고
 * 효과 검토와 결정을 한다. 상담 담당자·기획은 보지 못한다. 결정은 사유가 필요하고 한 번만 된다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowAdjustmentApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String BASE = "/api/console/crm/flow-adjustments";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        db.update("DELETE FROM crm_flow_adjustments");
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

    List<String> capabilities(Session s) {
        List<String> out = new ArrayList<>();
        s.http().get("/api/console/me").json().get("capabilities").forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void managerSeesInquiryLayerAndProposesButCannotDecide() {
        Session manager = as(MANAGER);
        assertThat(capabilities(manager)).contains("FLOW_ADJUSTMENT_READ", "FLOW_ADJUSTMENT_PROPOSE").doesNotContain("FLOW_ADJUSTMENT_DECIDE");
        JsonNode review = manager.http().get(BASE + "/review").json();
        assertThat(review.has("inquiryRates")).isTrue();
        assertThat(review.has("comparison")).as("CS 팀장에게 대조군 비교는 싣지 않음").isFalse();
        assertThat(review.get("templates").has("CONSUMABLE_REORDER_REMINDER_V1")).isTrue();
        assertThat(manager.post(BASE + "/inquiry", Map.of("changeKind", "REDUCE_TO_ONE_STEP")).status()).as("의견 없음").isEqualTo(422);
        HttpProbe.Reply early = manager.post(BASE + "/inquiry", Map.of("changeKind", "REDUCE_TO_ONE_STEP", "note", "문의가 많아 보임"));
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.json().get("code").asText()).isEqualTo("INSUFFICIENT_SAMPLE");
        assertThat(manager.post(BASE + "/effect-review", Map.of()).status()).isEqualTo(403);

        long id = db.queryForObject("""
                INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, basis, requested_by, requester_note)
                VALUES (?, 'CONSUMABLE_REORDER_V1', 'INQUIRY', 'REDUCE_TO_ONE_STEP', '{}'::jsonb, ?, '시험 제안') RETURNING id""", Long.class, orgA, userId(db, MANAGER));
        assertThat(manager.post(BASE + "/" + id + "/decision", Map.of("decision", "APPROVE", "reason", "내가 승인")).status()).isEqualTo(403);
        assertThat(manager.http().get(BASE + "/review").json().get("open").get("id").asText()).isEqualTo(Long.toString(id));
    }

    @Test
    void marketerSeesComparisonReviewsEffectAndDecidesOnce() {
        Session marketer = as(MARKETER);
        assertThat(capabilities(marketer)).contains("FLOW_ADJUSTMENT_READ", "FLOW_ADJUSTMENT_DECIDE").doesNotContain("FLOW_ADJUSTMENT_PROPOSE");
        assertThat(marketer.http().get(BASE + "/review").json().has("comparison")).isTrue();
        assertThat(marketer.post(BASE + "/inquiry", Map.of("changeKind", "REDUCE_TO_ONE_STEP", "note", "x")).status()).isEqualTo(403);
        HttpProbe.Reply effect = marketer.post(BASE + "/effect-review", Map.of());
        assertThat(effect.status()).isEqualTo(200);
        assertThat(effect.json().get("status").asText()).as("대조군 표본 전").isEqualTo("OBSERVING");

        long id = db.queryForObject("""
                INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, basis, requested_by, requester_note)
                VALUES (?, 'CONSUMABLE_REORDER_V1', 'INQUIRY', 'REDUCE_TO_ONE_STEP', '{}'::jsonb, ?, '시험 제안') RETURNING id""", Long.class, orgA, userId(db, MANAGER));
        assertThat(marketer.post(BASE + "/" + id + "/decision", Map.of("decision", "REJECT")).status()).as("사유 없음").isEqualTo(422);
        HttpProbe.Reply rejected = marketer.post(BASE + "/" + id + "/decision", Map.of("decision", "REJECT", "reason", "표본을 더 봄"));
        assertThat(rejected.status()).as(rejected.body()).isEqualTo(200);
        assertThat(rejected.json().get("status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.json().get("decider").isNull()).isFalse();
        HttpProbe.Reply again = marketer.post(BASE + "/" + id + "/decision", Map.of("decision", "APPROVE", "reason", "다시"));
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.json().get("code").asText()).isEqualTo("ALREADY_DECIDED");
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE organization_id = ? AND event_type = 'FLOW_ADJUSTMENT_REJECTED'", Integer.class, orgA))
                .isEqualTo(1);
        assertThat(marketer.http().get(BASE + "?status=REJECTED").json().get("items")).hasSize(1);
        assertThat(marketer.http().get(BASE + "?status=WRONG").status()).isEqualTo(400);
    }

    @Test
    void managerNeverReceivesEffectMetricsEvenNestedInBasis() {
        String effect = """
                {"inquiryRates": [], "comparison": {"status": "NO_CLEAR_DIFFERENCE"}, "groups": {"TREATMENT": {"assigned": 40}, "CONTROL": {"assigned": 40}},
                 "trigger": {"treatmentConsentStopShare": 0.1, "controlConsentStopShare": 0.0}}""";
        db.update("""
                INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, basis)
                VALUES (?, 'CONSUMABLE_REORDER_V1', 'EFFECT', 'REDUCE_TO_ONE_STEP', ?::jsonb)""", orgA, effect);
        // 문의 층 제안의 근거 카드에 앞서 열린 효과 제안이 통째로 들어간 경우(중첩 basis)
        db.update("""
                INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, basis, requested_by, requester_note, status, decided_at)
                VALUES (?, 'CONSUMABLE_REORDER_V1', 'INQUIRY', 'REDUCE_TO_ONE_STEP', ?::jsonb, ?, '시험 제안', 'REJECTED', now())""",
                orgA, "{\"inquiryRates\": [], \"open\": {\"layer\": \"EFFECT\", \"basis\": " + effect + "}}", userId(db, MANAGER));

        Session manager = as(MANAGER);
        JsonNode list = manager.http().get(BASE).json().get("items");
        JsonNode review = manager.http().get(BASE + "/review").json();
        assertThat(list).hasSize(2);
        assertThat(review.get("open").get("layer").asText()).as("열린 효과 제안 자체는 보임").isEqualTo("EFFECT");
        for (JsonNode seen : List.of(list, review)) {
            for (String key : List.of("comparison", "groups", "trigger")) {
                assertThat(seen.findValue(key)).as("CS 팀장 응답 어디에도 " + key + " 없음").isNull();
            }
        }

        JsonNode marketerList = as(MARKETER).http().get(BASE).json().get("items");
        assertThat(marketerList.findValue("comparison")).as("마케팅 담당자는 그대로 봄").isNotNull();
        assertThat(marketerList.findValue("trigger")).isNotNull();
    }

    @Test
    void agentAndPlannerCannotSeeIt() {
        assertThat(as(AGENT).http().get(BASE + "/review").status()).isEqualTo(403);
        assertThat(as(PLANNER).http().get(BASE).status()).isEqualTo(403);
    }
}
