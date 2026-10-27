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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 흐름 메시지 FAKE 발송의 B-9 시험 계약과 재시도(무료 배포 최종 보강 R2). 업무 시각은 인자로 넘기는 합성 시계이고 실제로 기다리지 않는다.
 * 상품 주기 30일, 기준 구매 기준일 12:00 → 1단계 기준일+27일 10:00(KST). 발송 창은 10:00~18:00, 단계 유효 48시간(기존 규칙 그대로).
 * 외부 호출은 FAKE 대행사 기록(crm_fake_channel_requests)으로만 세고, 그 밖의 발송 길은 없다.
 */
@SpringBootTest(properties = {"relayops.crm.flow-dispatch.per-company-per-minute=50", "relayops.crm.fake-channel.timeout=PT0.2S"})
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class FlowDispatchRetryTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired JdbcTemplate db;
    @Autowired ConsumableFlowService flows;
    @Autowired FakeMessageChannel channel;
    long org;
    long marketer;
    long product;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        marketer = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-marketer@f0.relayops.test'", Long.class);
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at, control_percent) VALUES (?, 'CONSUMABLE_REORDER_V1', TRUE, ?, 10)
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = TRUE, activated_at = EXCLUDED.activated_at, control_percent = 10,
                    emergency_paused = FALSE""", org, Timestamp.from(at(LocalDate.of(2026, 1, 1), 9, 0)));
        product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SKU-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                org, product, marketer);
    }

    static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(SEOUL).toInstant();
    }

    /** 시험마다 다른 기준일(분당 한도 창이 겹치지 않게). */
    record Scene(LocalDate base, long customer, long line) {
        Instant step1() {
            return at(base.plusDays(27), 10, 0);
        }

        String key1(long enrollment) {
            return "flow:" + enrollment + ":1:FAKE_EMAIL";
        }
    }

    Scene treatment(LocalDate base) {
        return scene(base, false);
    }

    /** 원하는 군이 나올 때까지 같은 날 기준 구매를 만든다(배정은 진입 때 해시로 고정되므로 시험이 군을 고른다). */
    Scene scene(LocalDate base, boolean control) {
        while (true) {
            long c = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                    Long.class, org, "retry-" + System.nanoTime());
            db.update("""
                    INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                    VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, c, "consent-" + c,
                    Timestamp.from(at(base.minusDays(30), 9, 0)));
            long line = buy(c, at(base, 12, 0));
            if ((ConsumableFlowService.bucket(org, c, product, line) < 10) == control) return new Scene(base, c, line);
            db.update("DELETE FROM order_items WHERE id = ?", line);
        }
    }

    long buy(long customer, Instant when) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "ORD-" + System.nanoTime(), Timestamp.from(when));
        return db.queryForObject("""
                INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?) RETURNING id""",
                Long.class, org, order, product);
    }

    void behave(long customer, String behavior, Integer failTimes, Integer retryAfter, Integer delayMs) {
        db.update("INSERT INTO crm_fake_channel_behaviors(organization_id, customer_id, behavior, fail_times, retry_after_seconds, delay_ms) VALUES (?, ?, ?, ?, ?, ?)",
                org, customer, behavior, failTimes, retryAfter, delayMs);
    }

    void revoke(long customer, Instant when) {
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'REVOKED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", org, customer, "revoke-" + customer,
                Timestamp.from(when));
    }

    long enrollment(long customer) {
        return db.queryForObject("SELECT id FROM crm_flow_enrollments WHERE customer_id = ?", Long.class, customer);
    }

    Map<String, Object> attempt(long customer, int step) {
        return db.queryForMap("SELECT * FROM crm_message_attempts WHERE customer_id = ? AND step = ?", customer, step);
    }

    Instant scheduled(long customer) {
        return ((Timestamp) attempt(customer, 1).get("scheduled_at")).toInstant();
    }

    int calls(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_fake_channel_requests WHERE customer_id = ?", Integer.class, customer);
    }

    int accepts(String key) {
        return db.queryForObject("SELECT count(*) FROM crm_fake_channel_accepts WHERE idempotency_key = ?", Integer.class, key);
    }

    /** 발송 스캔 한 번(일꾼 하나). */
    void scan(Instant now) {
        flows.dispatchDue(org, now, 100, 0, 1);
    }

    @Test
    void aNormalSendIsAcceptedOncePerKeyAndADuplicateResultIsIgnored() {
        Scene s = treatment(LocalDate.of(2026, 2, 1));
        flows.evaluate(org, s.customer(), s.step1().plus(Duration.ofHours(1)));
        String key = s.key1(enrollment(s.customer()));
        Map<String, Object> a = attempt(s.customer(), 1);
        assertThat(a.get("status")).isEqualTo("ACCEPTED");
        assertThat((String) a.get("provider_request_id")).startsWith("fake-");
        assertThat(calls(s.customer())).isEqualTo(1);
        flows.evaluate(org, s.customer(), s.step1().plus(Duration.ofHours(2)));
        scan(s.step1().plus(Duration.ofHours(2)));
        assertThat(calls(s.customer())).as("접수된 키는 다시 부르지 않음").isEqualTo(1);

        // 같은 키로 다시 불러도 접수는 하나, 같은 접수 번호(키별 1접수)
        FakeMessageChannel.Response again = channel.send(org, s.customer(), key, s.step1().plus(Duration.ofHours(3)));
        assertThat(again.kind()).isEqualTo(FakeMessageChannel.Kind.ACCEPTED);
        assertThat(again.providerRequestId()).isEqualTo(a.get("provider_request_id"));
        assertThat(accepts(key)).isEqualTo(1);
        assertThat(calls(s.customer())).isEqualTo(2);

        Instant delivered = s.step1().plus(Duration.ofHours(1)).plusSeconds(5);
        assertThat(channel.receiveResult(org, key, "r-1", delivered)).isTrue();
        assertThat(channel.receiveResult(org, key, "r-1", delivered.plusSeconds(60))).as("중복 결과").isFalse();
        assertThat(((Timestamp) attempt(s.customer(), 1).get("delivered_at")).toInstant()).isEqualTo(delivered);
        assertThat(channel.receiveResult(org, "flow:0:1:FAKE_EMAIL", "r-x", delivered)).as("접수 없는 키의 결과").isFalse();
    }

    @Test
    void controlAndNoConsentAndRevokedCustomersCauseNoCalls() {
        LocalDate base = LocalDate.of(2026, 2, 10);
        long control = scene(base, true).customer();
        flows.evaluate(org, control, at(base.plusDays(27), 11, 0));
        assertThat(db.queryForObject("SELECT experiment_group FROM crm_flow_enrollments WHERE customer_id = ?", String.class, control)).isEqualTo("CONTROL");

        Scene revoked = treatment(base);
        revoke(revoked.customer(), at(base.plusDays(1), 9, 0));
        long noConsent = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "noconsent-" + System.nanoTime());
        buy(noConsent, at(base, 12, 0));
        for (long c : new long[]{revoked.customer(), noConsent}) {
            assertThat(flows.evaluate(org, c, at(base.plusDays(27), 11, 0)).skippedReasons()).contains("CONSENT_NOT_GRANTED");
        }
        for (long c : new long[]{control, revoked.customer(), noConsent}) {
            assertThat(db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE customer_id = ?", Integer.class, c)).isZero();
            assertThat(calls(c)).isZero();
        }
    }

    @Test
    void aPurchaseBetweenSchedulingAndSendingStopsTheSendWithoutACall() {
        Scene s = treatment(LocalDate.of(2026, 2, 20));
        // 19:00에 진입: 발송 창(10~18시) 밖이라 다음 날 10:00으로 예약
        flows.evaluate(org, s.customer(), s.step1().plus(Duration.ofHours(9)));
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("SCHEDULED");
        assertThat(scheduled(s.customer())).isEqualTo(s.step1().plus(Duration.ofDays(1)));
        buy(s.customer(), s.step1().plus(Duration.ofHours(10)));
        scan(s.step1().plus(Duration.ofDays(1)));
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("SKIPPED");
        assertThat(attempt(s.customer(), 1).get("reason")).isEqualTo("ENROLLMENT_STOPPED_PURCHASE");
        assertThat(calls(s.customer())).isZero();
    }

    @Test
    void aClearNonAcceptRetriesAfterAJitteredMinuteAndNotBefore() {
        Scene s = treatment(LocalDate.of(2026, 3, 1));
        behave(s.customer(), "FAILED_RETRYABLE", 1, null, null);
        Instant t0 = s.step1().plus(Duration.ofHours(1));
        flows.evaluate(org, s.customer(), t0);
        String key = s.key1(enrollment(s.customer()));
        Map<String, Object> a = attempt(s.customer(), 1);
        assertThat(a.get("status")).isEqualTo("SCHEDULED");
        assertThat(a.get("attempts")).isEqualTo(1);
        assertThat(a.get("last_response")).isEqualTo("FAKE_CHANNEL_FAILED");
        Instant retry = scheduled(s.customer());
        assertThat(retry).isEqualTo(ConsumableFlowService.nextRetry(key, 1, t0, null));
        assertThat(Duration.between(t0, retry)).isBetween(Duration.ofSeconds(48), Duration.ofSeconds(72));

        scan(retry.minusSeconds(1));
        flows.evaluate(org, s.customer(), retry.minusSeconds(1));
        assertThat(calls(s.customer())).as("재시도 시각 전에는 보내지 않음").isEqualTo(1);
        scan(retry);
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("ACCEPTED");
        assertThat(calls(s.customer())).isEqualTo(2);
        assertThat(accepts(key)).isEqualTo(1);
    }

    @Test
    void retriesStopAfterThreeWithOneFiveFifteenMinuteJitteredDelays() {
        Scene s = treatment(LocalDate.of(2026, 3, 10));
        behave(s.customer(), "FAILED_RETRYABLE", null, null, null);
        Instant now = s.step1().plus(Duration.ofMinutes(10));
        flows.evaluate(org, s.customer(), now);
        long[][] bounds = {{48, 72}, {240, 360}, {720, 1080}};
        for (int retry = 1; retry <= 3; retry++) {
            Instant next = scheduled(s.customer());
            assertThat(Duration.between(now, next).toSeconds()).as("재시도 %d", retry).isBetween(bounds[retry - 1][0], bounds[retry - 1][1]);
            now = next;
            scan(now);
        }
        Map<String, Object> a = attempt(s.customer(), 1);
        assertThat(a.get("status")).isEqualTo("FAILED");
        assertThat(a.get("reason")).isEqualTo("RETRY_EXHAUSTED");
        assertThat(a.get("attempts")).isEqualTo(4);
        assertThat(calls(s.customer())).as("처음 1번 + 재시도 3번").isEqualTo(4);
        scan(now.plus(Duration.ofHours(1)));
        flows.evaluate(org, s.customer(), now.plus(Duration.ofHours(1)));
        assertThat(calls(s.customer())).as("끝난 실패는 다시 보내지 않음").isEqualTo(4);
    }

    @Test
    void a429FollowsALongerRetryAfterButNotAShorterOne() {
        Scene longer = treatment(LocalDate.of(2026, 3, 20));
        behave(longer.customer(), "RATE_LIMITED", 1, 600, null);
        Scene shorter = treatment(LocalDate.of(2026, 3, 20));
        behave(shorter.customer(), "RATE_LIMITED", 1, 10, null);
        Instant t0 = longer.step1().plus(Duration.ofHours(1));
        flows.evaluate(org, longer.customer(), t0);
        flows.evaluate(org, shorter.customer(), t0);
        assertThat(attempt(longer.customer(), 1).get("last_response")).isEqualTo("HTTP_429");
        assertThat(scheduled(longer.customer())).isEqualTo(t0.plusSeconds(600));
        assertThat(Duration.between(t0, scheduled(shorter.customer())).toSeconds()).isBetween(48L, 72L);
        scan(t0.plusSeconds(599));
        assertThat(calls(longer.customer())).isEqualTo(1);
        scan(t0.plusSeconds(600));
        assertThat(attempt(longer.customer(), 1).get("status")).isEqualTo("ACCEPTED");
    }

    @Test
    void aPurchaseOrRevokeBeforeTheRetryStopsItWithoutAnotherCall() {
        LocalDate base = LocalDate.of(2026, 4, 1);
        Scene purchase = treatment(base);
        Scene revoked = treatment(base);
        behave(purchase.customer(), "FAILED_RETRYABLE", null, null, null);
        behave(revoked.customer(), "FAILED_RETRYABLE", null, null, null);
        Instant t0 = purchase.step1().plus(Duration.ofHours(1));
        flows.evaluate(org, purchase.customer(), t0);
        flows.evaluate(org, revoked.customer(), t0);
        buy(purchase.customer(), t0.plusSeconds(20));
        revoke(revoked.customer(), t0.plusSeconds(20));
        scan(t0.plus(Duration.ofMinutes(2)));
        assertThat(attempt(purchase.customer(), 1).get("reason")).isEqualTo("ENROLLMENT_STOPPED_PURCHASE");
        assertThat(attempt(revoked.customer(), 1).get("reason")).isEqualTo("ENROLLMENT_STOPPED_CONSENT");
        assertThat(calls(purchase.customer())).isEqualTo(1);
        assertThat(calls(revoked.customer())).isEqualTo(1);
    }

    @Test
    void aRetryThatWouldLandAfterTheStepValidityExpiresWithoutACall() {
        Scene s = treatment(LocalDate.of(2026, 4, 10));
        behave(s.customer(), "FAILED_RETRYABLE", null, null, null);
        // 둘째 날 17:59:30 첫 시도 실패 → 1분 뒤는 발송 창 밖, 다음 창 시작(셋째 날 10:00)이 단계 유효 48시간의 끝
        Instant t0 = s.step1().plus(Duration.ofHours(31)).plus(Duration.ofMinutes(59)).plusSeconds(30);
        flows.evaluate(org, s.customer(), t0);
        Instant retry = scheduled(s.customer());
        scan(retry);
        Map<String, Object> a = attempt(s.customer(), 1);
        assertThat(a.get("status")).isEqualTo("EXPIRED");
        assertThat(a.get("reason")).isEqualTo("STEP_VALIDITY_PASSED");
        assertThat(calls(s.customer())).isEqualTo(1);
    }

    @Test
    void aLostResponseStaysUnknownUntilTheSameKeyLookupConfirmsIt() {
        LocalDate base = LocalDate.of(2026, 4, 20);
        Scene lost = treatment(base);
        behave(lost.customer(), "LOST_AFTER_ACCEPT", 1, null, null);
        Scene timeout = treatment(base);
        behave(timeout.customer(), "TIMEOUT", 1, null, null);
        Scene late = treatment(base);
        behave(late.customer(), "DELAYED", null, null, 300);
        Instant t0 = lost.step1().plus(Duration.ofHours(1));
        for (Scene s : List.of(lost, timeout, late)) flows.evaluate(org, s.customer(), t0);
        for (Scene s : List.of(lost, timeout, late)) {
            assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("UNKNOWN");
        }
        // 결과 미상은 다시 보내지 않는다
        for (Scene s : List.of(lost, timeout, late)) flows.evaluate(org, s.customer(), t0.plus(Duration.ofHours(1)));
        scan(t0.plus(Duration.ofHours(1)));
        assertThat(calls(lost.customer()) + calls(timeout.customer()) + calls(late.customer())).isEqualTo(3);

        assertThat(flows.reconcileUnknown(org, t0.plus(Duration.ofHours(1)), 100)).isGreaterThanOrEqualTo(3);
        assertThat(attempt(lost.customer(), 1).get("status")).as("접수 확인").isEqualTo("ACCEPTED");
        assertThat(attempt(lost.customer(), 1).get("last_response")).isEqualTo("RECONCILED_ACCEPTED");
        assertThat(attempt(late.customer(), 1).get("status")).as("늦은 접수 확인").isEqualTo("ACCEPTED");
        Map<String, Object> notAccepted = attempt(timeout.customer(), 1);
        assertThat(notAccepted.get("status")).as("미접수 확인 → 재시도 예약").isEqualTo("SCHEDULED");
        assertThat(notAccepted.get("last_response")).isEqualTo("RECONCILED_NOT_ACCEPTED");
        scan(scheduled(timeout.customer()));
        assertThat(attempt(timeout.customer(), 1).get("status")).isEqualTo("ACCEPTED");
        for (Scene s : List.of(lost, timeout, late)) assertThat(accepts(s.key1(enrollment(s.customer())))).isEqualTo(1);
        assertThat(calls(lost.customer())).isEqualTo(1);
        assertThat(calls(timeout.customer())).isEqualTo(2);
    }

    @Test
    void aClearRejectionFailsWithoutRetryAndASmallDelayIsAccepted() {
        LocalDate base = LocalDate.of(2026, 5, 1);
        Scene rejected = treatment(base);
        behave(rejected.customer(), "REJECTED", null, null, null);
        Scene delayed = treatment(base);
        behave(delayed.customer(), "DELAYED", null, null, 50);
        Instant t0 = rejected.step1().plus(Duration.ofHours(1));
        flows.evaluate(org, rejected.customer(), t0);
        flows.evaluate(org, delayed.customer(), t0);
        assertThat(attempt(rejected.customer(), 1).get("status")).isEqualTo("FAILED");
        assertThat(attempt(rejected.customer(), 1).get("reason")).isEqualTo("PROVIDER_REJECTED");
        assertThat(attempt(delayed.customer(), 1).get("status")).isEqualTo("ACCEPTED");
        scan(t0.plus(Duration.ofHours(2)));
        assertThat(calls(rejected.customer())).isEqualTo(1);
    }

    @Test
    void theCompanyMinuteLimitHoldsSendsUntilTheWindowMoves() {
        Scene s = treatment(LocalDate.of(2026, 5, 10));
        Instant t0 = s.step1().plus(Duration.ofHours(1));
        for (int i = 0; i < 50; i++) {
            db.update("""
                    INSERT INTO crm_fake_channel_requests(organization_id, idempotency_key, customer_id, call_no, called_at, response) VALUES (?, ?, ?, 1, ?, 'ACCEPTED')""",
                    org, "budget:" + i + ":" + System.nanoTime(), s.customer(), Timestamp.from(t0.minusSeconds(30)));
        }
        flows.evaluate(org, s.customer(), t0);
        assertThat(attempt(s.customer(), 1).get("status")).as("한도 안에서만 보냄").isEqualTo("SCHEDULED");
        assertThat(attempt(s.customer(), 1).get("attempts")).isEqualTo(0);
        scan(t0.plusSeconds(31));
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("ACCEPTED");
    }

    @Test
    void concurrentScansAndEvaluationsSendOnce() throws Exception {
        Scene s = treatment(LocalDate.of(2026, 5, 20));
        behave(s.customer(), "DELAYED", null, null, 100);
        flows.evaluate(org, s.customer(), s.step1().plus(Duration.ofHours(9)));
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("SCHEDULED");
        Instant due = scheduled(s.customer());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Object>> jobs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                jobs.add(() -> flows.dispatchDue(org, due, 100, 0, 1));
                jobs.add(() -> flows.evaluate(org, s.customer(), due));
            }
            for (Future<Object> f : pool.invokeAll(jobs)) f.get();
        } finally {
            pool.shutdownNow();
        }
        assertThat(attempt(s.customer(), 1).get("status")).isEqualTo("ACCEPTED");
        assertThat(calls(s.customer())).isEqualTo(1);
        assertThat(accepts(s.key1(enrollment(s.customer())))).isEqualTo(1);
    }

    @Test
    void everyCallIsAFakeChannelRecord() {
        // 시도 표의 호출 수 합 = FAKE 대행사 기록 수(대사로 확정한 미상 건은 호출을 더하지 않음). 다른 발송 길이 있으면 어긋난다.
        assertThat(db.queryForObject("SELECT COALESCE(sum(attempts), 0) FROM crm_message_attempts WHERE enrollment_id IS NOT NULL", Long.class))
                .isEqualTo(db.queryForObject("""
                        SELECT count(*) FROM crm_fake_channel_requests r WHERE r.idempotency_key LIKE 'flow:%'
                          AND r.response <> 'ACCEPTED_SAME_KEY'""", Long.class));
    }
}
