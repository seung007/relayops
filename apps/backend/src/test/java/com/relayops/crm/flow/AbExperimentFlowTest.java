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
 * 문구 A/B를 흐름 진입·발송·하루 판정에 연결(설계서 2부 5장 "문구·혜택 A/B", 시험표 AB2·AB6·AB9·AB10). 기준 구매 9월 1일 12:00(KST, 합성),
 * 상품 주기 30일 → 1단계 9월 28일 10:00, 2단계 10월 1일 10:00, 귀속 종료 10월 6일 10:00.
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class AbExperimentFlowTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate BASE = LocalDate.of(2026, 9, 1);

    @Autowired JdbcTemplate db;
    @Autowired ConsumableFlowService flows;
    @Autowired AbExperiments experiments;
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
        // 시험마다 새 실험: 이전 시험의 진행 중 실험을 끝낸다(판정 행 없이 상태만, 시험 전용)
        db.update("UPDATE ab_experiments SET status = 'DECIDED', decided_at = now() WHERE organization_id = ? AND status = 'RUNNING'", org);
    }

    static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(SEOUL).toInstant();
    }

    static Instant step1(LocalDate base) {
        return at(base.plusDays(27), 10, 0);
    }

    long product(int cycleDays) {
        long id = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SKU-AB-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, ?, '합성', ?)",
                org, id, cycleDays, marketer);
        return id;
    }

    long customer() {
        long id = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "ab-" + System.nanoTime());
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, id, "consent-ab-" + id,
                Timestamp.from(at(BASE.minusDays(30), 9, 0)));
        return id;
    }

    long buy(long customer, long product, Instant when) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "ORD-AB-" + System.nanoTime(), Timestamp.from(when));
        return db.queryForObject("""
                INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?) RETURNING id""",
                Long.class, org, order, product);
    }

    /** 발송군에 들고(흐름 해시) 원하는 변형(실험 해시, variant가 null이면 아무 변형)인 고객을 만든다. */
    long treatmentCustomer(long product, LocalDate base, Long experiment, String variant) {
        while (true) {
            long c = customer();
            long line = buy(c, product, at(base, 12, 0));
            boolean treatment = ConsumableFlowService.bucket(org, c, product, line) >= 10;
            boolean wanted = variant == null || experiment == null || variant.equals(AbExperiments.variant(org, experiment, c));
            if (treatment && wanted) return c;
            db.update("DELETE FROM order_items WHERE id = ?", line);
        }
    }

    Map<String, Object> enrollment(long customer, long product) {
        return db.queryForMap("SELECT * FROM crm_flow_enrollments WHERE customer_id = ? AND product_id = ?", customer, product);
    }

    List<String> templates(long customer) {
        return db.queryForList("SELECT template_key FROM crm_message_attempts WHERE customer_id = ? ORDER BY enrollment_id, step", String.class, customer);
    }

    /** B는 지금 기본 문구가 아닌 준비 문구(다른 시험의 판정으로 기본이 바뀌어 있을 수 있음). */
    long start(Instant when, int days) {
        String other = "CONSUMABLE_REORDER_V1".equals(experiments.messageDefault(org).templateKey()) ? "CONSUMABLE_REORDER_REMINDER_V1" : "CONSUMABLE_REORDER_V1";
        AbExperiments.Started started = experiments.start(org, other, days, "합성 문구 실험", marketer, when);
        assertThat(started.failure()).isNull();
        return started.id();
    }

    String template(long experiment, String variant) {
        return db.queryForObject("SELECT template_key FROM ab_variants WHERE experiment_id = ? AND variant_key = ?", String.class, experiment, variant);
    }

    @Test
    void ab2_theSameCustomerIsOneSampleAcrossRepeatedEnrollmentsAndMessages() {
        long experiment = start(at(BASE.plusDays(20), 9, 0), 30);
        long p1 = product(30);
        long p2 = product(40);
        long c;
        while (true) {
            c = treatmentCustomer(p1, BASE, experiment, null);
            long line2 = buy(c, p2, at(BASE, 12, 0));
            if (ConsumableFlowService.bucket(org, c, p2, line2) >= 10) break;
        }
        flows.evaluate(org, c, step1(BASE).plus(Duration.ofHours(1)));
        flows.evaluate(org, c, at(BASE.plusDays(30), 11, 0));
        flows.evaluate(org, c, at(BASE.plusDays(37), 11, 0));
        flows.evaluate(org, c, at(BASE.plusDays(40), 11, 0));

        String variant = AbExperiments.variant(org, experiment, c);
        String template = template(experiment, variant);
        assertThat(templates(c)).as("두 진입·네 번 발송 모두 같은 변형 문구").hasSize(4).containsOnly(template);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_flow_enrollments WHERE customer_id = ? AND ab_experiment_id = ?", Integer.class, c, experiment))
                .isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_flow_enrollments WHERE customer_id = ? AND ab_sample", Integer.class, c))
                .as("표본은 첫 진입 1건").isEqualTo(1);
        assertThat(experiments.counts(org, experiment, at(BASE.plusDays(60), 0, 0)).get(variant).assigned()).isEqualTo(1);
        long sampled = c;
        assertThatThrownBy(() -> db.update("UPDATE crm_flow_enrollments SET ab_sample = TRUE WHERE customer_id = ? AND product_id = ?", sampled, p2))
                .as("같은 고객 두 번째 표본은 DB가 거절").hasMessageContaining("crm_flow_enrollments_ab_one_sample");
    }

    @Test
    void ab6_ab9_ab10_deadlineChoiceAppliesOnlyToNewEnrollmentsAndOpenWindowsAreNotSampled() {
        long experiment = start(at(BASE.plusDays(27), 0, 0), 1);
        String tA = template(experiment, "A");
        String tB = template(experiment, "B");
        long p = product(30);
        long a = treatmentCustomer(p, BASE, experiment, "A");
        long b = treatmentCustomer(p, BASE, experiment, "B");
        long control = customer();
        long controlLine;
        while (true) {
            controlLine = buy(control, p, at(BASE, 12, 0));
            if (ConsumableFlowService.bucket(org, control, p, controlLine) < 10) break;
            db.update("DELETE FROM order_items WHERE id = ?", controlLine);
        }
        Instant enrolled = step1(BASE).plus(Duration.ofHours(1));
        for (long c : new long[]{a, b, control}) flows.evaluate(org, c, enrolled);
        assertThat(enrollment(a, p).get("ab_variant")).isEqualTo("A");
        assertThat(enrollment(b, p).get("message_template_key")).isEqualTo(tB);
        assertThat(enrollment(control, p).get("ab_experiment_id")).as("대조군은 실험 밖").isNull();
        assertThat(templates(a)).containsExactly(tA);
        assertThat(templates(b)).containsExactly(tB);

        // AB10: B는 귀속 기간 안에 이미 샀지만 창이 열려 있으면 표본 밖(관측 중)
        buy(b, p, at(BASE.plusDays(29), 15, 0));
        Instant mid = at(BASE.plusDays(30), 12, 0);
        experiments.decideRunning(org, null, mid);
        Map<String, Object> running = experiments.experiment(org, experiment, mid).orElseThrow();
        assertThat(running.get("status")).isEqualTo("RUNNING");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> midVariants = (List<Map<String, Object>>) ((Map<String, Object>) running.get("observation")).get("variants");
        assertThat(midVariants).allSatisfy(v -> {
            assertThat(v.get("closedCustomers")).isEqualTo(0);
            assertThat(v.get("conversions")).isEqualTo(0);
            assertThat(v.get("observingCustomers")).isEqualTo(1);
        });

        // 모집 기한 뒤 들어온 진행 중 고객(문구는 진입 때 기본 A로 고정)
        LocalDate laterBase = BASE.plusDays(7);
        long inProgress = treatmentCustomer(p, laterBase, null, null);
        flows.evaluate(org, inProgress, step1(laterBase).plus(Duration.ofHours(1)));
        assertThat(enrollment(inProgress, p).get("ab_experiment_id")).as("모집 기한 뒤는 표본 아님").isNull();
        assertThat(enrollment(inProgress, p).get("message_template_key")).isEqualTo(tA);

        // AB9: 모든 표본의 창이 닫힌 뒤 최종 판정 → 기한 종료, 관측 전환율이 높은 B
        Instant decided = at(BASE.plusDays(35), 11, 0);
        experiments.decideRunning(org, 77L, decided);
        Map<String, Object> decision = db.queryForMap("SELECT * FROM ab_decisions WHERE experiment_id = ?", experiment);
        assertThat(decision.get("kind")).isEqualTo("DEADLINE_OBSERVED");
        assertThat(decision.get("winner_variant")).isEqualTo("B");
        assertThat(decision.get("job_run_id")).isEqualTo(77L);
        assertThat(experiments.messageDefault(org).templateKey()).isEqualTo(tB);
        experiments.decideRunning(org, 78L, decided.plus(Duration.ofDays(1)));
        assertThat(db.queryForObject("SELECT count(*) FROM ab_decisions WHERE experiment_id = ?", Integer.class, experiment)).as("판정 한 번").isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_flow_message_versions WHERE organization_id = ? AND decision_id = ?", Integer.class, org,
                decision.get("id"))).isEqualTo(1);

        // AB6: 진행 중 진입의 2단계는 옛 문구, 판정 뒤 새 진입은 새 기본
        flows.evaluate(org, inProgress, at(laterBase.plusDays(30), 11, 0));
        assertThat(templates(inProgress)).containsExactly(tA, tA);
        LocalDate newBase = BASE.plusDays(10);
        long fresh = treatmentCustomer(p, newBase, null, null);
        flows.evaluate(org, fresh, step1(newBase).plus(Duration.ofHours(1)));
        assertThat(enrollment(fresh, p).get("message_template_key")).isEqualTo(tB);
        assertThat(templates(fresh)).containsExactly(tB);
        assertThatThrownBy(() -> db.update("UPDATE ab_decisions SET kind = 'KEEP_DEFAULT' WHERE experiment_id = ?", experiment))
                .hasMessageContaining("append-only");
    }

    @Test
    void ab1_aSignificantWinnerIsDecidedMidwayFromClosedSamplesOnly() {
        long experiment = start(at(BASE, 9, 0), 60);
        long p = product(30);
        // 변형마다 표본 650명, 그중 귀속 끝난 고객 601명(A 전환 60·B 전환 95), 나머지 49명은 창이 열린 채 이미 구매(AB10과 같이 표본 밖)
        Instant enrolledAt = at(BASE.plusDays(27), 11, 0);
        Instant closedEnd = at(BASE.plusDays(35), 10, 0);
        Instant openEnd = at(BASE.plusDays(80), 10, 0);
        for (String variant : new String[]{"A", "B"}) {
            int conversions = "A".equals(variant) ? 60 : 95;
            db.update("""
                    WITH c AS (
                        INSERT INTO customers(organization_id, external_key, name)
                        SELECT ?, 'ab-bulk-' || ? || '-' || g, '합성 고객' FROM generate_series(1, 650) g RETURNING id),
                    numbered AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM c),
                    e AS (
                        INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id, base_purchase_date,
                            product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at, status,
                            message_template_key, message_version, ab_experiment_id, ab_variant, ab_sample)
                        SELECT ?, 'CONSUMABLE_REORDER_V1', id, ?, 0, 0, ?, 1, 30, ?, ?, CASE WHEN n <= 601 THEN ?::timestamptz ELSE ?::timestamptz END, 'TREATMENT', ?, 'COMPLETED',
                            ?, 0, ?, ?, TRUE FROM numbered RETURNING customer_id),
                    buyers AS (SELECT id, n FROM numbered WHERE n <= ? OR n > 601),
                    o AS (
                        INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at)
                        SELECT ?, id, 'ORD-AB-BULK-' || ? || '-' || n, 'PAID', 9000, ? FROM buyers RETURNING id)
                    INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id)
                    SELECT ?, id, '합성 세제', 1, 9000, ? FROM o""",
                    org, variant, org, p, BASE, Timestamp.from(at(BASE.plusDays(27), 10, 0)), Timestamp.from(at(BASE.plusDays(30), 10, 0)),
                    Timestamp.from(closedEnd), Timestamp.from(openEnd), Timestamp.from(enrolledAt), template(experiment, variant), experiment, variant, conversions,
                    org, variant, Timestamp.from(at(BASE.plusDays(29), 12, 0)), org, p);
        }
        Instant now = at(BASE.plusDays(36), 11, 0);
        Map<String, AbExperiments.VariantCounts> counts = experiments.counts(org, experiment, now);
        assertThat(counts.get("A")).isEqualTo(new AbExperiments.VariantCounts(650, 601, 60));
        assertThat(counts.get("B")).isEqualTo(new AbExperiments.VariantCounts(650, 601, 95));

        experiments.decideRunning(org, null, now);
        Map<String, Object> decision = db.queryForMap("SELECT * FROM ab_decisions WHERE experiment_id = ?", experiment);
        assertThat(decision.get("kind")).as("모집 기한 전이라도 조건 충족이면 승자").isEqualTo("WINNER_SIGNIFICANT");
        assertThat(decision.get("winner_variant")).isEqualTo("B");
        assertThat((Double) decision.get("win_probability_b")).isGreaterThan(0.9);
        assertThat((Double) decision.get("overlap")).isLessThan(0.1);
        assertThat(experiments.messageDefault(org).templateKey()).isEqualTo(template(experiment, "B"));
    }

    @Test
    void onlyOneExperimentRunsAndBMustDifferFromTheCurrentDefault() {
        long first = start(at(BASE, 9, 0), 14);
        assertThat(experiments.start(org, template(first, "B"), 14, "두 번째", marketer, at(BASE, 10, 0)).failure())
                .isEqualTo("EXPERIMENT_ALREADY_RUNNING");
        db.update("UPDATE ab_experiments SET status = 'DECIDED', decided_at = now() WHERE id = ?", first);
        String current = experiments.messageDefault(org).templateKey();
        assertThat(experiments.start(org, current, 14, "같은 문구", marketer, at(BASE, 10, 0)).failure()).isEqualTo("INVALID_VARIANT");
        assertThat(experiments.start(org, "CONSUMABLE_REORDER_APOLOGY_V1", 14, "사과형", marketer, at(BASE, 10, 0)).failure())
                .as("사과형은 상태 조건 문구라 변형 아님").isEqualTo("INVALID_VARIANT");
        assertThat(experiments.start(org, "CONSUMABLE_REORDER_V1".equals(current) ? "CONSUMABLE_REORDER_REMINDER_V1" : "CONSUMABLE_REORDER_V1", 0, "기간",
                marketer, at(BASE, 10, 0)).failure()).isEqualTo("INVALID_RECRUIT_DAYS");
    }
}
