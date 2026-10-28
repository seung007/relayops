package com.relayops.security;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CustomerStateCorrections;
import com.relayops.runtime.RuntimeRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * API·작업자 역할 분리(설계서 6부 3장 "Kubernetes 확장"). API 역할은 긴 작업을 자기 프로세스에서 돌리지 않고 실행권을 "queued:"로 넘기며,
 * 작업자는 SKIP LOCKED로 하나만 잡는다. 실행권을 잃은 옛 작업자는 쓰지 않고, 만료된 넘김은 잡지 않는다. API 역할에는 예약·기동 보정·시드 빈이 없다.
 */
@SpringBootTest(properties = RuntimeRole.PROPERTY + "=api")
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RuntimeRoleHandoffTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired DailyCustomerRuns runs;
    @Autowired CustomerStateCorrections corrections;
    @Autowired TransactionTemplate transaction;
    @Autowired PasswordEncoder passwords;
    @Autowired ApplicationContext context;
    @Autowired DataSource dataSource;
    long orgA;
    long admin;

    @BeforeEach
    void setUp() {
        // API 역할에는 합성 시드 빈이 없으므로 시험이 직접 한 번 넣는다(실제 배치에서는 작업자가 넣음)
        new F0SyntheticSeed(db, transaction, passwords, PASSWORD, false).run(null);
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        admin = userId(db, ADMIN);
    }

    static final class Probe implements DailyCustomerRuns.Job {
        final List<Long> evaluated = Collections.synchronizedList(new ArrayList<>());

        @Override public String key() { return "test.handoff"; }
        @Override public List<Long> candidates(long org, LocalDate basis, long after, int limit) {
            return List.of(1L, 2L, 3L).stream().filter(c -> c > after).limit(limit).toList();
        }
        @Override public void evaluate(long org, long customer, long actor) { evaluated.add(customer); }
    }

    String leaseOwner(long runId) {
        return db.queryForObject("SELECT lease_owner FROM job_runs WHERE id = ?", String.class, runId);
    }

    @Test
    void apiRoleHasNoBackgroundBeans() {
        assertThat(context.getBean(RuntimeRole.class).role()).isEqualTo(RuntimeRole.Role.API);
        assertThat(context.getBeansOfType(F0SyntheticSeed.class)).as("시드는 작업자 한 곳에서만").isEmpty();
        assertThat(context.containsBean("vocAxesBackfill")).as("기동 보정도 작업자에서만").isFalse();
        assertThat(context.containsBean("queuedRunWorker")).as("API는 넘긴 작업을 잡지 않음").isFalse();
    }

    @Test
    void apiRoleHandsOffAndOnlyOneOfTwoWorkersTakesIt() throws Exception {
        Probe probe = new Probe();
        DailyCustomerRuns.Run accepted = runs.accept(probe, orgA, admin, task -> { throw new AssertionError("API 역할은 자기 실행기에 넘기지 않음"); });
        assertThat(accepted.status()).isEqualTo("RUNNING");
        assertThat(leaseOwner(accepted.id())).startsWith(DailyCustomerRuns.QUEUED);
        assertThat(probe.evaluated).isEmpty();
        // 같은 날 같은 작업을 다시 요청해도 새 실행을 만들지 않고 진행 중으로 답함(중복 방지)
        DailyCustomerRuns.Run again = runs.accept(probe, orgA, admin, task -> { throw new AssertionError(); });
        assertThat(again.id()).isEqualTo(accepted.id());
        assertThat(again.busy()).isTrue();

        ExecutorService two = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Optional<Runnable>>> taken = new ArrayList<>();
        for (int i = 0; i < 2; i++) taken.add(two.submit(() -> { go.await(); return runs.takeQueued(List.of(probe)); }));
        go.countDown();
        List<Runnable> won = new ArrayList<>();
        for (Future<Optional<Runnable>> f : taken) f.get().ifPresent(won::add);
        two.shutdown();
        assertThat(won).as("두 작업자 중 하나만 잡음").hasSize(1);
        assertThat(leaseOwner(accepted.id())).doesNotStartWith(DailyCustomerRuns.QUEUED);

        won.get(0).run();
        assertThat(probe.evaluated).containsExactly(1L, 2L, 3L);
        assertThat(db.queryForObject("SELECT status FROM job_runs WHERE id = ?", String.class, accepted.id())).isEqualTo("SUCCEEDED");
        assertThat(db.queryForList("SELECT result FROM job_attempts WHERE job_run_id = ? ORDER BY attempt_no", String.class, accepted.id()))
                .containsExactly("SUCCEEDED");
        assertThat(db.queryForObject("SELECT started_by FROM job_attempts WHERE job_run_id = ?", Long.class, accepted.id())).as("요청한 직원이 남음")
                .isEqualTo(admin);
        assertThat(runs.takeQueued(List.of(probe))).as("끝난 실행은 다시 잡지 않음").isEmpty();
    }

    @Test
    void aStaleWorkerWritesNothingAfterAnotherTookOver() {
        Probe probe = new Probe();
        DailyCustomerRuns.Run accepted = runs.accept(probe, orgA, admin, task -> { throw new AssertionError(); });
        Runnable stale = runs.takeQueued(List.of(probe)).orElseThrow(); // 작업자 A가 잡고 멈춤(예: 일시 정지·네트워크 끊김)
        db.update("UPDATE job_runs SET lease_until = now() - interval '1 second' WHERE id = ?", accepted.id());
        assertThat(runs.takeQueued(List.of(probe))).as("만료된 실행은 작업자가 스스로 가져가지 않음").isEmpty();

        // 직원이 같은 요청을 다시 보내면 새 시도로 다시 넘기고 작업자 B가 끝낸다
        DailyCustomerRuns.Run requeued = runs.accept(probe, orgA, admin, task -> { throw new AssertionError(); });
        assertThat(requeued.id()).isEqualTo(accepted.id());
        assertThat(requeued.attemptNo()).isEqualTo(2);
        runs.takeQueued(List.of(probe)).orElseThrow().run();
        assertThat(probe.evaluated).containsExactly(1L, 2L, 3L);

        stale.run(); // 작업자 A가 깨어남
        assertThat(probe.evaluated).as("옛 작업자는 한 명도 쓰지 않음").containsExactly(1L, 2L, 3L);
        assertThat(db.queryForList("SELECT result FROM job_attempts WHERE job_run_id = ? ORDER BY attempt_no", String.class, accepted.id()))
                .containsExactly("LEASE_LOST", "SUCCEEDED");
        assertThat(db.queryForObject("SELECT processed_count FROM job_runs WHERE id = ?", Integer.class, accepted.id())).isEqualTo(3);
    }

    @Test
    void stateCorrectionIsHandedOffAndTakenOnce() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        CustomerStateCorrections.Batch batch = corrections.accept(orgA, today, "역할 분리 시험", false, admin,
                task -> { throw new AssertionError("API 역할은 자기 실행기에 넘기지 않음"); });
        assertThat(batch.status()).isEqualTo("RUNNING");
        assertThat(db.queryForObject("SELECT lease_owner FROM crm_state_corrections WHERE id = ?", String.class, batch.id())).startsWith(DailyCustomerRuns.QUEUED);
        Runnable work = corrections.takeQueued().orElseThrow();
        assertThat(corrections.takeQueued()).isEmpty();
        work.run();
        assertThat(corrections.load(orgA, batch.id()).orElseThrow().status()).isEqualTo("SUCCEEDED");
    }

    /**
     * 날짜·고객 처리 중인 작업자는 자기 트랜잭션에서 실행 행을 외래 키로 참조하는 행(customer_state_runs·job_attempts)을 넣어 그 행에 KEY SHARE 잠금을 쥔다.
     * 그 작업자가 멈춘 채(일시 정지·네트워크 끊김) 실행권이 만료되고 직원이 이어 가기로 다시 넘기면, 다른 작업자는 그 잠금과 상관없이 잡아야 한다.
     * FOR UPDATE SKIP LOCKED는 KEY SHARE와 충돌해 넘긴 작업을 실행권이 끝날 때까지 건너뛰었다(Kubernetes K03 얼림 시험에서 발견).
     */
    @Test
    void aFrozenWorkersOpenTransactionDoesNotHideTheHandedOffRun() throws Exception {
        Probe probe = new Probe();
        DailyCustomerRuns.Run run = runs.accept(probe, orgA, admin, task -> { throw new AssertionError(); });
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        CustomerStateCorrections.Batch batch = corrections.accept(orgA, today, "얼린 작업자 잠금 시험", false, admin, task -> { throw new AssertionError(); });
        try (Connection frozen = dataSource.getConnection(); Statement st = frozen.createStatement()) {
            frozen.setAutoCommit(false);
            st.execute("SELECT id FROM job_runs WHERE id = " + run.id() + " FOR KEY SHARE");
            st.execute("SELECT id FROM crm_state_corrections WHERE id = " + batch.id() + " FOR KEY SHARE");
            assertThat(runs.takeQueued(List.of(probe))).as("하루 실행: 멈춘 작업자의 외래 키 잠금이 있어도 잡음").isPresent();
            assertThat(corrections.takeQueued()).as("정정: 멈춘 작업자의 외래 키 잠금이 있어도 잡음").isPresent();
            frozen.rollback();
        }
    }
}
