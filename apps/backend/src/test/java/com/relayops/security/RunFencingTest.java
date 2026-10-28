package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.jobs.DailyCustomerRuns;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실행권 경계(설계서 부록 B-9 "실행 식별·재개", 통합 완료 명령 S2). 대기열에서 실행권이 만료된 옛 실행자는 한 명도 평가하지 않고, 도중에 실행권을 잃으면
 * 다음 고객부터 쓰지 않으며, 새 실행자가 잡은 실행의 끝 정리를 건드리지 않는다. 자정을 넘겨 끊긴 어제 실행은 명시 재개로 어제 기준일 그대로 끝나고
 * 시작 요청은 늘 오늘 실행이다. 시드 직원 비밀번호는 데이터를 지우지 않고 바꾸며 그 계정의 옛 세션을 끊는다. 지난 판단 시각은 합성 회사만.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RunFencingTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired DailyCustomerRuns runs;
    @Autowired TransactionTemplate transaction;
    @Autowired PasswordEncoder passwords;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
    }

    /** 시험용 작업: 고객 1~3, 평가·끝 정리·기준일을 센다. hook은 평가 직후 불린다. */
    static final class Probe implements DailyCustomerRuns.Job {
        final AtomicInteger begins = new AtomicInteger();
        final AtomicInteger ends = new AtomicInteger();
        final List<Long> evaluated = new ArrayList<>();
        final List<LocalDate> bases = new ArrayList<>();
        java.util.function.LongConsumer hook = c -> { };

        @Override public String key() { return "test.fencing"; }
        @Override public List<Long> candidates(long org, LocalDate basis, long after, int limit) {
            return List.of(1L, 2L, 3L).stream().filter(c -> c > after).limit(limit).toList();
        }
        @Override public void evaluate(long org, long customer, long actor) { throw new UnsupportedOperationException(); }
        @Override public void begin(long org, long run, LocalDate basis) { begins.incrementAndGet(); }
        @Override public void evaluateInRun(long org, long customer, long actor, long run, LocalDate basis) {
            evaluated.add(customer);
            bases.add(basis);
            hook.accept(customer);
        }
        @Override public void end(long org, long run) { ends.incrementAndGet(); }
    }

    Map<String, Object> run(long id) {
        return db.queryForMap("SELECT status, lease_owner, processed_count FROM job_runs WHERE id = ?", id);
    }

    @Test
    void aQueuedAttemptWhoseLeaseExpiredAndWasTakenDoesNothing() {
        Probe probe = new Probe();
        List<Runnable> queued = new ArrayList<>();
        DailyCustomerRuns.Run old = runs.accept(probe, orgA, userId(db, ADMIN), queued::add);
        assertThat(old.status()).isEqualTo("RUNNING");
        // 대기열에 있는 동안 실행권 만료 → 새 실행자가 같은 실행을 잡아 끝냄
        db.update("UPDATE job_runs SET lease_until = now() - interval '1 second' WHERE id = ?", old.id());
        DailyCustomerRuns.Run fresh = runs.runToday(probe, orgA, userId(db, ADMIN));
        assertThat(fresh.id()).isEqualTo(old.id());
        assertThat(fresh.status()).isEqualTo("SUCCEEDED");
        assertThat(probe.evaluated).containsExactly(1L, 2L, 3L);
        int endsBefore = probe.ends.get();

        queued.get(0).run(); // 옛 실행자가 이제야 시작
        assertThat(probe.evaluated).as("옛 실행자는 한 명도 평가하지 않음").containsExactly(1L, 2L, 3L);
        assertThat(probe.begins.get()).isEqualTo(1);
        assertThat(probe.ends.get()).as("옛 실행자는 끝 정리를 하지 않음").isEqualTo(endsBefore);
        assertThat(run(old.id()).get("status")).isEqualTo("SUCCEEDED");
        assertThat(db.queryForList("SELECT result FROM job_attempts WHERE job_run_id = ? ORDER BY attempt_no", String.class, old.id()))
                .containsExactly("LEASE_LOST", "SUCCEEDED");
    }

    @Test
    void losingTheLeaseMidRunStopsBeforeTheNextCustomerAndLeavesTheNewOwnerAlone() {
        Probe probe = new Probe();
        probe.hook = customer -> {
            if (customer == 1L) db.update("UPDATE job_runs SET lease_owner = 'someone-else', lease_until = now() + interval '5 minutes' WHERE job_key = 'test.fencing'");
        };
        DailyCustomerRuns.Run lost = runs.runToday(probe, orgA, userId(db, ADMIN));
        assertThat(lost.errorCode()).isEqualTo("LEASE_LOST");
        assertThat(probe.evaluated).as("소유를 잃은 뒤 고객 2부터는 쓰지 않음").containsExactly(1L);
        assertThat(probe.ends.get()).as("새 실행자가 가진 실행의 끝 정리는 하지 않음").isZero();
        Map<String, Object> row = run(lost.id());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("lease_owner")).isEqualTo("someone-else");
    }

    @Test
    void anUnfinishedRunFromYesterdayResumesWithItsOwnBasisDateWhileStartIsAlwaysToday() {
        Probe probe = new Probe();
        LocalDate today = runs.today(orgA);
        long yesterday = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status, cursor, processed_count, lease_owner, lease_until)
                VALUES (?, 'test.fencing', ?, 'SCHEDULED', 0, ?, 'RUNNING', '{"lastCustomerId": 1}'::jsonb, 1, 'gone-server', now() - interval '1 minute') RETURNING id""",
                Long.class, orgA, Date.valueOf(today.minusDays(1)), java.sql.Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)));
        db.update("INSERT INTO job_attempts(organization_id, job_run_id, attempt_no) VALUES (?, ?, 1)", orgA, yesterday);
        assertThat(runs.unfinishedBefore("test.fencing", orgA, today)).containsExactly(yesterday);

        DailyCustomerRuns.Run todayRun = runs.runToday(probe, orgA, userId(db, ADMIN));
        assertThat(todayRun.id()).as("시작 요청은 오늘 실행").isNotEqualTo(yesterday);
        assertThat(todayRun.basisDate()).isEqualTo(today);
        probe.evaluated.clear();
        probe.bases.clear();

        DailyCustomerRuns.Run resumed = runs.resumeNow(probe, orgA, yesterday, DailyCustomerRuns.SYSTEM).orElseThrow();
        assertThat(resumed.status()).isEqualTo("SUCCEEDED");
        assertThat(probe.evaluated).as("저장된 커서 다음부터").containsExactly(2L, 3L);
        assertThat(probe.bases).as("어제 기준일 그대로").containsOnly(today.minusDays(1));
        assertThat(runs.unfinishedBefore("test.fencing", orgA, today)).isEmpty();
        assertThat(runs.resumeNow(probe, orgA, 999_999_999L, DailyCustomerRuns.SYSTEM)).isEmpty();
    }

    @Test
    void theResumeAddressContinuesYesterdaysStateRunForRolesThatCanStartIt() {
        LocalDate today = LocalDate.now(SEOUL);
        long yesterday = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status, lease_owner, lease_until)
                VALUES (?, 'crm.customer-state', ?, 'SCHEDULED', 0, ?, 'RUNNING', 'gone-server', now() - interval '1 minute') RETURNING id""",
                Long.class, orgA, Date.valueOf(today.minusDays(1)), java.sql.Timestamp.from(today.atStartOfDay(SEOUL).toInstant()));
        db.update("INSERT INTO job_attempts(organization_id, job_run_id, attempt_no) VALUES (?, ?, 1)", orgA, yesterday);
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, ADMIN);
        JsonNode list = http.get("/api/console/crm/job-runs").json().get("items");
        assertThat(list.findValuesAsText("runId")).contains(Long.toString(yesterday));
        HttpProbe.Reply resumed = http.post("/api/console/crm/job-runs/" + yesterday + "/resume", Map.of(), CSRF_HEADER, token);
        assertThat(resumed.status()).as(resumed.body()).isEqualTo(202);
        JsonNode done = http.settle(resumed).json();
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("basisDate").asText()).isEqualTo(today.minusDays(1).toString());
        assertThat(db.queryForObject("SELECT count(*) FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Integer.class, orgA,
                Date.valueOf(today.minusDays(1)))).as("어제 결과로 발행").isEqualTo(1);
        HttpProbe marketer = new HttpProbe(port);
        String marketerToken = signedIn(marketer, MARKETER);
        assertThat(marketer.post("/api/console/crm/job-runs/" + yesterday + "/resume", Map.of(), CSRF_HEADER, marketerToken).status())
                .as("상태 실행을 시작할 수 없는 역할").isEqualTo(404);
    }

    @Test
    void theSeedPasswordIsSyncedWithoutTouchingDataAndOldSessionsEnd() {
        HttpProbe before = new HttpProbe(port);
        signedIn(before, AGENT);
        assertThat(before.get("/api/console/me").status()).isEqualTo(200);
        int customers = db.queryForObject("SELECT count(*) FROM customers", Integer.class);
        new F0SyntheticSeed(db, transaction, passwords, "rotated-Passw0rd!-2026", true).run(null);
        assertThat(before.get("/api/console/me").status()).as("바꾸기 전 세션은 끊김").isEqualTo(401);
        assertThat(login(new HttpProbe(port), AGENT, PASSWORD).status()).isEqualTo(401);
        assertThat(login(new HttpProbe(port), AGENT, "rotated-Passw0rd!-2026").status()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM customers", Integer.class)).as("데이터 그대로").isEqualTo(customers);
        new F0SyntheticSeed(db, transaction, passwords, PASSWORD, true).run(null); // 다른 시험을 위해 되돌림
        db.update("DELETE FROM login_attempts");
    }

    @Test
    void pastDecisionTimesAreForSyntheticCompaniesOnly() {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, MANAGER);
        assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
        token = csrf(http);
        String past = Instant.now().minus(30, ChronoUnit.DAYS).toString();
        // 합성 표시(설정 행·시험 회사 이름)를 잠깐 걷어 실제 회사처럼 만든다
        db.update("UPDATE organization_settings SET synthetic_world = FALSE WHERE organization_id = ?", orgA);
        db.update("UPDATE organizations SET name = '시험용 실제 회사' WHERE id = ?", orgA);
        try {
            HttpProbe.Reply refused = http.post("/api/console/crm/issue-detections", Map.of("asOf", past, "preview", true), CSRF_HEADER, token);
            assertThat(refused.status()).isEqualTo(422);
            assertThat(refused.json().get("code").asText()).isEqualTo("PAST_AS_OF_SYNTHETIC_ONLY");
            assertThat(http.post("/api/console/crm/issue-detections", Map.of("asOf", Instant.now().toString(), "preview", true), CSRF_HEADER, token).status())
                    .as("지금 시각은 받음").isEqualTo(200);
        } finally {
            db.update("UPDATE organizations SET name = ? WHERE id = ?", F0SyntheticSeed.ORGANIZATION_A, orgA);
            db.update("UPDATE organization_settings SET synthetic_world = TRUE WHERE organization_id = ?", orgA);
        }
        assertThat(http.post("/api/console/crm/issue-detections", Map.of("asOf", past, "preview", true), CSRF_HEADER, token).status())
                .as("합성 회사는 지난 시각을 고를 수 있음").isEqualTo(200);
    }
}
