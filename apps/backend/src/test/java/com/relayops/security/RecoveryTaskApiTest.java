package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.recovery.RecoveryGroups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 회복 진입·확인 작업(설계서 부록 B-8 "회복 진입·확인 작업 첫 구현", 야간 위임 P2 두 번째 조각). f0 + crm 설정.
 * 진입 구간당 1개·멱등, 대기 기한 뒤 작업 1개, 처리 준비, 심각 의견 즉시 검토, 가져가기 동시성, 작업 근거 고객 보기, 역할·CSRF.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RecoveryTaskApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /** 업무 시계. 시험이 시각을 정하지 않으면 실제 시각 그대로라, 이 클래스의 다른 시험은 전과 같다. */
    static final class MovableClock extends Clock {
        static volatile Instant fixed;
        private final ZoneId zone;

        MovableClock(ZoneId zone) {
            this.zone = zone;
        }

        @Override public ZoneId getZone() { return zone; }

        @Override public Clock withZone(ZoneId other) { return new MovableClock(other); }

        @Override public Instant instant() {
            Instant at = fixed;
            return at == null ? Instant.now() : at;
        }
    }

    @TestConfiguration
    static class BusinessTime {
        @Bean
        Clock crmClock() {
            return new MovableClock(SEOUL);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = LocalDate.now(SEOUL);
    }

    @AfterEach
    void backToRealTime() {
        MovableClock.fixed = null;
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

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "recovery-" + System.nanoTime());
    }

    long failedConversation(long customer, long daysAgo) {
        long id = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome) VALUES (?, ?, '합성', 'CLOSED', 'FAILED')
                RETURNING id""", Long.class, orgA, customer);
        db.update("""
                INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
                VALUES (?, ?, 'IN_PROGRESS', 'CLOSED', '합성', 'SYSTEM', ?)""", orgA, id,
                Timestamp.from(today.minusDays(daysAgo).atTime(10, 0).atZone(SEOUL).toInstant()));
        return id;
    }

    JsonNode evaluate(Session session, long customer) {
        HttpProbe.Reply reply = post(session, "/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(customer)));
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    int tasks(long customer, String kind) {
        return db.queryForObject("SELECT count(*) FROM crm_tasks WHERE customer_id=? AND kind=?", Integer.class, customer, kind);
    }

    @Test
    void anEpisodeGetsOneEntryAndANotReadyEntryGetsOneCheckTaskAfterTheWaitDeadline() {
        long c = customer();
        failedConversation(c, 5);
        failedConversation(c, 2);
        Session manager = as(MANAGER);

        JsonNode first = evaluate(manager, c);
        System.out.println("[P2-RECOVERY] " + first);
        assertThat(first.get("score").asInt()).isEqualTo(2);
        assertThat(first.get("entryCreated").asBoolean()).isTrue();
        JsonNode entry = first.get("entry");
        assertThat(entry.get("autoStepStatus").asText()).as("FAILED 종료는 처리 준비 아님").isEqualTo("WAITING");
        assertThat(entry.get("basisConversationIds")).hasSize(2);
        assertThat(Duration.between(Instant.parse(entry.get("enteredAt").asText()), Instant.parse(entry.get("waitUntil").asText())))
                .isEqualTo(Duration.ofDays(7));
        String group = entry.get("experimentGroup").asText();
        assertThat(entry.get("messageStatus").asText()).isEqualTo("CONTROL".equals(group) ? "NOT_APPLICABLE_CONTROL" : "WAITING_READY");

        JsonNode again = evaluate(manager, c);
        assertThat(again.get("entryCreated").asBoolean()).isFalse();
        assertThat(again.get("entry").get("id").asText()).isEqualTo(entry.get("id").asText());
        assertThat(again.get("entry").get("experimentGroup").asText()).as("배정 고정").isEqualTo(group);
        assertThat(tasks(c, "RECOVERY_CHECK")).isZero();

        db.update("UPDATE crm_recovery_entries SET entered_at = now() - interval '8 days', wait_until = now() - interval '1 day' WHERE customer_id = ?", c);
        JsonNode expired = evaluate(manager, c);
        assertThat(expired.get("entry").get("autoStepStatus").asText()).isEqualTo("EXPIRED");
        assertThat(expired.get("createdTaskIds")).hasSize(1);
        assertThat(evaluate(manager, c).get("createdTaskIds")).as("작업은 진입당 1개").isEmpty();
        assertThat(tasks(c, "RECOVERY_CHECK")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='RECOVERY_ENTRY' AND event_type='RECOVERY_WAIT_EXPIRED'",
                Integer.class)).isPositive();
    }

    /** 그 구간 시작일에 원하는 군으로 배정되는 새 합성 고객. */
    long customerIn(String group, LocalDate episodeStart) {
        int percent = db.queryForObject("SELECT recovery_control_percent FROM organization_settings WHERE organization_id = ?", Integer.class, orgA);
        long c = customer();
        while (RecoveryGroups.isControl(orgA, c, episodeStart, percent) != "CONTROL".equals(group)) c = customer();
        return c;
    }

    /**
     * 돌리는 날짜와 시각에 기대지 않게 업무 시계와 배정 군을 고정한다. 동의 사건이 없으므로 메시지 검사 결과는 두 군 모두 SKIPPED다.
     * 확인 작업의 조건은 두 군이 같다(설계서 2부 4장): 발송군은 준비되자마자, 대조군은 첫 허용 시각(10시 이상 18시 미만)에 판정해 작업이 1개 생긴다.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"TREATMENT, 11:00, 1", "TREATMENT, 20:00, 1", "CONTROL, 11:00, 1", "CONTROL, 20:00, 0"})
    void followUpResolutionsMakeTheEntryReadyWithAFixedFortyEightHourWindow(String group, LocalTime at, int tasksNow) {
        today = LocalDate.of(2026, 3, 10);
        MovableClock.fixed = today.atTime(at).atZone(SEOUL).toInstant();
        long c = customerIn(group, today.minusDays(3));
        long first = failedConversation(c, 5);
        long second = failedConversation(c, 3);
        for (long basis : new long[]{first, second}) {
            db.update("""
                    INSERT INTO conversations(organization_id, customer_id, related_conversation_id, subject, status) VALUES (?, ?, ?, '후속 처리', 'RESOLVED')""",
                    orgA, c, basis);
        }
        Session manager = as(MANAGER);
        JsonNode entry = evaluate(manager, c).get("entry");
        assertThat(entry.get("episodeStart").asText()).isEqualTo(today.minusDays(3).toString());
        assertThat(entry.get("experimentGroup").asText()).isEqualTo(group);
        assertThat(entry.get("autoStepStatus").asText()).isEqualTo("READY");
        assertThat(entry.get("messageStatus").asText()).isEqualTo("TREATMENT".equals(group) ? "SKIPPED" : "NOT_APPLICABLE_CONTROL");
        assertThat(tasks(c, "RECOVERY_CHECK")).isEqualTo(tasksNow);
        // 다음 날 첫 허용 시각이 지나면 두 군 모두 확인 작업이 정확히 1개다(이미 있으면 늘지 않음)
        MovableClock.fixed = today.plusDays(1).atTime(10, 0).atZone(SEOUL).toInstant();
        assertThat(evaluate(manager, c).get("createdTaskIds")).hasSize(1 - tasksNow);
        assertThat(tasks(c, "RECOVERY_CHECK")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE customer_id = ? AND status = 'ACCEPTED'", Integer.class, c)).isZero();
        assertThat(Duration.between(Instant.parse(entry.get("sendBasisAt").asText()), Instant.parse(entry.get("sendExpiresAt").asText())))
                .isEqualTo(Duration.ofHours(48));
    }

    @Test
    void aConfirmedSevereVocRaisesOneImmediateReviewTaskEvenWithoutAnEpisode() {
        long c = customer();
        long conversation = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject) VALUES (?, ?, '합성') RETURNING id",
                Long.class, orgA, c);
        db.update("""
                INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref,
                    experienced_at, severity, confirmed_by, confirmed_at)
                VALUES (?, ?, ?, 'CONFIRMED_HIGH_VOC', 'ASSERT', ?, now() - interval '1 day', 'CRITICAL', ?, now())""",
                orgA, c, conversation, "voc:severe-" + c, userId(db, MANAGER));
        Session admin = as(ADMIN);
        JsonNode result = evaluate(admin, c);
        assertThat(result.get("score").asInt()).isEqualTo(1);
        assertThat(result.get("entry").isNull()).as("1점은 회복 진입 없음").isTrue();
        assertThat(result.get("createdTaskIds")).hasSize(1);
        assertThat(evaluate(admin, c).get("createdTaskIds")).isEmpty();
        assertThat(db.queryForObject("SELECT escalated_role FROM crm_tasks WHERE customer_id=? AND kind='SEVERE_REVIEW'", String.class, c))
                .isEqualTo("MANAGER");
    }

    @Test
    void onlyOneOfManyConcurrentClaimsWinsAndTheWinnerGainsAccessUntilTheTaskEnds() throws Exception {
        long c = customer();
        failedConversation(c, 4);
        failedConversation(c, 1);
        Session manager = as(MANAGER);
        evaluate(manager, c);
        db.update("UPDATE crm_recovery_entries SET entered_at = now() - interval '8 days', wait_until = now() - interval '1 day' WHERE customer_id = ?", c);
        String taskId = evaluate(manager, c).get("createdTaskIds").get(0).asText();

        Session agent = as(AGENT);
        HttpProbe.Reply queue = agent.http().get("/api/console/tasks?scope=queue");
        JsonNode queued = queue.json().get("items").get(0);
        assertThat(queued.has("customerId")).as("대기열 요약에는 고객 ID 없음").isFalse();
        assertThat(agent.http().get("/api/console/customers/" + c + "/state").status()).as("가져가기 전").isEqualTo(404);

        int parallel = 10;
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        List<Integer> statuses = new ArrayList<>();
        try {
            CyclicBarrier start = new CyclicBarrier(parallel);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                Session who = i % 2 == 0 ? agent : manager;
                results.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return post(who, "/api/console/tasks/" + taskId + "/claim", Map.of("expectedVersion", 0)).status();
                }));
            }
            for (Future<Integer> result : results) statuses.add(result.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        System.out.println("[P2-TASK] 동시 가져가기 " + parallel + "건 → " + statuses);
        assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(parallel - 1);

        // 승자를 상담 담당자로 고정해 근거 고객 보기를 확인한다(배정: 팀장).
        long version = db.queryForObject("SELECT row_version FROM crm_tasks WHERE id=?", Long.class, Long.parseLong(taskId));
        HttpProbe.Reply assigned = post(manager, "/api/console/tasks/" + taskId + "/assign",
                Map.of("assigneeUserId", Long.toString(userId(db, AGENT)), "expectedVersion", version));
        assertThat(assigned.status()).as(assigned.body()).isEqualTo(200);
        assertThat(agent.http().get("/api/console/customers/" + c + "/state").status()).as("작업 근거").isEqualTo(200);
        assertThat(agent.http().get("/api/console/tasks?scope=mine").json().get("items").get(0).get("customerId").asText())
                .isEqualTo(Long.toString(c));

        long current = assigned.json().get("rowVersion").asLong();
        assertThat(post(agent, "/api/console/tasks/" + taskId + "/complete", Map.of("expectedVersion", current)).status()).isEqualTo(422);
        assertThat(post(agent, "/api/console/tasks/" + taskId + "/complete",
                Map.of("expectedVersion", current - 1, "resolutionCode", "CONTACTED", "note", "합성 메모")).status()).isEqualTo(409);
        HttpProbe.Reply done = post(agent, "/api/console/tasks/" + taskId + "/complete",
                Map.of("expectedVersion", current, "resolutionCode", "CONTACTED", "note", "합성 메모"));
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(done.json().get("status").asText()).isEqualTo("DONE");
        assertThat(agent.http().get("/api/console/customers/" + c + "/state").status()).as("작업이 끝나면 근거 없음").isEqualTo(404);
        assertThat(post(manager, "/api/console/tasks/" + taskId + "/cancel", Map.of("expectedVersion", current + 1, "reason", "x")).status())
                .as("끝난 작업은 취소 불가").isEqualTo(409);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='CRM_TASK' AND aggregate_id=?", Integer.class,
                Long.parseLong(taskId))).isGreaterThanOrEqualTo(4);
    }

    @Test
    void rolesAndCsrfFollowPartThreeChapterOne() {
        long c = customer();
        for (String email : new String[]{PLANNER, MARKETER, ADMIN}) {
            HttpProbe.Reply reply = as(email).http().get("/api/console/tasks");
            assertThat(reply.status()).as(email).isEqualTo(403);
            assertThat(reply.json().get("code").asText()).isEqualTo("ROLE_FORBIDDEN");
        }
        assertThat(as(OWNER).http().get("/api/console/tasks").status()).isEqualTo(200);
        assertThat(as(AGENT).http().get("/api/console/tasks?scope=all").status()).isEqualTo(403);
        assertThat(post(as(AGENT), "/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(c))).status()).isEqualTo(403);
        Session manager = as(MANAGER);
        HttpProbe.Reply noCsrf = manager.http().post("/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(c)));
        assertThat(noCsrf.status()).isEqualTo(403);
        assertThat(noCsrf.json().get("code").asText()).isEqualTo("CSRF_INVALID");
        assertThat(post(manager, "/api/console/tasks/99999999/claim", Map.of("expectedVersion", 0)).status()).isEqualTo(404);
    }
}
