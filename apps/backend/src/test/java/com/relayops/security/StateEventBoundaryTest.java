package com.relayops.security;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CustomerStateCorrections;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.crm.state.CustomerStateService;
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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.clearDailyRuns;
import static com.relayops.security.F0Flows.organizationId;
import static com.relayops.security.F0Flows.userId;
import static com.relayops.security.F0Flows.ADMIN;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 상태 계산·상점 주기·복귀·정정의 사건 경계(부록 B-8 "상태 계산·상점 주기·복귀·정정의 사건 경계"): 같은 경계의 재계산 일치, 작은 주문 ID의 늦은 커밋,
 * 경계 뒤 취소·결제 환불·반품 환불과 정정, 상품 미연결·여러 품목·같은 날 여러 주문, 실행 중 설정 변경·새 고객, 회사 격리.
 */
@SpringBootTest
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class StateEventBoundaryTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @Autowired DailyCustomerRuns runs;
    @Autowired CustomerStateDailyRun stateJob;
    @Autowired CustomerStateService states;
    @Autowired CustomerStateCorrections corrections;
    long orgA;
    long orgB;
    long admin;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.execute("DROP TRIGGER IF EXISTS test_fail_state_boundary ON customer_state_values");
        db.update("UPDATE crm_state_corrections SET status = 'SUCCEEDED' WHERE status <> 'SUCCEEDED'");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        admin = userId(db, ADMIN);
        today = stateJob.today(orgA);
    }

    long customer(long org) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "seb-" + System.nanoTime());
    }

    long order(long org, long customer, Instant at) {
        return db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, ?) RETURNING id""",
                Long.class, org, customer, "SEB-" + System.nanoTime(), Timestamp.from(at));
    }

    Instant daysAgo(long days) {
        return today.minusDays(days).atTime(12, 0).atZone(SEOUL).toInstant();
    }

    void failOn(long customer) {
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_state_boundary() RETURNS trigger AS $$
                BEGIN
                  IF NEW.customer_id = %d AND (SELECT purpose FROM customer_state_runs WHERE id = NEW.state_run_id) = 'SCHEDULED' THEN
                    RAISE EXCEPTION 'test failure';
                  END IF;
                  RETURN NEW;
                END; $$ LANGUAGE plpgsql""".formatted(customer));
        db.execute("CREATE TRIGGER test_fail_state_boundary BEFORE INSERT ON customer_state_values FOR EACH ROW EXECUTE FUNCTION test_fail_state_boundary()");
    }

    void stopFailing() {
        db.execute("DROP TRIGGER IF EXISTS test_fail_state_boundary ON customer_state_values");
    }

    long scheduledStateRun() {
        return db.queryForObject("""
                SELECT r.id FROM customer_state_runs r JOIN job_runs j ON j.id = r.job_run_id
                WHERE r.organization_id = ? AND j.basis_date = ? AND j.purpose = 'SCHEDULED'""", Long.class, orgA, Date.valueOf(today));
    }

    Map<String, Object> stored(long stateRun, long customer) {
        return db.queryForMap("SELECT stage, reason_code, order_count FROM customer_state_values WHERE state_run_id = ? AND customer_id = ?", stateRun, customer);
    }

    /** 실행 행의 고정 입력으로 다시 계산한 값. */
    Map<String, Object> replay(long stateRun, long customer) {
        CustomerStateService.State state = states.state(orgA, customer, today, states.runInput(orgA, stateRun));
        return Map.of("stage", state.result().stage().name(), "reason_code", state.result().reasonCode(), "order_count", state.result().facts().orderCount());
    }

    /**
     * 같은 사건 경계에서는 회사 전체 구매일을 고객마다 다시 읽지 않고 한 벌을 나눠 쓴다(S6 D1). 경계가 바뀌면 새로 읽어야 한다:
     * 옛 구매일을 계속 쓰면 경계 뒤에 들어온 주문 간격이 빠져 아직 저장 안 된 날짜의 상점 주기가 기본값으로 남는다.
     */
    @Test
    void aNewEventBoundaryRereadsTheSharedCompanyPurchaseDates() {
        LocalDate first = today.minusDays(3000);
        LocalDate second = today.minusDays(2999);
        long early = customer(orgB);
        order(orgB, early, first.minusDays(5).atTime(12, 0).atZone(SEOUL).toInstant());
        CustomerStateService.StateInput before = new CustomerStateService.StateInput(Instant.now(), states.committedInputSeq(orgB), 0, states.settings(orgB));
        assertThat(states.state(orgB, early, first, before).result().storeCycle().source().name()).isEqualTo("DEFAULT");

        for (int i = 0; i < 40; i++) {
            long c = customer(orgB);
            order(orgB, c, second.minusDays(100).atTime(12, 0).atZone(SEOUL).toInstant());
            order(orgB, c, second.minusDays(90).atTime(12, 0).atZone(SEOUL).toInstant());
        }
        long late = customer(orgB);
        order(orgB, late, second.minusDays(5).atTime(12, 0).atZone(SEOUL).toInstant());
        CustomerStateService.StateInput after = new CustomerStateService.StateInput(Instant.now(), states.committedInputSeq(orgB), 0, states.settings(orgB));
        var cycle = states.state(orgB, late, second, after).result().storeCycle();
        assertThat(cycle.source().name()).isEqualTo("STORE");
        assertThat(cycle.cycleDays()).isEqualTo(10);

        // 같은 경계라도 기준 시각이 다르면 따로 읽는다: 두 번째 주문들보다 앞선 기준 시각이면 간격이 없다.
        LocalDate third = today.minusDays(2998);
        long early2 = customer(orgB);
        order(orgB, early2, third.minusDays(3).atTime(12, 0).atZone(SEOUL).toInstant());
        CustomerStateService.StateInput sameSeq = new CustomerStateService.StateInput(second.minusDays(95).atStartOfDay(SEOUL).toInstant(),
                states.committedInputSeq(orgB), 0, states.settings(orgB));
        assertThat(states.state(orgB, early2, third, sameSeq).result().storeCycle().source().name()).isEqualTo("DEFAULT");
        // 다른 회사는 다른 몫: 회사 A의 같은 날짜에는 회사 B의 간격이 들어가지 않는다.
        LocalDate fourth = today.minusDays(2997);
        long otherCompany = customer(orgA);
        order(orgA, otherCompany, fourth.minusDays(2).atTime(12, 0).atZone(SEOUL).toInstant());
        CustomerStateService.StateInput companyA = new CustomerStateService.StateInput(Instant.now(), states.committedInputSeq(orgA), 0, states.settings(orgA));
        assertThat(states.state(orgA, otherCompany, fourth, companyA).result().storeCycle().source().name()).isEqualTo("DEFAULT");
        assertThat(states.sharedPurchaseDateCompanies()).isEqualTo(2);
        states.releaseSharedPurchaseDates(orgA);
        states.releaseSharedPurchaseDates(orgB);
        assertThat(states.sharedPurchaseDateCompanies()).isZero();
    }

    @Test
    void theEventProjectionCountsOrdersLikeTheLedgerForProductlessMultiLineAndSameDayOrders() {
        long c = customer(orgA);
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "SEB-" + System.nanoTime());
        long noProduct = order(orgA, c, daysAgo(70));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price) VALUES (?, ?, '상품 연결 없음', 1, 1000)", orgA, noProduct);
        long multi = order(orgA, c, daysAgo(40));
        for (int i = 0; i < 3; i++) {
            db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성', 1, 1000, ?)",
                    orgA, multi, product);
        }
        order(orgA, c, daysAgo(10));
        order(orgA, c, daysAgo(10).plusSeconds(3600));
        long canceled = order(orgA, c, daysAgo(9));
        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE id = ?", canceled);
        long refunded = order(orgA, c, daysAgo(8));
        db.update("INSERT INTO payments(order_id, organization_id, status, amount) VALUES (?, ?, 'REFUNDED', 1000)", refunded, orgA);
        long returned = order(orgA, c, daysAgo(7));
        db.update("INSERT INTO order_returns(order_id, organization_id, received_at, refunded_at) VALUES (?, ?, now(), now())", returned, orgA);
        long estimated = order(orgA, c, daysAgo(5));
        db.update("UPDATE orders SET ordered_at_estimated = TRUE WHERE id = ?", estimated);
        order(orgA, c, Instant.now().plusSeconds(86_400));

        CustomerStateService.StateInput live = states.liveInput(orgA);
        CustomerStateService.StateInput events = new CustomerStateService.StateInput(live.asOf(), states.committedInputSeq(orgA), live.orderIdWatermark(),
                live.company());
        CustomerStateService.State fromLedger = states.state(orgA, c, today, live);
        CustomerStateService.State fromEvents = states.state(orgA, c, today, events);
        assertThat(fromEvents.result().facts().orderCount()).as("상품 미연결 1 + 여러 품목 1 + 같은 날 2 + 추정 1, 취소·결제 환불·반품 환불 제외").isEqualTo(5);
        assertThat(fromEvents.result()).isEqualTo(fromLedger.result());
        assertThat(fromEvents.sourceOrders()).isEqualTo(fromLedger.sourceOrders());
        assertThat(fromEvents.sourceOrders()).anyMatch(o -> o.orderId() == estimated && o.estimated());
        assertThat(fromEvents.quarantinedFutureOrders()).isEqualTo(1).isEqualTo(fromLedger.quarantinedFutureOrders());
    }

    @Test
    void aResumedRunKeepsItsBoundaryAgainstALateSmallIdCommitAndACorrectionAddsIt() throws Exception {
        long canary = customer(orgA);
        long c = customer(orgA);
        order(orgA, c, daysAgo(60));
        try (Connection t1 = dataSource.getConnection()) {
            t1.setAutoCommit(false);
            long smallId;
            try (ResultSet rs = t1.createStatement().executeQuery("SELECT nextval(pg_get_serial_sequence('orders', 'id'))")) {
                rs.next();
                smallId = rs.getLong(1);
            }
            order(orgA, c, daysAgo(30));
            failOn(canary);
            DailyCustomerRuns.Run failed;
            try {
                failed = runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM);
            } finally {
                stopFailing();
            }
            assertThat(failed.status()).isEqualTo("FAILED");
            assertThat(states.sharedPurchaseDateCompanies()).as("실패한 시도도 끝나면 공유 구매일을 놓음").isZero();
            long stateRun = scheduledStateRun();
            long boundary = states.runInput(orgA, stateRun).inputEventSeq();
            try (PreparedStatement insert = t1.prepareStatement("""
                    INSERT INTO orders(id, organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, ?, 'PAID', 1000, ?)""")) {
                insert.setLong(1, smallId);
                insert.setLong(2, orgA);
                insert.setLong(3, c);
                insert.setString(4, "SEB-LATE-" + System.nanoTime());
                insert.setTimestamp(5, Timestamp.from(daysAgo(20)));
                insert.executeUpdate();
            }
            t1.commit();
            assertThat(db.queryForObject("SELECT input_seq FROM crm_source_events WHERE source_type = 'ORDER' AND order_id = ?", Long.class, smallId))
                    .isGreaterThan(boundary);

            DailyCustomerRuns.Run resumed = runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM);
            assertThat(resumed.status()).isEqualTo("SUCCEEDED");
            assertThat(resumed.id()).isEqualTo(failed.id());
            assertThat(states.runInput(orgA, stateRun).inputEventSeq()).as("재개해도 처음 경계").isEqualTo(boundary);
            assertThat(stored(stateRun, c).get("order_count")).as("늦게 커밋된 작은 주문 ID는 이 실행에 없음").isEqualTo(2);
            assertThat(replay(stateRun, c)).as("같은 경계로 다시 계산하면 저장된 결과와 같음").isEqualTo(stored(stateRun, c));
            assertThat(states.state(orgA, c, today).result().facts().orderCount()).as("지금 원장에는 있음").isEqualTo(3);

            assertThat(states.sharedPurchaseDateCompanies()).as("성공한 시도도 끝나면 놓음").isZero();
            CustomerStateCorrections.Batch batch = corrections.start(orgA, today, "늦게 커밋된 주문 반영", false, admin);
            assertThat(batch.status()).isEqualTo("SUCCEEDED");
            assertThat(states.sharedPurchaseDateCompanies()).as("정정 날짜가 끝나면 놓음").isZero();
            long correctionRun = db.queryForObject("SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Long.class,
                    orgA, Date.valueOf(today));
            assertThat(correctionRun).isNotEqualTo(stateRun);
            assertThat(stored(correctionRun, c).get("order_count")).as("정정은 새 경계로 반영").isEqualTo(3);
            Map<String, Object> correctionInput = db.queryForMap("""
                    SELECT as_of_at, input_event_seq, settings_snapshot->>'asOfFrom' AS as_of_from, settings_snapshot->>'settingsFrom' AS settings_from
                    FROM customer_state_runs WHERE id = ?""", correctionRun);
            assertThat(correctionInput.get("as_of_at")).as("그날 원래 실행의 기준 시각 재사용")
                    .isEqualTo(db.queryForObject("SELECT as_of_at FROM customer_state_runs WHERE id = ?", Timestamp.class, stateRun));
            assertThat((Long) correctionInput.get("input_event_seq")).isGreaterThan(boundary);
            assertThat(correctionInput.get("as_of_from")).isEqualTo("ORIGINAL_RUN");
            assertThat(correctionInput.get("settings_from")).isEqualTo("ORIGINAL_SNAPSHOT");
            assertThat(stored(stateRun, c).get("order_count")).as("원래 결과 행은 그대로").isEqualTo(2);
        }
    }

    @Test
    void cancellationsAndRefundsAfterTheBoundaryLeaveTheRunAloneAndACorrectionTakesThem() {
        long a = customer(orgA);
        long b = customer(orgA);
        long r = customer(orgA);
        order(orgA, a, daysAgo(50));
        long aLast = order(orgA, a, daysAgo(20));
        order(orgA, b, daysAgo(50));
        long bLast = order(orgA, b, daysAgo(20));
        db.update("INSERT INTO payments(order_id, organization_id, status, amount) VALUES (?, ?, 'PAID', 1000)", bLast, orgA);
        order(orgA, r, daysAgo(50));
        long rLast = order(orgA, r, daysAgo(20));
        assertThat(runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM).status()).isEqualTo("SUCCEEDED");
        long stateRun = scheduledStateRun();

        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE id = ?", aLast);
        db.update("UPDATE payments SET status = 'REFUNDED' WHERE order_id = ?", bLast);
        db.update("INSERT INTO order_returns(order_id, organization_id, received_at, refunded_at) VALUES (?, ?, now(), now())", rLast, orgA);

        for (long c : new long[]{a, b, r}) {
            assertThat(stored(stateRun, c).get("order_count")).isEqualTo(2);
            assertThat(replay(stateRun, c)).as("경계 뒤 변경은 원래 실행의 재계산을 바꾸지 않음").isEqualTo(stored(stateRun, c));
        }
        assertThat(corrections.start(orgA, today, "취소·환불 반영", false, admin).status()).isEqualTo("SUCCEEDED");
        long correctionRun = db.queryForObject("SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Long.class,
                orgA, Date.valueOf(today));
        for (long c : new long[]{a, b, r}) {
            assertThat(stored(correctionRun, c).get("order_count")).as("정정은 취소·결제 환불·반품 환불을 반영").isEqualTo(1);
        }
    }

    @Test
    void settingsChangesAndNewCustomersDuringARunDoNotChangeItsInput() {
        long canary = customer(orgA);
        long c = customer(orgA);
        order(orgA, c, daysAgo(80));
        db.update("INSERT INTO organization_settings(organization_id) VALUES (?) ON CONFLICT (organization_id) DO NOTHING", orgA);
        Map<String, Object> before = db.queryForMap("SELECT lifecycle_new_days FROM organization_settings WHERE organization_id = ?", orgA);
        failOn(canary);
        try {
            assertThat(runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM).status()).isEqualTo("FAILED");
        } finally {
            stopFailing();
        }
        long stateRun = scheduledStateRun();
        try {
            // 실행 중: 신규 일수를 줄이고(1회 고객 80일 → 주기 초과가 될 값) 새 고객을 추가
            db.update("UPDATE organization_settings SET lifecycle_new_days = 30, version = version + 1 WHERE organization_id = ?", orgA);
            long late = customer(orgA);
            assertThat(runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM).status()).isEqualTo("SUCCEEDED");
            assertThat(stored(stateRun, c).get("stage")).as("실행에 고정한 설정(신규 90일)으로 계산").isEqualTo("NEW");
            assertThat(db.queryForObject("SELECT settings_snapshot->>'newDays' FROM customer_state_runs WHERE id = ?", String.class, stateRun)).isEqualTo("90");
            assertThat(db.queryForObject("SELECT count(*) FROM customer_state_values WHERE state_run_id = ? AND customer_id = ?", Integer.class, stateRun, late))
                    .as("실행 중 생긴 고객은 이 결과에 없음").isZero();
            assertThat(states.state(orgA, c, today).result().stage().name()).as("지금 설정으로는 다름").isEqualTo("OVERDUE_FIRST");
        } finally {
            db.update("UPDATE organization_settings SET lifecycle_new_days = ? WHERE organization_id = ?", before.get("lifecycle_new_days"), orgA);
        }
    }

    @Test
    void anotherCompanysChangesDoNotEnterTheBoundaryAndOldRunsStayOnTheOrderIdPath() {
        long c = customer(orgA);
        order(orgA, c, daysAgo(30));
        assertThat(runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM).status()).isEqualTo("SUCCEEDED");
        long stateRun = scheduledStateRun();
        Map<String, Object> storedBefore = stored(stateRun, c);
        long other = customer(orgB);
        order(orgB, other, daysAgo(3));
        db.update("UPDATE organization_settings SET lifecycle_new_days = lifecycle_new_days WHERE organization_id = ?", orgB);
        assertThat(replay(stateRun, c)).isEqualTo(storedBefore);
        assertThat(states.runInput(orgA, stateRun).inputEventSeq())
                .isEqualTo(db.queryForObject("SELECT j.input_event_seq FROM job_runs j JOIN customer_state_runs r ON r.job_run_id = j.id WHERE r.id = ?", Long.class, stateRun));

        // 시험 준비: V45 이전 실행 행처럼 사건 경계·설정 복사본을 비운다 → 지금 원장·지금 설정으로 이어 감(숫자 재해석 없음)
        db.update("UPDATE customer_state_runs SET input_event_seq = NULL, settings_snapshot = NULL WHERE id = ?", stateRun);
        CustomerStateService.StateInput legacy = states.runInput(orgA, stateRun);
        assertThat(legacy.kind()).isEqualTo("ORDER_ID");
        assertThat(legacy.inputEventSeq()).isNull();
        List<CustomerStateService.SourceOrder> sources = states.state(orgA, c, today, legacy).sourceOrders();
        assertThat(sources).hasSize(1);
    }
}
