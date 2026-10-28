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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 개선 업무 화면 완주에 빠졌던 연결(PR #40 후속 N4): 반복 문제 탐지 세션 주소, 상담에 이을 수 있는 실제 흐름 메시지 목록,
 * 회사 설정에 따른 기획 담당자 결정 허용 기능, 승인 화면의 담당 후보·합성 여부. 기존 서비스의 권한·기간·검사는 그대로다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class ImprovementClosureApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String API = "/api/console/crm";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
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

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "clo-" + System.nanoTime());
    }

    /** 고객에게 보낸 흐름 메시지(보낸 시각 지정)와 그 고객의 진입. */
    long message(long customer, String status, String sentAgo) {
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "CLO-" + System.nanoTime());
        long order = db.queryForObject("INSERT INTO orders(organization_id, customer_id, order_number, status, amount) VALUES (?, ?, ?, 'PAID', 1000) RETURNING id",
                Long.class, orgA, customer, "CLO-" + System.nanoTime());
        long line = db.queryForObject("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, 'x', 1, 1000, ?) RETURNING id",
                Long.class, orgA, order, product);
        long enrollment = db.queryForObject("""
                INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id, base_purchase_date,
                    product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at)
                VALUES (?, 'CONSUMABLE_REORDER_V1', ?, ?, ?, ?, current_date - 30, 1, 30, now() - interval '3 days', now() + interval '1 day',
                    now() + interval '6 days', 'TREATMENT', now() - interval '3 days') RETURNING id""", Long.class, orgA, customer, product, order, line);
        return db.queryForObject("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status,
                    attempted_at, expires_at, purpose, reason)
                VALUES (?, ?, ?, 1, 'FAKE_EMAIL', ?, 'CONSUMABLE_REORDER_V1', ?, now() - ?::interval, now(), 'ADVERTISING', ?) RETURNING id""",
                Long.class, orgA, customer, enrollment, "flow:" + enrollment + ":1:FAKE_EMAIL", status, sentAgo, "FAILED".equals(status) ? "PROVIDER_REJECTED" : null);
    }

    long conversation(long customer, Long assignee) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, assigned_user_id, created_at) VALUES (?, ?, '세제 아직 남았는데요', ?, now() - interval '1 day')
                RETURNING id""", Long.class, orgA, customer, assignee);
    }

    List<String> ids(JsonNode items) {
        List<String> out = new ArrayList<>();
        items.forEach(item -> out.add(item.get("messageAttemptId").asText()));
        return out;
    }

    @Test
    void conversationListsOnlyItsCustomersEarlierFlowMessagesAndLinksOneOfThem() {
        long c = customer();
        long before = message(c, "ACCEPTED", "2 days");
        long unknown = message(c, "UNKNOWN", "3 days");
        long after = message(c, "ACCEPTED", "1 hour"); // 상담이 열린 뒤에 보낸 것
        long failed = message(c, "FAILED", "2 days");
        long otherCustomer = message(customer(), "ACCEPTED", "2 days");
        long conv = conversation(c, null);

        Session manager = as(MANAGER);
        HttpProbe.Reply reply = manager.http().get("/api/console/conversations/" + conv + "/message-link-candidates");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        JsonNode list = reply.json();
        assertThat(ids(list.get("items"))).containsExactly(Long.toString(before), Long.toString(unknown));
        assertThat(ids(list.get("items"))).doesNotContain(Long.toString(after), Long.toString(failed), Long.toString(otherCustomer));
        assertThat(list.path("linkedMessageAttemptId").isMissingNode() || list.get("linkedMessageAttemptId").isNull()).isTrue();

        assertThat(as(AGENT).http().get("/api/console/conversations/" + conv + "/message-link-candidates").status()).as("담당이 아닌 상담").isEqualTo(404);
        assertThat(as(MARKETER).http().get("/api/console/conversations/" + conv + "/message-link-candidates").status()).isEqualTo(403);
        assertThat(manager.post("/api/console/conversations/" + conv + "/message-link", Map.of("messageAttemptId", Long.toString(otherCustomer), "reason", "x"))
                .status()).as("목록 밖 메시지는 저장도 거절").isEqualTo(422);
        assertThat(manager.post("/api/console/conversations/" + conv + "/message-link", Map.of("messageAttemptId", Long.toString(before), "reason", "1차 안내 뒤 문의"))
                .status()).isEqualTo(200);
        assertThat(manager.http().get("/api/console/conversations/" + conv + "/message-link-candidates").json().get("linkedMessageAttemptId").asText())
                .isEqualTo(Long.toString(before));
    }

    @Test
    void detectionRunsTheExistingRulesThroughTheSessionAndKeepsItsLimits() {
        Session manager = as(MANAGER);
        HttpProbe.Reply preview = manager.post(API + "/issue-detections", Map.of("asOf", Instant.now().toString(), "preview", true));
        assertThat(preview.status()).as(preview.body()).isEqualTo(200);
        assertThat(preview.json().get("preview").asBoolean()).isTrue();
        assertThat(manager.post(API + "/issue-detections", Map.of("asOf", Instant.now().plus(Duration.ofDays(1)).toString(), "preview", true)).json()
                .get("code").asText()).as("미래 기준 시각 거절").isEqualTo("AS_OF_IN_FUTURE");
        assertThat(manager.post(API + "/issue-detections", Map.of("preview", true)).json().get("code").asText()).isEqualTo("AS_OF_REQUIRED");
        assertThat(as(PLANNER).post(API + "/issue-detections", Map.of("asOf", Instant.now().toString(), "preview", true)).status()).isEqualTo(403);
        assertThat(as(OWNER).post(API + "/issue-detections", Map.of("asOf", Instant.now().toString(), "preview", true)).status()).isEqualTo(403);
    }

    @Test
    void plannerDecisionCapabilityFollowsTheCompanySettingAndOwnersAreLimitedToActionRoles() {
        JsonNode context = as(OWNER).http().get(API + "/improvement-decision-context").json();
        List<String> roles = new ArrayList<>();
        context.get("ownerCandidates").forEach(c -> roles.add(c.get("role").asText()));
        assertThat(roles).isNotEmpty().allMatch(r -> r.equals("MANAGER") || r.equals("PLANNER"));
        assertThat(context.get("syntheticData").asBoolean()).isTrue();
        assertThat(context.get("plannerCanApprove").asBoolean()).isFalse();
        assertThat(as(AGENT).http().get(API + "/improvement-decision-context").status()).isEqualTo(403);

        List<String> off = capabilities(as(PLANNER));
        assertThat(off).contains("PROPOSAL_REQUEST").doesNotContain("PROPOSAL_DECIDE");
        assertThat(capabilities(as(OWNER))).contains("PROPOSAL_DECIDE");
        db.update("UPDATE organization_settings SET planner_can_approve_improvements = TRUE WHERE organization_id = ?", orgA);
        try {
            assertThat(capabilities(as(PLANNER))).contains("PROPOSAL_DECIDE");
            assertThat(as(PLANNER).http().get(API + "/improvement-decision-context").json().get("plannerCanApprove").asBoolean()).isTrue();
        } finally {
            db.update("UPDATE organization_settings SET planner_can_approve_improvements = FALSE WHERE organization_id = ?", orgA);
        }
    }

    List<String> capabilities(Session session) {
        List<String> out = new ArrayList<>();
        session.http().get("/api/console/me").json().get("capabilities").forEach(c -> out.add(c.asText()));
        return out;
    }
}
