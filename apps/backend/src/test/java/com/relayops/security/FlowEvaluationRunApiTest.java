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

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 흐름 평가 하루 실행(부록 B-8 "흐름 평가 하루 실행 첫 구현"). 하루 실행이 고객 한 명 평가와 같은 진입을 만들고, 같은 날 두 번 돌지 않으며,
 * 꺼진 흐름은 새 고객을 후보로 삼지 않고, 권한은 ADMIN·MARKETER.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowEvaluationRunApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String PATH = "/api/console/crm/flow-evaluation-runs";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long marketer;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        marketer = userId(db, MARKETER);
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        return new Session(http, signedIn(http, email));
    }

    HttpProbe.Reply run(Session session) {
        return session.http().post(PATH, Map.of(), CSRF_HEADER, session.token());
    }

    void flow(boolean enabled) {
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at) VALUES (?, 'CONSUMABLE_REORDER_V1', ?, now() - interval '60 days')
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = EXCLUDED.enabled, activated_at = EXCLUDED.activated_at, emergency_paused = FALSE""",
                orgA, enabled);
    }

    /** 주기 30일 상품을 산 동의 고객. 1단계 예정(구매일 + 27일 10:00)이 지금 기준 48시간 창 안에 들게 구매일을 고른다. */
    long dueCustomer() {
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "RUN-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                orgA, product, marketer);
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "flow-run-" + System.nanoTime());
        ZonedDateTime now = ZonedDateTime.now(SEOUL);
        LocalDate base = now.toLocalDate().minusDays(now.getHour() < 10 ? 28 : 27);
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", orgA, customer, "consent-run-" + customer,
                Timestamp.from(base.minusDays(30).atTime(9, 0).atZone(SEOUL).toInstant()));
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, orgA, customer, "ORD-RUN-" + System.nanoTime(), Timestamp.from(base.atTime(12, 0).atZone(SEOUL).toInstant()));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                orgA, order, product);
        return customer;
    }

    /** 오늘 정기 상태 실행(운영 관리자). 흐름 진입은 이것이 성공한 뒤에만 시작한다. */
    void stateRun() {
        Session admin = as(ADMIN);
        HttpProbe.Reply state = admin.http().post("/api/console/crm/state-runs", Map.of(), CSRF_HEADER, admin.token());
        assertThat(state.status()).as(state.body()).isEqualTo(200);
        assertThat(state.json().get("status").asText()).isEqualTo("SUCCEEDED");
    }

    int enrollments(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_flow_enrollments WHERE customer_id = ?", Integer.class, customer);
    }

    @Test
    void aDailyRunEnrollsDueCustomersOnceAndTheSameDayIsSkipped() {
        flow(true);
        long c = dueCustomer();
        HttpProbe.Reply blocked = run(as(MARKETER));
        assertThat(blocked.status()).as("오늘 상태 실행 전").isEqualTo(409);
        assertThat(blocked.json().get("code").asText()).isEqualTo("STATE_RUN_NOT_READY");
        Session marketer = as(MARKETER);
        assertThat(marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(c)), CSRF_HEADER, marketer.token())
                .status()).as("고객 한 명 평가도 같은 순서").isEqualTo(409);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).as("흐름 실행 행도 만들지 않음").isZero();
        assertThat(enrollments(c)).isZero();
        stateRun();
        HttpProbe.Reply first = run(as(MARKETER));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        System.out.println("[P3-RUN] " + first.body());
        JsonNode body = first.json();
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.get("processedCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(enrollments(c)).as("고객 한 명 평가와 같은 진입").isEqualTo(1);

        JsonNode second = run(as(ADMIN)).json();
        assertThat(second.get("skipped").asBoolean()).isTrue();
        assertThat(enrollments(c)).isEqualTo(1);
        assertThat(db.queryForList("SELECT job_key FROM job_runs ORDER BY id", String.class))
                .containsExactly("crm.customer-state", "crm.flow-evaluation.CONSUMABLE_REORDER_V1");
    }

    @Test
    void aDisabledFlowTakesNoNewCustomers() {
        flow(false);
        long c = dueCustomer();
        stateRun();
        JsonNode body = run(as(MARKETER)).json();
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(enrollments(c)).isZero();
        flow(true);
    }

    @Test
    void onlyFlowEvaluatorRolesMayRun() {
        assertThat(run(as(AGENT)).status()).isEqualTo(403);
        assertThat(run(as(OWNER)).status()).isEqualTo(403);
        assertThat(run(as(PLANNER)).status()).isEqualTo(403);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).isZero();
    }
}
