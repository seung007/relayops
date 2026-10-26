package com.relayops.security;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CustomerStateCorrections;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.crm.synthetic.CrmDailyScheduler;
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

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 회사 전체 상태 정기 발행(부록 B-8 "회사 전체 상태 정기 발행 첫 구현"), 합성 설정 예약 tick. 오늘 상태 실행이 성공하기 전에는 흐름 진입 실행이 생기지 않고,
 * 같은 날 두 번째 tick은 새 실행이 없으며, 실제 중간 실패 뒤 같은 run이 이어 가 결과를 발행하고, 정정(revision 1)과 정기(revision 0)의 활성 교체 규칙을 지킨다.
 */
@SpringBootTest(properties = {"relayops.crm.synthetic.acknowledged=true", "relayops.crm.synthetic.scheduler-enabled=true",
        "relayops.crm.synthetic.scheduler-cron=0 0 0 1 1 *"})
@ActiveProfiles({F0Profile.NAME, "crm", "crm-synthetic"})
@Testcontainers
class StateDailyRunSyntheticTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String FLOW = "crm.flow-evaluation.CONSUMABLE_REORDER_V1";

    @Autowired JdbcTemplate db;
    @Autowired CrmDailyScheduler scheduler;
    @Autowired DailyCustomerRuns runs;
    @Autowired CustomerStateDailyRun stateJob;
    @Autowired List<DailyCustomerRuns.Job> jobs;
    @Autowired CustomerStateCorrections corrections;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.execute("DROP TRIGGER IF EXISTS test_fail_scheduled_state ON customer_state_values");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = stateJob.today(orgA);
        for (int i = 0; i < 3; i++) {
            long c = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                    Long.class, orgA, "state-" + System.nanoTime());
            db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, now() - interval '20 days')",
                    orgA, c, "ST-" + System.nanoTime());
        }
    }

    DailyCustomerRuns.Job flowJob() {
        return jobs.stream().filter(job -> job.key().equals(FLOW)).findFirst().orElseThrow();
    }

    Integer runs(String key, String status) {
        return db.queryForObject("SELECT count(*) FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND status = ? AND purpose = 'SCHEDULED'", Integer.class,
                orgA, key, Date.valueOf(today), status);
    }

    Long activeRun(LocalDate day) {
        return db.queryForList("SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Long.class, orgA,
                Date.valueOf(day)).stream().findFirst().orElse(null);
    }

    int customers() {
        return db.queryForObject("SELECT count(*) FROM customers WHERE organization_id = ?", Integer.class, orgA);
    }

    @Test
    void flowEntryWaitsForTodaysStateRunAndASecondTickAddsNothing() {
        DailyCustomerRuns.Run blocked = runs.runToday(flowJob(), orgA, DailyCustomerRuns.SYSTEM);
        assertThat(blocked.status()).isEqualTo("BLOCKED");
        assertThat(blocked.errorCode()).isEqualTo("STATE_RUN_NOT_READY");
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs WHERE job_key = ?", Integer.class, FLOW)).as("흐름 실행 행 없음").isZero();

        scheduler.tick();
        assertThat(runs(CustomerStateDailyRun.KEY, "SUCCEEDED")).isEqualTo(1);
        assertThat(runs(FLOW, "SUCCEEDED")).as("상태 성공 뒤 같은 tick에서 흐름").isEqualTo(1);
        Long active = activeRun(today);
        assertThat(active).isNotNull();
        java.util.Map<String, Object> published = db.queryForMap("SELECT purpose, revision, row_count, result_hash, published_at FROM customer_state_runs WHERE id = ?", active);
        System.out.println("[STATE-RUN] " + published);
        assertThat(published.get("purpose")).isEqualTo("SCHEDULED");
        assertThat(published.get("row_count")).isEqualTo(customers());
        assertThat(published.get("published_at")).isNotNull();
        assertThat(db.queryForObject("SELECT count(*) FROM customer_stage_transitions WHERE state_run_id = ? AND previous_stage IS NULL", Integer.class, active))
                .as("전날 결과가 없으면 모두 첫 등록").isEqualTo(customers());

        int attempts = db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class);
        int values = db.queryForObject("SELECT count(*) FROM customer_state_values", Integer.class);
        scheduler.tick();
        assertThat(runs(CustomerStateDailyRun.KEY, "SUCCEEDED")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class)).as("같은 날 두 번째 tick은 시도 없음").isEqualTo(attempts);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_values", Integer.class)).isEqualTo(values);
        assertThat(activeRun(today)).isEqualTo(active);
    }

    @Test
    void aMidRunFailureBlocksFlowAndTheSameRunResumesAndPublishes() {
        long failing = db.queryForObject("SELECT max(id) FROM customers WHERE organization_id = ?", Long.class, orgA);
        // 시험에서만: 정기 실행이 이 고객의 상태 값을 쓰려 하면 실패
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_scheduled_state() RETURNS trigger AS $$
                BEGIN
                  IF NEW.customer_id = %d AND (SELECT purpose FROM customer_state_runs WHERE id = NEW.state_run_id) = 'SCHEDULED' THEN
                    RAISE EXCEPTION 'test failure';
                  END IF;
                  RETURN NEW;
                END; $$ LANGUAGE plpgsql""".formatted(failing));
        db.execute("CREATE TRIGGER test_fail_scheduled_state BEFORE INSERT ON customer_state_values FOR EACH ROW EXECUTE FUNCTION test_fail_scheduled_state()");
        DailyCustomerRuns.Run failed = runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM);
        db.execute("DROP TRIGGER test_fail_scheduled_state ON customer_state_values");
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.lastCustomerId()).as("커서는 마지막 성공 고객").isLessThan(failing);
        assertThat(activeRun(today)).as("실패한 실행은 발행하지 않음").isNull();
        assertThat(runs.runToday(flowJob(), orgA, DailyCustomerRuns.SYSTEM).status()).as("상태 실패 중에는 흐름 진입 없음").isEqualTo("BLOCKED");

        DailyCustomerRuns.Run resumed = runs.runToday(stateJob, orgA, DailyCustomerRuns.SYSTEM);
        assertThat(resumed.id()).as("같은 run").isEqualTo(failed.id());
        assertThat(resumed.attemptNo()).isEqualTo(2);
        assertThat(resumed.status()).isEqualTo("SUCCEEDED");
        Long active = activeRun(today);
        assertThat(db.queryForObject("SELECT row_count FROM customer_state_runs WHERE id = ?", Integer.class, active)).isEqualTo(customers());
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE organization_id = ? AND purpose = 'SCHEDULED'", Integer.class, orgA))
                .as("상태 결과 행도 하나").isEqualTo(1);
        assertThat(runs.runToday(flowJob(), orgA, DailyCustomerRuns.SYSTEM).status()).isEqualTo("SUCCEEDED");
    }

    @Test
    void aCorrectionReplacesTheScheduledResultAndTheScheduledRunNeverOverwritesACorrection() {
        scheduler.tick();
        Long scheduled = activeRun(today);
        long admin = userId(db, ADMIN);
        CustomerStateCorrections.Batch correction = corrections.start(orgA, today, "합성 정정", false, admin);
        assertThat(correction.status()).isEqualTo("SUCCEEDED");
        Long corrected = activeRun(today);
        assertThat(corrected).as("정정이 활성 결과를 바꿈").isNotEqualTo(scheduled);
        assertThat(db.queryForObject("SELECT revision FROM customer_state_runs WHERE id = ?", Integer.class, corrected)).isEqualTo(correction.revision());
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE id = ?", Integer.class, scheduled)).as("옛 정기 결과는 남음").isEqualTo(1);

        clearDailyRuns(db);
        CustomerStateCorrections.Batch first = corrections.start(orgA, today.minusDays(1), "정기 실행 전 정정", false, admin);
        assertThat(first.status()).isEqualTo("SUCCEEDED");
        Long correctedFirst = activeRun(today);
        scheduler.tick();
        assertThat(runs(CustomerStateDailyRun.KEY, "SUCCEEDED")).isEqualTo(1);
        assertThat(activeRun(today)).as("정기(revision 0)는 정정(revision 1)을 덮지 않음").isEqualTo(correctedFirst);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE organization_id = ? AND purpose = 'SCHEDULED' AND published_at IS NOT NULL",
                Integer.class, orgA))
                .as("정기 결과도 발행 기록은 남음").isEqualTo(1);
        Long yesterday = activeRun(today.minusDays(1));
        assertThat(db.queryForObject("""
                SELECT count(*) FROM customer_stage_transitions t JOIN customer_state_runs r ON r.id = t.state_run_id
                WHERE r.organization_id = ? AND r.purpose = 'SCHEDULED' AND t.previous_stage IS NOT NULL AND t.previous_run_id <> ?""", Integer.class, orgA, yesterday))
                .as("단계 이동의 이전 결과는 전날 활성 결과").isZero();
    }
}
