package com.relayops.crm.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import static org.assertj.core.api.Assertions.within;

/**
 * 소모품 재구매 흐름(부록 B-6, B-8 "소모품 재구매 흐름 첫 구현"). 평가 시각을 인자로 넘겨 일정·창·기한을 결정적으로 확인한다.
 * 상품 주기 30일, 기준 구매 9월 1일 12:00 → 1단계 9월 28일 10:00, 2단계 10월 1일 10:00, 측정 종료 10월 6일 10:00(모두 KST, 합성).
 */
/**
 * 흐름 기준 조정(흐름 파일 1번 ⑨ 문의 층·흐름 효과 층). 표본 전에는 제안하지 않고, CS 팀장 의견을 붙인 문의 층 제안을 마케팅 담당자가 승인하면
 * 새 진입부터 1단계 판이 적용되며 이미 진입한 고객의 2단계·대조군은 그대로다. 자기 요청 결정 금지, 문구 변경은 기존 A/B로 시작, 효과 검토는 표본 부족이면 관측 중.
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class FlowAdjustmentTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate BASE = LocalDate.of(2026, 9, 1);

    @Autowired JdbcTemplate db;
    @Autowired ConsumableFlowService flows;
    @Autowired FlowAdjustments adjustments;
    long org;
    long marketer;
    long manager;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        marketer = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-marketer@f0.relayops.test'", Long.class);
        manager = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-manager@f0.relayops.test'", Long.class);
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at, control_percent) VALUES (?, 'CONSUMABLE_REORDER_V1', TRUE, ?, 10)
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = TRUE, activated_at = EXCLUDED.activated_at, control_percent = 10,
                    emergency_paused = FALSE""", org, Timestamp.from(at(BASE.minusDays(1), 9, 0)));
    }

    static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(SEOUL).toInstant();
    }

    static final Instant STEP1 = at(BASE.plusDays(27), 10, 0);
    static final Instant STEP2 = at(BASE.plusDays(30), 10, 0);

    long product(int cycleDays) {
        long id = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SKU-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, ?, '합성', ?)",
                org, id, cycleDays, marketer);
        return id;
    }

    long customer(boolean consent) {
        long id = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "flow-" + System.nanoTime());
        if (consent) {
            db.update("""
                    INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                    VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, id, "consent-" + id,
                    Timestamp.from(at(BASE.minusDays(30), 9, 0)));
        }
        return id;
    }

    long buy(long customer, long product, Instant when) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "ORD-" + System.nanoTime(), Timestamp.from(when));
        return db.queryForObject("""
                INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?) RETURNING id""",
                Long.class, org, order, product);
    }

    /** 원하는 군이 나올 때까지 같은 날 기준 구매를 만든다(배정은 진입 때 해시로 고정되므로 시험이 군을 고른다). */
    long[] customerInGroup(String group, long product) {
        while (true) {
            long c = customer(true);
            long line = buy(c, product, at(BASE, 12, 0));
            boolean control = ConsumableFlowService.bucket(org, c, product, line) < 10;
            if (control == "CONTROL".equals(group)) return new long[]{c, line};
            db.update("DELETE FROM order_items WHERE id = ?", line);
        }
    }

    Map<String, Object> enrollment(long customer) {
        return db.queryForMap("SELECT * FROM crm_flow_enrollments WHERE customer_id = ?", customer);
    }

    int attempts(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE customer_id = ?", Integer.class, customer);
    }

    @Test
    void anInquiryProposalNeedsSampleThenAppliesOneStepOnlyToNewEnrollments() {
        Instant now = STEP1.plus(Duration.ofHours(1));
        assertThat(adjustments.proposeInquiry(org, manager, "REDUCE_TO_ONE_STEP", null, "2단계 뒤 문의가 많음", now).status())
                .as("발송 전: 표본 없음").isEqualTo("INSUFFICIENT_SAMPLE");
        long p = product(30);
        long first = customerInGroup("TREATMENT", p)[0];
        flows.evaluate(org, first, now);
        for (int i = 1; i < FlowAdjustments.MIN_ACCEPTED_PER_STEP; i++) flows.evaluate(org, customerInGroup("TREATMENT", p)[0], now);
        assertThat(adjustments.reviewEffect(org, marketer, now).status()).as("대조군이 닫히기 전").isEqualTo("OBSERVING");

        FlowAdjustments.Outcome proposed = adjustments.proposeInquiry(org, manager, "REDUCE_TO_ONE_STEP", null, "1차 뒤 남은 양 문의 반복", now);
        assertThat(proposed.status()).isEqualTo("PROPOSED");
        assertThat(adjustments.proposeInquiry(org, manager, "REDUCE_TO_ONE_STEP", null, "다시", now).status()).isEqualTo("OPEN_PROPOSAL_EXISTS");
        assertThat(adjustments.decide(org, proposed.adjustmentId(), manager, true, "내 제안", now).failure()).isEqualTo("SELF_DECISION_FORBIDDEN");
        FlowAdjustments.Decided approved = adjustments.decide(org, proposed.adjustmentId(), marketer, true, "문의 비율 근거로 1단계", now);
        assertThat(approved.failure()).isNull();
        assertThat(approved.view().get("status")).isEqualTo("APPROVED");
        assertThat(adjustments.stepSetting(org)).isEqualTo(new FlowAdjustments.StepSetting(1, 1));
        assertThat(db.queryForObject("SELECT basis->'inquiryRates'->0->>'acceptedCustomers' FROM crm_flow_adjustments WHERE id = ?", String.class,
                proposed.adjustmentId())).as("근거 지표를 제안에 남김").isEqualTo(Integer.toString(FlowAdjustments.MIN_ACCEPTED_PER_STEP));

        // 승인 전에 진입한 고객: 2단계까지 그대로
        flows.evaluate(org, first, STEP2.plus(Duration.ofHours(1)));
        assertThat(attempts(first)).isEqualTo(2);
        // 승인 뒤 새로 진입한 고객: 1단계만 보내고 완료, 측정 끝은 같은 정의
        long later = customerInGroup("TREATMENT", p)[0];
        flows.evaluate(org, later, now);
        Map<String, Object> e = enrollment(later);
        assertThat(e.get("step_count")).isEqualTo(1);
        assertThat(e.get("step_setting_version")).isEqualTo(1);
        flows.evaluate(org, later, STEP2.plus(Duration.ofHours(1)));
        assertThat(attempts(later)).isEqualTo(1);
        assertThat(enrollment(later).get("status")).isEqualTo("COMPLETED");
        assertThat(((Timestamp) e.get("measure_end_at")).toInstant()).isEqualTo(at(BASE.plusDays(35), 10, 0));
        assertThat(adjustments.proposeInquiry(org, manager, "REDUCE_TO_ONE_STEP", null, "또", now).status()).isEqualTo("ALREADY_ONE_STEP");

        // 문구 변경 제안은 기존 A/B로 시작
        FlowAdjustments.Outcome copy = adjustments.proposeInquiry(org, manager, "START_COPY_TEST", "CONSUMABLE_REORDER_REMINDER_V1", "문구가 재고 압박으로 읽힘", now);
        assertThat(copy.status()).isEqualTo("PROPOSED");
        FlowAdjustments.Decided started = adjustments.decide(org, copy.adjustmentId(), marketer, true, "A/B로 확인", now);
        assertThat(started.failure()).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM ab_experiments WHERE organization_id = ? AND decided_at IS NULL", Integer.class, org)).isEqualTo(1);
        FlowAdjustments.Outcome rejectMe = adjustments.proposeInquiry(org, manager, "START_COPY_TEST", "CONSUMABLE_REORDER_REMINDER_V1", "한 번 더", now);
        assertThat(adjustments.decide(org, rejectMe.adjustmentId(), marketer, true, "중복", now).failure()).as("진행 중 A/B").isEqualTo("EXPERIMENT_ALREADY_RUNNING");
        assertThat(adjustments.decide(org, rejectMe.adjustmentId(), marketer, false, "진행 중 실험 결과를 기다림", now).view().get("status")).isEqualTo("REJECTED");
    }
}
