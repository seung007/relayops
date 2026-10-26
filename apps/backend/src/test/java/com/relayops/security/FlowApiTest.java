package com.relayops.security;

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

import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 소모품 흐름 주소(부록 B-8 "소모품 재구매 흐름 첫 구현")의 역할·CSRF·판 충돌·회사 격리. f0 + crm 설정. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply send(String method, String path, Object body) {
            return http.send(method, path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        return new Session(http, signedIn(http, email));
    }

    long product(long organization) {
        return db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, organization, "API-" + System.nanoTime());
    }

    @Test
    void marketerSetsVersionedCyclesAndOthersCannot() {
        long p = product(orgA);
        Session marketer = as(MARKETER);
        String path = "/api/console/products/" + p + "/cycle";
        HttpProbe.Reply first = marketer.send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 0, "reason", "합성 시작값"));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(first.json().get("version").asInt()).isEqualTo(1);
        assertThat(marketer.send("PUT", path, Map.of("cycleDays", 40, "enabled", true, "expectedVersion", 0, "reason", "늦은 요청")).status())
                .isEqualTo(409);
        assertThat(marketer.send("PUT", path, Map.of("cycleDays", 400, "enabled", true, "expectedVersion", 1, "reason", "범위 밖")).status())
                .isEqualTo(422);
        assertThat(marketer.http().send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 1, "reason", "x")).json()
                .get("code").asText()).isEqualTo("CSRF_INVALID");
        assertThat(as(OWNER).send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 1, "reason", "x")).status()).isEqualTo(403);
        assertThat(marketer.send("PUT", "/api/console/products/" + product(orgB) + "/cycle",
                Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 0, "reason", "x")).status()).as("다른 회사 상품").isEqualTo(404);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='PRODUCT' AND aggregate_id=?", Integer.class, p)).isEqualTo(1);
    }

    @Test
    void enablingRecordsActivationAndResultsAreFakeAndGuarded() {
        Session marketer = as(MARKETER);
        assertThat(marketer.send("POST", "/api/console/flows/CONSUMABLE_REORDER_V1/enable", Map.of()).status()).isEqualTo(422);
        HttpProbe.Reply enabled = marketer.send("POST", "/api/console/flows/CONSUMABLE_REORDER_V1/enable", Map.of("reason", "합성 시연"));
        assertThat(enabled.status()).as(enabled.body()).isEqualTo(200);
        assertThat(enabled.json().get("enabled").asBoolean()).isTrue();
        assertThat(enabled.json().get("activated_at").isNull()).isFalse();

        HttpProbe.Reply results = marketer.http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results");
        assertThat(results.status()).isEqualTo(200);
        assertThat(results.json().get("dataKind").asText()).isEqualTo("FAKE");
        assertThat(as(OWNER).http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results").status()).isEqualTo(200);
        assertThat(as(PLANNER).http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results").status()).isEqualTo(403);
        assertThat(as(AGENT).send("POST", "/api/console/crm/flow-evaluations", Map.of("customerId", "1")).status()).isEqualTo(403);
    }

    long customer(long organization) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, organization, "link-" + System.nanoTime());
    }

    /** 합성: 접수된 1단계 메시지 하나와 그 뒤에 시작한 상담. */
    long[] sentMessageThenConversation(long customer, boolean conversationFirst) {
        long product = product(orgA);
        long order = db.queryForObject("INSERT INTO orders(organization_id, customer_id, order_number, status, amount) VALUES (?, ?, ?, 'PAID', 1000) RETURNING id",
                Long.class, orgA, customer, "LNK-" + System.nanoTime());
        long line = db.queryForObject("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, 'x', 1, 1000, ?) RETURNING id",
                Long.class, orgA, order, product);
        long enrollment = db.queryForObject("""
                INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id, base_purchase_date,
                    product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at)
                VALUES (?, 'CONSUMABLE_REORDER_V1', ?, ?, ?, ?, current_date - 30, 1, 30, now() - interval '3 days', now() + interval '1 day',
                    now() + interval '6 days', 'TREATMENT', now() - interval '3 days') RETURNING id""", Long.class, orgA, customer, product, order, line);
        long attempt = db.queryForObject("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status,
                    attempted_at, expires_at, purpose)
                VALUES (?, ?, ?, 1, 'FAKE_EMAIL', ?, 'CONSUMABLE_REORDER_V1', 'ACCEPTED', now() - interval '2 days', now(), 'ADVERTISING') RETURNING id""",
                Long.class, orgA, customer, enrollment, "flow:" + enrollment + ":1:FAKE_EMAIL");
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, created_at) VALUES (?, ?, '세제 아직 남았는데요', now() - interval %s) RETURNING id"""
                .formatted(conversationFirst ? "'3 days'" : "'1 day'"), Long.class, orgA, customer);
        return new long[]{attempt, conversation};
    }

    @Test
    void staffLinkAVerifiedMessageAndTheStepInquiryRateCountsIt() {
        long c = customer(orgA);
        long[] ids = sentMessageThenConversation(c, false);
        Session manager = as(MANAGER);
        assertThat(select(manager.http(), manager.token(), Long.toString(orgA)).status()).isEqualTo(200);
        manager = new Session(manager.http(), csrf(manager.http()));
        String path = "/api/console/conversations/" + ids[1] + "/message-link";
        HttpProbe.Reply linked = manager.send("POST", path, Map.of("messageAttemptId", Long.toString(ids[0]), "reason", "고객이 1차 안내를 보고 문의"));
        assertThat(linked.status()).as(linked.body()).isEqualTo(200);
        assertThat(linked.json().get("step").asInt()).isEqualTo(1);
        assertThat(manager.send("POST", path, Map.of("messageAttemptId", Long.toString(ids[0]), "reason", "다시")).status()).isEqualTo(409);

        long other = customer(orgA);
        long[] otherIds = sentMessageThenConversation(other, false);
        assertThat(manager.send("POST", "/api/console/conversations/" + otherIds[1] + "/message-link",
                Map.of("messageAttemptId", Long.toString(ids[0]), "reason", "다른 고객 메시지")).json().get("code").asText()).isEqualTo("MESSAGE_LINK_INVALID");
        long early = customer(orgA);
        long[] earlyIds = sentMessageThenConversation(early, true);
        assertThat(manager.send("POST", "/api/console/conversations/" + earlyIds[1] + "/message-link",
                Map.of("messageAttemptId", Long.toString(earlyIds[0]), "reason", "메시지 전에 시작한 상담")).status()).isEqualTo(422);
        assertThat(as(AGENT).send("POST", "/api/console/conversations/" + otherIds[1] + "/message-link",
                Map.of("messageAttemptId", Long.toString(otherIds[0]), "reason", "담당 아님")).status()).isEqualTo(404);

        com.fasterxml.jackson.databind.JsonNode rates = as(MARKETER).http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results").json().get("inquiryRates");
        System.out.println("[P3-INQUIRY] " + rates);
        assertThat(rates.get(0).get("step").asInt()).isEqualTo(1);
        assertThat(rates.get(0).get("acceptedCustomers").asInt()).isEqualTo(3);
        assertThat(rates.get(0).get("inquiredCustomers").asInt()).isEqualTo(1);

        HttpProbe.Reply timeline = as(OWNER).http().get("/api/console/customers/" + c + "/timeline?limit=50");
        assertThat(timeline.status()).as(timeline.body()).isEqualTo(200);
        System.out.println("[P3-TIMELINE] " + timeline.body());
        java.util.List<String> types = new java.util.ArrayList<>();
        timeline.json().get("items").forEach(item -> types.add(item.get("type").asText()));
        assertThat(types).containsSubsequence("CONVERSATION_LINKED_TO_MESSAGE", "MESSAGE_SENT");
        timeline.json().get("items").forEach(item -> {
            if (item.get("type").asText().equals("CONVERSATION_LINKED_TO_MESSAGE")) {
                assertThat(item.get("conversationId").asText()).isEqualTo(Long.toString(ids[1]));
                assertThat(item.get("messageStep").asInt()).isEqualTo(1);
                assertThat(item.get("status").asText()).isEqualTo("STAFF_CONFIRMED");
            }
        });
        assertThat(timeline.body()).as("문구 원문·링크·배정군은 넣지 않음").doesNotContain("rendered").doesNotContain("TREATMENT").doesNotContain("http");
        assertThat(as(OWNER).http().get("/api/console/customers/" + c + "/timeline?eventTypes=MESSAGE_SENT").json().get("items").size()).isEqualTo(1);
    }
}
