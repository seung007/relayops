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
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 긴 작업의 접수·상태 조회·재개(설계서 4부 "긴 작업은 202+runId"). 요청은 실행 행·시도·실행권을 커밋하고 202와 상태 주소를 돌려주며,
 * 실행은 정해진 크기의 실행기에서 돈다. 실행자가 사라지거나(실행권 만료) 실행기가 가득 차면 같은 요청이 같은 run의 새 시도로 이어 간다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class AsyncRunApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String RECOVERY = "/api/console/crm/recovery-evaluation-runs";
    static final String STATE = "/api/console/crm/state-runs";
    static final String CORRECTIONS = "/api/console/crm/state-corrections";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired DailyCustomerRuns runs;
    @Autowired java.util.List<DailyCustomerRuns.Job> jobs;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = LocalDate.now(SEOUL);
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    @Test
    void acceptsWith202AndStatusUrlThenSkipsTheSameDay() {
        Session admin = as(ADMIN);
        HttpProbe.Reply accepted = admin.post(STATE, Map.of());
        assertThat(accepted.status()).as(accepted.body()).isEqualTo(202);
        String runId = accepted.json().get("runId").asText();
        assertThat(accepted.header("Location")).isEqualTo("/api/console/crm/job-runs/" + runId);
        assertThat(accepted.json().get("statusUrl").asText()).isEqualTo("/api/console/crm/job-runs/" + runId);
        assertThat(accepted.json().get("status").asText()).isEqualTo("RUNNING");

        JsonNode done = admin.http().settle(accepted).json();
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("attemptNo").asInt()).isEqualTo(1);
        assertThat(done.get("resumable").asBoolean()).isFalse();
        assertThat(done.get("attempts").get(0).get("result").asText()).isEqualTo("SUCCEEDED");

        HttpProbe.Reply again = admin.post(STATE, Map.of());
        assertThat(again.status()).as("같은 날 끝난 실행은 다시 돌지 않음").isEqualTo(200);
        assertThat(again.json().get("skipped").asBoolean()).isTrue();
        assertThat(again.json().get("runId").asText()).isEqualTo(runId);
    }

    @Test
    void statusIsReadOnlyByRolesThatCanStartThatJob() {
        Session admin = as(ADMIN);
        String runId = admin.http().settle(admin.post(STATE, Map.of())).json().get("runId").asText();
        String url = "/api/console/crm/job-runs/" + runId;
        assertThat(as(MARKETER).http().get(url).status()).as("흐름 실행은 읽어도 상태 계산 실행은 못 읽음").isEqualTo(404);
        assertThat(as(AGENT).http().get(url).status()).isEqualTo(403);
        assertThat(as(OWNER).http().get(url).status()).as("정정 실행만 읽는 역할").isEqualTo(404);
        assertThat(admin.http().get("/api/console/crm/job-runs/999999999").status()).isEqualTo(404);
        long otherCompany = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        long foreign = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status)
                VALUES (?, 'crm.customer-state', ?, 'SCHEDULED', 0, now(), 'SUCCEEDED') RETURNING id""", Long.class, otherCompany, java.sql.Date.valueOf(today));
        assertThat(admin.http().get("/api/console/crm/job-runs/" + foreign).status()).as("다른 회사 실행").isEqualTo(404);
    }

    @Test
    void aLiveRunConflictsWithItsRunIdAndALostRunnerIsResumedBySameRequest() {
        long runId = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status, cursor, lease_owner, lease_until)
                VALUES (?, 'crm.recovery-evaluation', ?, 'SCHEDULED', 0, now(), 'RUNNING', '{}'::jsonb, 'gone-server', now() + interval '5 minutes') RETURNING id""",
                Long.class, orgA, java.sql.Date.valueOf(today));
        db.update("INSERT INTO job_attempts(organization_id, job_run_id, attempt_no) VALUES (?, ?, 1)", orgA, runId);
        Session manager = as(MANAGER);
        HttpProbe.Reply busy = manager.post(RECOVERY, Map.of());
        assertThat(busy.status()).isEqualTo(409);
        assertThat(busy.json().get("code").asText()).isEqualTo("JOB_RUNNING");
        assertThat(busy.json().get("runId").asText()).isEqualTo(Long.toString(runId));
        JsonNode live = manager.http().get(busy.json().get("statusUrl").asText()).json();
        assertThat(live.get("status").asText()).isEqualTo("RUNNING");
        assertThat(live.get("resumable").asBoolean()).isFalse();

        // 실행하던 서버가 꺼져 실행권이 지남: 상태 주소가 이어 가기를 알리고, 같은 요청이 같은 run의 2번째 시도로 끝낸다
        db.update("UPDATE job_runs SET lease_until = now() - interval '1 second' WHERE id = ?", runId);
        assertThat(manager.http().get("/api/console/crm/job-runs/" + runId).json().get("resumable").asBoolean()).isTrue();
        HttpProbe.Reply resumed = manager.post(RECOVERY, Map.of());
        assertThat(resumed.status()).isEqualTo(202);
        JsonNode done = manager.http().settle(resumed).json();
        assertThat(done.get("runId").asText()).isEqualTo(Long.toString(runId));
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("attempts")).hasSize(2);
        assertThat(done.get("attempts").get(0).get("result").asText()).isEqualTo("LEASE_LOST");
        assertThat(done.get("attempts").get(0).get("errorCode").asText()).isEqualTo("LEASE_EXPIRED");
    }

    @Test
    void aFullExecutorClosesTheAttemptAndTheNextRequestContinuesTheSameRun() {
        DailyCustomerRuns.Job recovery = jobs.stream().filter(j -> j.key().equals("crm.recovery-evaluation")).findFirst().orElseThrow();
        DailyCustomerRuns.Run rejected = runs.accept(recovery, orgA, userId(db, MANAGER), task -> {
            throw new RejectedExecutionException("full");
        });
        assertThat(rejected.errorCode()).isEqualTo("EXECUTOR_BUSY");
        assertThat(rejected.status()).isEqualTo("FAILED");
        assertThat(db.queryForObject("SELECT lease_owner IS NULL FROM job_runs WHERE id = ?", Boolean.class, rejected.id())).as("실행권을 남기지 않음").isTrue();

        Session manager = as(MANAGER);
        HttpProbe.Reply next = manager.post(RECOVERY, Map.of());
        assertThat(next.status()).isEqualTo(202);
        JsonNode done = manager.http().settle(next).json();
        assertThat(done.get("runId").asText()).isEqualTo(Long.toString(rejected.id()));
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("attempts").get(0).get("errorCode").asText()).isEqualTo("EXECUTOR_BUSY");
        assertThat(done.get("attempts").get(1).get("result").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void correctionsAreAcceptedAndALostCorrectionIsResumable() {
        Session admin = as(ADMIN);
        HttpProbe.Reply accepted = admin.post(CORRECTIONS, Map.of("fromDate", today.minusDays(1).toString(), "reason", "늦게 온 주문 반영"));
        assertThat(accepted.status()).as(accepted.body()).isEqualTo(202);
        String id = accepted.json().get("id").asText();
        assertThat(accepted.header("Location")).isEqualTo(CORRECTIONS + "/" + id);
        JsonNode done = admin.http().settle(accepted).json();
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("datesDone").asInt()).isEqualTo(2);

        // 도중에 서버가 꺼진 정정: RUNNING인데 실행권이 지남 → 이어 가기가 끝낸다(끝난 날짜는 건너뜀)
        long stale = db.queryForObject("""
                INSERT INTO crm_state_corrections(organization_id, from_date, to_date, revision, reason, requested_by, input_event_seq, lease_owner, lease_until)
                VALUES (?, ?, ?, (SELECT max(revision) + 1 FROM crm_state_corrections WHERE organization_id = ?), '서버 꺼짐 흉내', ?, 0, 'gone-server',
                        now() - interval '1 second') RETURNING id""", Long.class, orgA, java.sql.Date.valueOf(today), java.sql.Date.valueOf(today), orgA,
                userId(db, ADMIN));
        assertThat(admin.post(CORRECTIONS, Map.of("fromDate", today.toString(), "reason", "새 정정")).json().get("code").asText())
                .as("진행 중 정정이 있으면 새 정정은 막음").isEqualTo("CORRECTION_RUNNING");
        JsonNode view = admin.http().get(CORRECTIONS + "/" + stale).json();
        assertThat(view.get("resumable").asBoolean()).isTrue();
        HttpProbe.Reply resumed = admin.post(CORRECTIONS + "/" + stale + "/resume", Map.of());
        assertThat(resumed.status()).as(resumed.body()).isEqualTo(202);
        assertThat(admin.http().settle(resumed).json().get("status").asText()).isEqualTo("SUCCEEDED");
        HttpProbe.Reply finished = admin.post(CORRECTIONS + "/" + stale + "/resume", Map.of());
        assertThat(finished.status()).as("끝난 정정은 이어 가지 않고 지금 모습").isEqualTo(200);
        assertThat(finished.json().get("status").asText()).isEqualTo("SUCCEEDED");
    }
}
