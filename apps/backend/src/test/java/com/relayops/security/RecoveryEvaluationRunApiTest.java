package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 회복 평가 하루 실행(부록 B-8 "회복 평가 하루 실행 첫 구현"). 같은 날 한 번, 실패 재개는 같은 run의 새 attempt로 커서 다음부터,
 * 살아 있는 실행권이 있으면 409, 권한은 ADMIN·MANAGER.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RecoveryEvaluationRunApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String PATH = "/api/console/crm/recovery-evaluation-runs";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        db.update("DELETE FROM job_attempts");
        db.update("DELETE FROM job_runs");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = LocalDate.now(SEOUL);
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    HttpProbe.Reply run(Session session) {
        return session.http().post(PATH, Map.of(), CSRF_HEADER, session.token());
    }

    /** 해결 못 하고 끝난 상담 두 개로 점수 2인 고객. */
    long riskyCustomer() {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "run-" + System.nanoTime());
        for (int daysAgo : new int[]{5, 2}) {
            long id = db.queryForObject("""
                    INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome) VALUES (?, ?, '합성', 'CLOSED', 'FAILED')
                    RETURNING id""", Long.class, orgA, customer);
            db.update("""
                    INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
                    VALUES (?, ?, 'IN_PROGRESS', 'CLOSED', '합성', 'SYSTEM', ?)""", orgA, id,
                    Timestamp.from(today.minusDays(daysAgo).atTime(10, 0).atZone(SEOUL).toInstant()));
        }
        return customer;
    }

    int entries(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_recovery_entries WHERE customer_id = ?", Integer.class, customer);
    }

    long seedRun(String status, Long lastCustomerId, String leaseUntil) {
        long id = db.queryForObject("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, status, cursor, lease_owner, lease_until)
                VALUES (?, 'crm.recovery-evaluation', ?, 'SCHEDULED', 0, now(), ?, ?::jsonb, ?, now() + ?::interval) RETURNING id""", Long.class,
                orgA, java.sql.Date.valueOf(today), status, lastCustomerId == null ? "{}" : "{\"lastCustomerId\":" + lastCustomerId + "}",
                "RUNNING".equals(status) ? "other-owner" : null, leaseUntil);
        db.update("INSERT INTO job_attempts(organization_id, job_run_id, attempt_no) VALUES (?, ?, 1)", orgA, id);
        return id;
    }

    @Test
    void oneRunPerDayEvaluatesEveryCandidateAndASecondCallIsSkipped() {
        long c = riskyCustomer();
        Session manager = as(MANAGER);
        HttpProbe.Reply first = run(manager);
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        System.out.println("[P2-RUN] " + first.body());
        JsonNode body = first.json();
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.get("basisDate").asText()).isEqualTo(today.toString());
        assertThat(body.get("processedCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(body.get("skipped").asBoolean()).isFalse();
        assertThat(entries(c)).isEqualTo(1);

        JsonNode second = run(as(ADMIN)).json();
        assertThat(second.get("skipped").asBoolean()).as("같은 날 정기 실행은 하나").isTrue();
        assertThat(second.get("runId").asText()).isEqualTo(body.get("runId").asText());
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class)).isEqualTo(1);
        assertThat(entries(c)).isEqualTo(1);
    }

    @Test
    void aFailedRunResumesTheSameRunAfterItsCursor() {
        long before = riskyCustomer();
        long after = riskyCustomer();
        long runId = seedRun("FAILED", before, "0 seconds");
        JsonNode body = run(as(MANAGER)).json();
        assertThat(body.get("runId").asText()).as("새 실행을 만들지 않음").isEqualTo(Long.toString(runId));
        assertThat(body.get("attemptNo").asInt()).isEqualTo(2);
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(entries(before)).as("커서까지는 이미 처리된 것으로 봄").isZero();
        assertThat(entries(after)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT result FROM job_attempts WHERE job_run_id = ? AND attempt_no = 2", String.class, runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aLiveLeaseBlocksAndAnExpiredLeaseIsTakenOver() {
        long runId = seedRun("RUNNING", null, "5 minutes");
        HttpProbe.Reply busy = run(as(MANAGER));
        assertThat(busy.status()).isEqualTo(409);
        assertThat(busy.json().get("code").asText()).isEqualTo("JOB_RUNNING");

        db.update("UPDATE job_runs SET lease_until = now() - interval '1 second' WHERE id = ?", runId);
        JsonNode body = run(as(MANAGER)).json();
        assertThat(body.get("runId").asText()).isEqualTo(Long.toString(runId));
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(db.queryForObject("SELECT result FROM job_attempts WHERE job_run_id = ? AND attempt_no = 1", String.class, runId))
                .as("만료된 앞 시도는 실행권 잃음으로 닫음").isEqualTo("LEASE_LOST");
    }

    @Test
    void onlyEvaluatorRolesMayRunAndCsrfIsRequired() {
        assertThat(run(as(AGENT)).status()).isEqualTo(403);
        assertThat(run(as(OWNER)).status()).isEqualTo(403);
        assertThat(run(as(MARKETER)).status()).isEqualTo(403);
        Session manager = as(MANAGER);
        assertThat(manager.http().post(PATH, Map.of()).status()).as("CSRF 없음").isEqualTo(403);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).isZero();
    }
}
