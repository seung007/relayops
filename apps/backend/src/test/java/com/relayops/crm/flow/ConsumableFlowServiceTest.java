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
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class ConsumableFlowServiceTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate BASE = LocalDate.of(2026, 9, 1);

    @Autowired JdbcTemplate db;
    @Autowired ConsumableFlowService flows;
    @Autowired FlowResults results;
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

    List<Map<String, Object>> attempts(long customer) {
        return db.queryForList("SELECT step, status, reason, template_key FROM crm_message_attempts WHERE customer_id = ? ORDER BY step", customer);
    }

    @Test
    void theScheduleIsFixedAndATreatmentCustomerGetsTwoStepsOnce() {
        long p = product(30);
        long c = customerInGroup("TREATMENT", p)[0];
        assertThat(flows.evaluate(org, c, STEP1.minusSeconds(60)).enrolled()).as("예정 전").isEmpty();

        ConsumableFlowService.Evaluation first = flows.evaluate(org, c, STEP1.plus(Duration.ofHours(1)));
        assertThat(first.enrolled()).hasSize(1);
        Map<String, Object> e = enrollment(c);
        assertThat(((Timestamp) e.get("step1_at")).toInstant()).isEqualTo(STEP1);
        assertThat(((Timestamp) e.get("step2_at")).toInstant()).isEqualTo(STEP2);
        assertThat(((Timestamp) e.get("measure_end_at")).toInstant()).isEqualTo(at(BASE.plusDays(35), 10, 0));
        assertThat(attempts(c)).extracting(a -> a.get("status")).containsExactly("ACCEPTED");
        assertThat(attempts(c).get(0).get("template_key")).isEqualTo("CONSUMABLE_REORDER_V1");

        assertThat(flows.evaluate(org, c, STEP1.plus(Duration.ofHours(2))).enrolled()).as("재평가해도 재진입 없음").isEmpty();
        assertThat(attempts(c)).hasSize(1);

        flows.evaluate(org, c, STEP2.plus(Duration.ofHours(1)));
        assertThat(attempts(c)).extracting(a -> a.get("status")).containsExactly("ACCEPTED", "ACCEPTED");
        assertThat(enrollment(c).get("status")).isEqualTo("COMPLETED");
    }

    @Test
    void aSameProductRepurchaseStopsTheRestButAnotherProductDoesNot() {
        long p = product(30);
        long other = product(60);
        long c = customerInGroup("TREATMENT", p)[0];
        flows.evaluate(org, c, STEP1.plus(Duration.ofHours(1)));
        buy(c, other, STEP1.plus(Duration.ofHours(3)));
        flows.evaluate(org, c, STEP1.plus(Duration.ofHours(4)));
        assertThat(enrollment(c).get("status")).as("다른 상품 구매는 계속").isEqualTo("ACTIVE");
        buy(c, p, at(BASE.plusDays(29), 12, 0));
        flows.evaluate(org, c, STEP2.plus(Duration.ofHours(1)));
        assertThat(enrollment(c).get("status")).isEqualTo("STOPPED");
        assertThat(enrollment(c).get("stop_reason")).isEqualTo("PURCHASE");
        assertThat(attempts(c)).as("2단계는 보내지 않음").hasSize(1);
    }

    @Autowired FlowEvaluationRuns runs;

    /**
     * 자정을 넘겨 이어지는 하루 실행(부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정): 선정은 실행 행의 기준일·기준 시각(D일 23:59:30)으로 하고
     * 근거의 basisDate·stateGate도 D일. 발송 판단은 실제 지금 시각이라 기한이 지난 단계는 EXPIRED(보내지 않음).
     */
    @Test
    void aRunPastMidnightSelectsWithItsOwnBasisDayAndSendsOnlyByTheRealClock() throws Exception {
        long p = product(30);
        long c = customerInGroup("TREATMENT", p)[0];
        LocalDate day = BASE.plusDays(27);
        Instant asOf = at(day, 23, 59).plusSeconds(30);
        long stateJob = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status, finished_at)
                VALUES (?, 'crm.customer-state', ?, 'SCHEDULED', 0, ?, 'SUCCEEDED', ?)
                ON CONFLICT (organization_id, job_key, basis_date, purpose, revision) DO UPDATE SET status = 'SUCCEEDED' RETURNING id""", Long.class,
                org, java.sql.Date.valueOf(day), Timestamp.from(at(day, 1, 0)), Timestamp.from(at(day, 1, 5)));
        long flowJob = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, input_watermark, status)
                VALUES (?, 'crm.flow-evaluation.CONSUMABLE_REORDER_V1', ?, 'SCHEDULED', 0, ?, (SELECT max(id) FROM orders WHERE organization_id = ?), 'READY')
                ON CONFLICT (organization_id, job_key, basis_date, purpose, revision) DO UPDATE SET as_of_at = EXCLUDED.as_of_at,
                    input_watermark = EXCLUDED.input_watermark RETURNING id""", Long.class, org, java.sql.Date.valueOf(day), Timestamp.from(asOf), org);

        runs.evaluateInRun(org, c, 0, flowJob, day);

        JsonNode snapshot = new ObjectMapper().readTree(db.queryForObject("SELECT input_snapshot::text FROM crm_flow_enrollments WHERE customer_id = ?",
                String.class, c));
        assertThat(snapshot.get("basisDate").asText()).isEqualTo(day.toString());
        assertThat(Instant.parse(snapshot.get("evaluatedAt").asText())).isEqualTo(asOf);
        assertThat(snapshot.get("stateGate").get("jobRunId").asLong()).isEqualTo(stateJob);
        assertThat(snapshot.get("stateGate").get("basisDate").asText()).isEqualTo(day.toString());
        assertThat(snapshot.get("flowJobRunId").asLong()).isEqualTo(flowJob);
        assertThat(snapshot.get("inputBoundary").get("kind").asText()).as("사건 번호가 없는 실행 행(V44 이전)은 주문 ID 경계로 이어 감, 숫자를 다시 해석하지 않음")
                .isEqualTo("ORDER_ID");
        assertThat(attempts(c)).extracting(a -> a.get("status")).as("지금 시각으로는 1·2단계 기한이 모두 지나 보내지 않음").containsExactly("EXPIRED", "EXPIRED");
    }

    /** 발송 직전 최신 수신 동의 검사(부록 B-8 "고객 상태 조회의 발행 결과 읽기"의 흐름 경계): 진입 뒤 철회하면 다음 단계를 보내지 않음. */
    @Test
    void aConsentWithdrawalAfterEntryStopsTheNextStepBeforeSending() {
        long p = product(30);
        long c = customerInGroup("TREATMENT", p)[0];
        flows.evaluate(org, c, STEP1.plus(Duration.ofHours(1)));
        assertThat(attempts(c)).extracting(a -> a.get("status")).containsExactly("ACCEPTED");
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'REVOKED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, c, "revoke-" + c,
                Timestamp.from(at(BASE.plusDays(29), 9, 0)));
        flows.evaluate(org, c, STEP2.plus(Duration.ofHours(1)));
        assertThat(enrollment(c).get("status")).isEqualTo("STOPPED");
        assertThat(enrollment(c).get("stop_reason")).isEqualTo("CONSENT");
        assertThat(attempts(c)).as("2단계는 보내지 않음").hasSize(1);
    }

    @Test
    void controlCustomersAreEnrolledAndMeasuredWithoutMessages() {
        long p = product(30);
        long c = customerInGroup("CONTROL", p)[0];
        flows.evaluate(org, c, STEP1.plus(Duration.ofHours(1)));
        assertThat(enrollment(c).get("experiment_group")).isEqualTo("CONTROL");
        flows.evaluate(org, c, STEP2.plus(Duration.ofHours(49)));
        assertThat(attempts(c)).isEmpty();
        assertThat(enrollment(c).get("status")).isEqualTo("COMPLETED");
    }

    @Test
    void gatesBlockEntryWithReasons() {
        long p = product(30);
        long noConsent = customer(false);
        buy(noConsent, p, at(BASE, 12, 0));
        assertThat(flows.evaluate(org, noConsent, STEP1.plus(Duration.ofHours(1))).skippedReasons()).containsExactly("CONSENT_NOT_GRANTED");

        long recovering = customer(true);
        buy(recovering, p, at(BASE, 12, 0));
        db.update("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, message_status, settings_version_id)
                VALUES (?, ?, ?, now(), 'CONTROL', '{}', now() + interval '7 days', 'NOT_APPLICABLE_CONTROL', 0)""", org, recovering, BASE);
        assertThat(flows.evaluate(org, recovering, STEP1.plus(Duration.ofHours(1))).skippedReasons()).containsExactly("RECOVERY_IN_PROGRESS");

        long late = customer(true);
        buy(late, p, at(BASE, 12, 0));
        ConsumableFlowService.Evaluation missed = flows.evaluate(org, late, STEP1.plus(Duration.ofHours(48)));
        assertThat(missed.enrolled()).isEmpty();
        assertThat(missed.missed()).as("48시간 지난 예정은 따라잡지 않음").isEqualTo(1);

        long beforeActivation = customer(true);
        buy(beforeActivation, p, at(BASE.minusDays(40), 12, 0));
        assertThat(flows.evaluate(org, beforeActivation, at(BASE.minusDays(13), 11, 0)).enrolled()).as("켠 시각 전 예정").isEmpty();
    }

    @Test
    void oneActivePromotionPerCustomerAndTheEarliestProductWins() {
        long p30 = product(30);
        long p20 = product(20);
        long c = customer(true);
        buy(c, p30, at(BASE, 12, 0));
        buy(c, p20, at(BASE.plusDays(10), 12, 0));
        // p20: 9월 11일 + 17일 = 9월 28일 10:00, p30도 9월 28일 10:00 → 같은 예정이면 상품 ID 순
        ConsumableFlowService.Evaluation result = flows.evaluate(org, c, STEP1.plus(Duration.ofHours(1)));
        assertThat(result.enrolled()).hasSize(1);
        assertThat(((Number) enrollment(c).get("product_id")).longValue()).isEqualTo(Math.min(p30, p20));
        assertThat(result.skippedReasons()).contains("OTHER_PRODUCTS_WAIT_FOR_CUSTOMER_SLOT");
    }

    @Test
    void theAdCapAndTheApologyVariantApplyAtSendTime() {
        long p = product(30);
        long capped = customerInGroup("TREATMENT", p)[0];
        long recovery = db.queryForObject("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, auto_step_status, send_basis_at, send_expires_at, message_status, settings_version_id)
                VALUES (?, ?, ?, now(), 'TREATMENT', '{}', now() + interval '7 days', 'READY', now(), now() + interval '48 hours', 'ACCEPTED', 0) RETURNING id""",
                Long.class, org, capped, BASE.minusDays(100));
        for (int i = 1; i <= 2; i++) {
            db.update("""
                    INSERT INTO crm_message_attempts(organization_id, customer_id, entry_id, step, channel, idempotency_key, template_key, status,
                        attempted_at, expires_at, purpose)
                    VALUES (?, ?, ?, ?, 'FAKE_EMAIL', ?, 'X', 'ACCEPTED', ?, ?, 'ADVERTISING')""", org, capped, recovery, i, "cap-" + capped + "-" + i,
                    Timestamp.from(STEP1.minus(Duration.ofHours(10 * i))), Timestamp.from(STEP1));
        }
        flows.evaluate(org, capped, STEP1.plus(Duration.ofHours(1)));
        assertThat(attempts(capped)).filteredOn(a -> a.get("template_key").toString().startsWith("CONSUMABLE"))
                .extracting(a -> a.get("reason")).containsExactly("AD_CAP");

        long apology = customerInGroup("TREATMENT", p)[0];
        db.update("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '열린 상담', 'IN_PROGRESS')", org, apology);
        flows.evaluate(org, apology, STEP1.plus(Duration.ofHours(1)));
        assertThat(attempts(apology).get(0).get("template_key")).isEqualTo("CONSUMABLE_REORDER_APOLOGY_V1");
    }

    @Test
    void newcombeMatchesThePublishedExampleAndSmallSamplesAreFlagged() {
        double[] ci = FlowResults.newcombe(56, 70, 48, 80);
        assertThat(ci[0]).isCloseTo(0.2, within(1e-9));
        assertThat(ci[1]).isCloseTo(0.0524, within(5e-4));
        assertThat(ci[2]).isCloseTo(0.3339, within(5e-4));
        Map<String, Object> view = results.results(org, Instant.now());
        assertThat(view.get("dataKind")).isEqualTo("FAKE");
        assertThat(((Map<?, ?>) view.get("comparison")).get("status")).isEqualTo("INSUFFICIENT_SAMPLE");
    }
}
