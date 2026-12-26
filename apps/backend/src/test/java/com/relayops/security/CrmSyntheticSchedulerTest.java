package com.relayops.security;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.synthetic.CrmDailyScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CRM 합성 통합 검증 설정(부록 B-8 "CRM 합성 통합 검증 설정"). 예약 호출이 손 호출과 같은 job_run을 쓰는지, 같은 날 두 번째는 건너뛰는지,
 * 실제 중간 실패 뒤 같은 run이 커서 다음부터 이어 가 평가가 중복되지 않는지, 두 실행자 경합에서 한쪽만 도는지, 예약 행위자가 SYSTEM인지.
 * 예약 시각은 시험 중 오지 않는 값으로 두고 tick()을 직접 부른다.
 */
@SpringBootTest(properties = {"relayops.crm.synthetic.acknowledged=true", "relayops.crm.synthetic.scheduler-enabled=true",
        "relayops.crm.synthetic.scheduler-cron=0 0 0 1 1 *"})
@ActiveProfiles({F0Profile.NAME, "crm", "crm-synthetic"})
@Testcontainers
class CrmSyntheticSchedulerTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired CrmDailyScheduler scheduler;
    @Autowired DailyCustomerRuns runs;
    @Autowired List<ScheduledTaskHolder> holders;
    long orgA;

    @BeforeEach
    void setUp() {
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
    }

    long customerWithConversation() {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "syn-" + System.nanoTime());
        db.update("INSERT INTO conversations(organization_id, customer_id, subject) VALUES (?, ?, '합성')", orgA, customer);
        return customer;
    }

    @Test
    void theScheduleIsRegisteredAndATickUsesTheSameDailyRunAsManualCalls() {
        assertThat(holders.stream().mapToInt(h -> h.getScheduledTasks().size()).sum()).as("합성 설정에서만 예약 3개(하루 실행·정책 색인 발행·제안 범위 분류)").isEqualTo(3);
        customerWithConversation();
        scheduler.tick();
        // 사람 전용 고객사(설계서 2부 10장)는 상태·흐름·발송 하루 실행에서 빠진다
        int organizations = db.queryForObject("""
                SELECT count(*) FROM organizations o WHERE NOT EXISTS (SELECT 1 FROM human_only_tenants h WHERE h.organization_id = o.id)""", Integer.class);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs WHERE status = 'SUCCEEDED'", Integer.class)).isEqualTo(organizations * 3);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs r JOIN human_only_tenants h ON h.organization_id = r.organization_id", Integer.class)).isZero();
        scheduler.tick();
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).as("같은 날 두 번째 예약은 새 실행 없음").isEqualTo(organizations * 3);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class)).isEqualTo(organizations * 3);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts WHERE started_by IS NOT NULL", Integer.class)).as("예약 행위자는 SYSTEM").isZero();
    }

    /** 고객 번호 순으로 평가하며, 지정한 고객에서 한 번 실패하는 시험용 작업. 평가된 고객을 기록한다. */
    static final class FlakyJob implements DailyCustomerRuns.Job {
        final List<Long> customers;
        final long failOnce;
        boolean failed;
        final List<Long> evaluated = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release;

        FlakyJob(List<Long> customers, long failOnce, CountDownLatch release) {
            this.customers = customers;
            this.failOnce = failOnce;
            this.release = release;
        }

        public String key() {
            return "test.flaky";
        }

        public List<Long> candidates(long organizationId, LocalDate basis, long after, int limit) {
            return customers.stream().filter(c -> c > after).limit(limit).toList();
        }

        public void evaluate(long organizationId, long customerId, long actorUserId) {
            entered.countDown();
            try {
                if (release != null && !release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            if (customerId == failOnce && !failed) {
                failed = true;
                throw new IllegalStateException("합성 실패");
            }
            evaluated.add(customerId);
        }
    }

    @Test
    void aRealMidRunFailureResumesTheSameRunAfterTheLastSuccess() {
        FlakyJob job = new FlakyJob(List.of(11L, 12L, 13L), 12L, null);
        DailyCustomerRuns.Run failed = runs.runToday(job, orgA, DailyCustomerRuns.SYSTEM);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.lastCustomerId()).isEqualTo(11L);
        DailyCustomerRuns.Run resumed = runs.runToday(job, orgA, DailyCustomerRuns.SYSTEM);
        assertThat(resumed.id()).isEqualTo(failed.id());
        assertThat(resumed.attemptNo()).isEqualTo(2);
        assertThat(resumed.status()).isEqualTo("SUCCEEDED");
        assertThat(job.evaluated).as("성공한 고객은 다시 평가하지 않음").containsExactly(11L, 12L, 13L);
        assertThat(runs.runToday(job, orgA, DailyCustomerRuns.SYSTEM).skipped()).isTrue();
        assertThat(job.evaluated).hasSize(3);
    }

    @Test
    void twoRunnersRacingForTheSameDayRunOnlyOnce() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        FlakyJob job = new FlakyJob(List.of(21L, 22L), -1, release);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DailyCustomerRuns.Run> first = pool.submit(() -> runs.runToday(job, orgA, DailyCustomerRuns.SYSTEM));
            assertThat(job.entered.await(10, TimeUnit.SECONDS)).isTrue();
            DailyCustomerRuns.Run second = pool.submit(() -> runs.runToday(job, orgA, DailyCustomerRuns.SYSTEM)).get(10, TimeUnit.SECONDS);
            assertThat(second.busy()).as("살아 있는 실행권").isTrue();
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).status()).isEqualTo("SUCCEEDED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(job.evaluated).containsExactly(21L, 22L);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts a JOIN job_runs r ON r.id = a.job_run_id WHERE r.job_key = 'test.flaky'",
                Integer.class)).isEqualTo(1);
    }
}
