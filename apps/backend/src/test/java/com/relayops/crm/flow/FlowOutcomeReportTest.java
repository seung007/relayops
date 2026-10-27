package com.relayops.crm.flow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 흐름 결과 판정 판과 기간 보고(부록 B-10 "관측 정의"·"표시와 통계"). 실제 진입·판정 경로로 만들고, 환불이 들어오면 새 판이 생기는지,
 * 보고가 첫 진입 분모·독립 사실·5명 미만 숨김·판 이력을 지키는지 본다. 기준 구매 9월 1일 12:00(KST, 합성) → 진입 9월 28일, 귀속 종료 10월 6일 10:00.
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class FlowOutcomeReportTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate BASE = LocalDate.of(2026, 9, 1);

    @Autowired JdbcTemplate db;
    @Autowired ConsumableFlowService flows;
    @Autowired FlowOutcomes outcomes;
    @Autowired FlowPeriodReport reports;
    long org;
    long marketer;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        marketer = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-marketer@f0.relayops.test'", Long.class);
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at, control_percent) VALUES (?, 'CONSUMABLE_REORDER_V1', TRUE, ?, 10)
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = TRUE, activated_at = EXCLUDED.activated_at, control_percent = 10,
                    emergency_paused = FALSE""", org, Timestamp.from(at(BASE.minusDays(1), 9, 0)));
    }

    static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(SEOUL).toInstant();
    }

    long product(int cycleDays) {
        long id = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SKU-OR-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, ?, '합성', ?)",
                org, id, cycleDays, marketer);
        return id;
    }

    long customer() {
        long id = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "or-" + System.nanoTime());
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, id, "consent-or-" + id,
                Timestamp.from(at(BASE.minusDays(30), 9, 0)));
        return id;
    }

    long order(long customer, long product, Instant when) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "ORD-OR-" + System.nanoTime(), Timestamp.from(when));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                org, order, product);
        return order;
    }

    /** 원하는 군의 고객을 만들어 진입시킨다(기준 구매일 base, 주기 30일). */
    long enrolled(String group, long product, LocalDate base) {
        while (true) {
            long c = customer();
            long o = order(c, product, at(base, 12, 0));
            long line = db.queryForObject("SELECT id FROM order_items WHERE order_id = ?", Long.class, o);
            boolean control = ConsumableFlowService.bucket(org, c, product, line) < 10;
            if (control == "CONTROL".equals(group)) {
                assertThat(flows.evaluate(org, c, at(base.plusDays(27), 11, 0)).enrolled()).hasSize(1);
                return c;
            }
            db.update("DELETE FROM order_items WHERE order_id = ?", o);
        }
    }

    Map<String, Object> group(Map<String, Object> report, String group) {
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> groups = (Map<String, Map<String, Object>>) report.get("groups");
        return groups.get(group);
    }

    @Test
    void outcomesAreSeparateFactsARefundAddsARevisionAndTheReportUsesTheLatest() {
        long p = product(30);
        long other = product(60);
        long[] t = new long[5];
        long[] c = new long[5];
        for (int i = 0; i < 5; i++) {
            t[i] = enrolled("TREATMENT", p, BASE);
            c[i] = enrolled("CONTROL", p, BASE);
        }
        long refundedOrder = order(t[0], p, at(BASE.plusDays(29), 15, 0));
        order(t[0], other, at(BASE.plusDays(29), 16, 0));
        order(t[1], p, at(BASE.plusDays(30), 15, 0));
        db.update("INSERT INTO conversations(organization_id, customer_id, subject, created_at) VALUES (?, ?, '합성 문의', ?)", org, t[2],
                Timestamp.from(at(BASE.plusDays(30), 13, 0)));
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'REVOKED', 'FAKE_SHOP', ?, ?, TRUE)""", org, t[3], "revoke-or-" + t[3],
                Timestamp.from(at(BASE.plusDays(31), 9, 0)));
        order(c[0], p, at(BASE.plusDays(33), 15, 0));
        order(c[1], p, at(BASE.plusDays(36), 15, 0)); // 귀속 종료 뒤 구매는 세지 않음

        Instant now = Instant.now();
        LocalDate day = BASE.plusDays(27);
        Map<String, Object> before = reports.report(org, day, day, now);
        assertThat(group(before, "TREATMENT")).containsEntry("assigned", 5L).containsEntry("closed", 5L).containsEntry("pendingJudgement", 5L)
                .containsEntry("judged", 0L);

        assertThat(outcomes.judgeClosed(org, now)).isEqualTo(10);
        assertThat(outcomes.judgeClosed(org, now)).as("사실이 그대로면 새 판 없음").isZero();
        db.update("INSERT INTO order_returns(order_id, organization_id, received_at, refunded_at) VALUES (?, ?, ?, ?)", refundedOrder, org,
                Timestamp.from(at(BASE.plusDays(32), 9, 0)), Timestamp.from(at(BASE.plusDays(32), 10, 0)));
        assertThat(outcomes.judgeClosed(org, now)).as("환불 뒤 한 진입만 새 판").isEqualTo(1);

        long enrollment = db.queryForObject("SELECT id FROM crm_flow_enrollments WHERE customer_id = ?", Long.class, t[0]);
        List<Map<String, Object>> revisions = db.queryForList("""
                SELECT revision, reason, target_purchase, other_purchase, observed_revenue_won FROM crm_enrollment_outcome_revisions
                WHERE enrollment_id = ? ORDER BY revision""", enrollment);
        assertThat(revisions).hasSize(2);
        assertThat(revisions.get(0)).containsEntry("reason", "INITIAL").containsEntry("target_purchase", true).containsEntry("observed_revenue_won", 9000L);
        assertThat(revisions.get(1)).containsEntry("reason", "SOURCE_CHANGED").containsEntry("target_purchase", false).containsEntry("other_purchase", true)
                .containsEntry("observed_revenue_won", 0L);
        assertThatThrownBy(() -> db.update("UPDATE crm_enrollment_outcome_revisions SET target_purchase = TRUE WHERE enrollment_id = ?", enrollment))
                .hasMessageContaining("append-only");

        Map<String, Object> report = reports.report(org, day, day, now);
        assertThat(report).containsEntry("timeZone", "Asia/Seoul").containsEntry("dataKind", "FAKE");
        assertThat(group(report, "TREATMENT")).containsEntry("judged", 5L).containsEntry("targetPurchase", 1L).containsEntry("otherPurchase", 1L)
                .containsEntry("inquiry", 1L).containsEntry("unsubscribe", 1L).containsEntry("corrected", 1L).containsEntry("observedRevenueWon", 9000L)
                .containsEntry("hidden", false);
        assertThat(group(report, "CONTROL")).containsEntry("judged", 5L).containsEntry("targetPurchase", 1L);
        assertThat(((Map<?, ?>) report.get("comparison")).get("status")).isEqualTo("INSUFFICIENT_SAMPLE");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> corrections = (List<Map<String, Object>>) report.get("corrections");
        assertThat(corrections).singleElement().satisfies(row -> assertThat((List<?>) row.get("revisions")).hasSize(2));
        assertThat(group(reports.report(org, day.plusDays(1), day.plusDays(3), now), "TREATMENT")).as("다른 기간은 0").containsEntry("assigned", 0L);
    }

    @Test
    void groupsUnderFiveAreHiddenAndOnlyTheFirstEntryOfACustomerCounts() {
        long p = product(30);
        long p2 = product(40);
        LocalDate base = BASE.plusDays(3);
        long first = enrolled("TREATMENT", p, base);
        order(first, p2, at(base, 13, 0));
        flows.evaluate(org, first, at(base.plusDays(30), 11, 0));
        flows.evaluate(org, first, at(base.plusDays(37), 11, 0));
        assertThat(db.queryForObject("SELECT count(*) FROM crm_flow_enrollments WHERE customer_id = ?", Integer.class, first)).as("같은 고객 진입 2건")
                .isEqualTo(2);
        order(first, p, at(base.plusDays(29), 15, 0));
        Instant now = Instant.now();
        outcomes.judgeClosed(org, now);
        Map<String, Object> report = reports.report(org, base.plusDays(27), base.plusDays(40), now);
        assertThat(group(report, "TREATMENT")).containsEntry("assigned", 1L).containsEntry("hidden", true).containsEntry("targetPurchase", null);
        assertThat(group(report, "TREATMENT").get("targetRate")).isNull();
    }
}
