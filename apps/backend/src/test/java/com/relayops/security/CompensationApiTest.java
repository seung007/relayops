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
import java.time.Instant;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 회복 보상 요청·승인(부록 B-8 "회복 보상 요청·승인 첫 구현", 부록 A 회복6). f0 + crm 설정.
 * 승인 전 실행 0, 요청자 본인 승인 금지, 대표 403, 멱등, 판 충돌, FAKE 실행 결과 미상.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class CompensationApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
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

    HttpProbe.Reply post(Session session, String path, Object body) {
        return session.http().post(path, body, CSRF_HEADER, session.token());
    }

    record Task(long customer, long id) {}

    /** 진행 중인 회복 확인 작업 하나(담당자 지정). */
    Task task(String assignee) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "comp-" + System.nanoTime());
        long conversation = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'RESOLVED') RETURNING id",
                Long.class, orgA, customer);
        Instant now = Instant.now();
        long entry = db.queryForObject("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, auto_step_status, message_status, settings_version_id)
                VALUES (?, ?, current_date, ?, 'TREATMENT', ?, ?, 'WAITING', 'CHANNEL_NOT_ENABLED', 0) RETURNING id""", Long.class,
                orgA, customer, Timestamp.from(now), new Long[]{conversation}, Timestamp.from(now.plusSeconds(86400)));
        long id = db.queryForObject("""
                INSERT INTO crm_tasks(organization_id, customer_id, entry_id, kind, reason_code, status, assignee_user_id, due_at)
                VALUES (?, ?, ?, 'RECOVERY_CHECK', 'NOT_READY_BY_WAIT_DEADLINE', 'IN_PROGRESS', ?, now() + interval '1 day') RETURNING id""",
                Long.class, orgA, customer, entry, userId(db, assignee));
        return new Task(customer, id);
    }

    Map<String, Object> body(String key, long amount) {
        return Map.of("kind", "COUPON", "amountKrw", amount, "reason", "배송 지연 사과", "idempotencyKey", key);
    }

    int executed(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_compensation_requests WHERE customer_id=? AND execution_key IS NOT NULL", Integer.class, customer);
    }

    @Test
    void anAgentRequestWaitsForAManagerAndRunsOnceAsFakeAfterApproval() {
        Task t = task(AGENT);
        Session agent = as(AGENT);
        HttpProbe.Reply requested = post(agent, "/api/console/tasks/" + t.id() + "/compensation-requests", body("c-1", 5000));
        assertThat(requested.status()).as(requested.body()).isEqualTo(201);
        assertThat(requested.json().get("status").asText()).isEqualTo("REQUESTED");
        assertThat(requested.body()).doesNotContain("experimentGroup").doesNotContain("score").doesNotContain("customerValue");
        assertThat(executed(t.customer())).as("승인 전 실행 0").isZero();
        String id = requested.json().get("id").asText();

        assertThat(post(agent, "/api/console/tasks/" + t.id() + "/compensation-requests", body("c-1", 5000)).json().get("id").asText())
                .as("같은 키·같은 본문").isEqualTo(id);
        assertThat(post(agent, "/api/console/tasks/" + t.id() + "/compensation-requests", body("c-1", 9000)).json().get("code").asText())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(post(agent, "/api/console/compensation-requests/" + id + "/decision",
                Map.of("decision", "APPROVED", "reason", "자기 승인", "expectedVersion", 0)).status()).as("담당자는 승인 권한 없음").isEqualTo(403);
        Session owner = as(OWNER);
        assertThat(post(owner, "/api/console/compensation-requests/" + id + "/decision",
                Map.of("decision", "APPROVED", "reason", "예산", "expectedVersion", 0)).status()).as("대표 예산 경로는 열지 않음").isEqualTo(403);

        Session manager = as(MANAGER);
        assertThat(post(manager, "/api/console/compensation-requests/" + id + "/decision",
                Map.of("decision", "APPROVED", "reason", "확인", "expectedVersion", 5)).json().get("code").asText()).isEqualTo("VERSION_CONFLICT");
        HttpProbe.Reply approved = post(manager, "/api/console/compensation-requests/" + id + "/decision",
                Map.of("decision", "APPROVED", "reason", "확인", "expectedVersion", 0));
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        assertThat(approved.json().get("status").asText()).isEqualTo("EXECUTED");
        assertThat(approved.json().get("executionKey").asText()).isEqualTo("compensation:" + id + ":FAKE");
        assertThat(approved.json().get("fakeExecution").asBoolean()).isTrue();
        assertThat(post(manager, "/api/console/compensation-requests/" + id + "/decision",
                Map.of("decision", "REJECTED", "reason", "다시", "expectedVersion", 2)).json().get("code").asText()).isEqualTo("INVALID_TRANSITION");
        assertThat(executed(t.customer())).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='COMPENSATION' AND aggregate_id=?", Integer.class,
                Long.parseLong(id))).isEqualTo(3);
    }

    @Test
    void aManagerCannotApproveTheirOwnRequest() {
        Task t = task(MANAGER);
        Session manager = as(MANAGER);
        HttpProbe.Reply requested = post(manager, "/api/console/tasks/" + t.id() + "/compensation-requests", body("m-1", 3000));
        assertThat(requested.status()).as(requested.body()).isEqualTo(201);
        HttpProbe.Reply self = post(manager, "/api/console/compensation-requests/" + requested.json().get("id").asText() + "/decision",
                Map.of("decision", "APPROVED", "reason", "본인", "expectedVersion", 0));
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.json().get("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        assertThat(executed(t.customer())).isZero();
    }

    @Test
    void anUnknownFakeResultIsNotShownAsExecutedAndRejectionRunsNothing() {
        Task unknown = task(AGENT);
        db.update("INSERT INTO crm_fake_channel_outcomes(organization_id, customer_id, outcome) VALUES (?, ?, 'UNKNOWN')", orgA, unknown.customer());
        Session agent = as(AGENT);
        Session manager = as(MANAGER);
        String a = post(agent, "/api/console/tasks/" + unknown.id() + "/compensation-requests", body("u-1", 1000)).json().get("id").asText();
        JsonNode result = post(manager, "/api/console/compensation-requests/" + a + "/decision",
                Map.of("decision", "APPROVED", "reason", "확인", "expectedVersion", 0)).json();
        assertThat(result.get("status").asText()).isEqualTo("EXECUTION_UNKNOWN");

        Task rejected = task(AGENT);
        String b = post(agent, "/api/console/tasks/" + rejected.id() + "/compensation-requests", body("r-1", 1000)).json().get("id").asText();
        assertThat(post(manager, "/api/console/compensation-requests/" + b + "/decision",
                Map.of("decision", "REJECTED", "reason", "대상 아님", "expectedVersion", 0)).json().get("status").asText()).isEqualTo("REJECTED");
        assertThat(executed(rejected.customer())).isZero();
    }

    @Test
    void requestsNeedAnInProgressAssignedTaskAndListsFollowTheRole() {
        Task other = task(MANAGER);
        Session agent = as(AGENT);
        assertThat(post(agent, "/api/console/tasks/" + other.id() + "/compensation-requests", body("x-1", 1000)).status()).as("남의 작업").isEqualTo(404);
        Task mine = task(AGENT);
        assertThat(post(agent, "/api/console/tasks/" + mine.id() + "/compensation-requests",
                Map.of("kind", "CASH", "amountKrw", 1000, "reason", "x", "idempotencyKey", "x-2")).status()).isEqualTo(400);
        assertThat(post(agent, "/api/console/tasks/" + mine.id() + "/compensation-requests", body("x-3", 0)).status()).isEqualTo(400);
        db.update("UPDATE crm_tasks SET status='DONE', resolution_code='CONTACTED', note='끝' WHERE id=?", mine.id());
        assertThat(post(agent, "/api/console/tasks/" + mine.id() + "/compensation-requests", body("x-4", 1000)).status()).isEqualTo(409);

        Session manager = as(MANAGER);
        post(manager, "/api/console/tasks/" + other.id() + "/compensation-requests", body("x-5", 1000));
        String agentId = Long.toString(userId(db, AGENT));
        agent.http().get("/api/console/compensation-requests").json().get("items")
                .forEach(item -> assertThat(item.get("requestedBy").asText()).as("담당자는 자기 요청만").isEqualTo(agentId));
        assertThat(as(OWNER).http().get("/api/console/compensation-requests?status=REQUESTED").json().get("items").size()).isGreaterThanOrEqualTo(1);
        assertThat(as(MARKETER).http().get("/api/console/compensation-requests").status()).isEqualTo(403);
    }
}
