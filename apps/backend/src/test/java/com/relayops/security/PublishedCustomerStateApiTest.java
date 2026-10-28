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

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 직원용 고객 상태 조회가 발행된 활성 결과만 읽는지(설계서 부록 B-8 "고객 상태 조회의 발행 결과 읽기").
 * 확인: 미발행, 계산 중·실패 때 이전 성공 결과, 정정 반영, 활성 결과 교체 중 판 일관성, 다른 회사·칸 가림, 조회가 업무 상태를 바꾸지 않음,
 * 흐름 진입은 정정이 아니라 오늘 정기 실행 성공에만 열림.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class PublishedCustomerStateApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String KEY = "crm.customer-state";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        db.execute("DROP TRIGGER IF EXISTS test_fail_published_state ON customer_state_values");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        today = LocalDate.now(SEOUL);
        clearDailyRuns(db);
    }

    long customer(long organizationId) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, organizationId, "pub-" + System.nanoTime());
    }

    void order(long organizationId, long customerId, LocalDate day) {
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 10000, ?)",
                organizationId, customerId, "PUB-" + System.nanoTime(), Timestamp.from(day.atTime(12, 0).atZone(SEOUL).toInstant()));
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email, long organizationId) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        assertThat(select(http, token, Long.toString(organizationId)).status()).isEqualTo(200);
        return new Session(http, csrf(http));
    }

    JsonNode state(Session session, long customerId, String query) {
        HttpProbe.Reply reply = session.http().get("/api/console/customers/" + customerId + "/state" + query);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    HttpProbe.Reply publish() {
        Session admin = as(ADMIN, orgA);
        return admin.http().settle(admin.http().post("/api/console/crm/state-runs", Map.of(), CSRF_HEADER, admin.token()));
    }

    JsonNode correct(LocalDate from) {
        Session admin = as(ADMIN, orgA);
        HttpProbe.Reply reply = admin.http().settle(admin.http().post("/api/console/crm/state-corrections", Map.of("fromDate", from.toString(), "reason", "늦게 온 주문 반영"),
                CSRF_HEADER, admin.token()));
        assertThat(reply.json().get("status").asText()).as(reply.body()).isEqualTo("SUCCEEDED");
        return reply.json();
    }

    long scheduledJobRun(LocalDate basis) {
        return db.queryForObject("SELECT id FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED'",
                Long.class, orgA, KEY, Date.valueOf(basis));
    }

    @Test
    void notPublishedThenRunningOrFailedServeOnlyThePreviousSuccessfulResult() {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(10));
        Session owner = as(OWNER, orgA);

        JsonNode none = state(owner, c, "");
        assertThat(none.get("publication").get("status").asText()).isEqualTo("NOT_PUBLISHED");
        assertThat(none.get("publication").get("requestedRunStatus").asText()).isEqualTo("NOT_STARTED");
        assertThat(none.get("stage").isNull()).as("조회 때 계산한 값을 대신 돌려주지 않음").isTrue();
        assertThat(none.get("reasonCode").isNull()).isTrue();
        assertThat(none.get("allowedFacts").isNull()).isTrue();
        assertThat(none.get("basisDate").isNull()).isTrue();
        assertThat(none.get("requestedBasisDate").asText()).isEqualTo(today.toString());

        // 시험 준비: 오늘 정기 실행으로 발행한 뒤 그 실행을 어제 기준일로 옮겨 "어제 성공 결과만 있는 아침"을 만든다.
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        long yesterdayJob = scheduledJobRun(today);
        LocalDate yesterday = today.minusDays(1);
        db.update("UPDATE job_runs SET basis_date = ? WHERE id = ?", Date.valueOf(yesterday), yesterdayJob);
        db.update("UPDATE customer_state_runs SET basis_date = ? WHERE job_run_id = ?", Date.valueOf(yesterday), yesterdayJob);
        db.update("UPDATE crm_state_active_runs SET basis_date = ? WHERE organization_id = ? AND basis_date = ?", Date.valueOf(yesterday), orgA,
                Date.valueOf(today));
        long previousRun = db.queryForObject("SELECT id FROM customer_state_runs WHERE job_run_id = ?", Long.class, yesterdayJob);

        JsonNode morning = state(owner, c, "");
        assertThat(morning.get("publication").get("status").asText()).isEqualTo("PREVIOUS");
        assertThat(morning.get("publication").get("requestedRunStatus").asText()).isEqualTo("NOT_STARTED");
        assertThat(morning.get("basisDate").asText()).isEqualTo(yesterday.toString());
        assertThat(morning.get("versions").get("stateRunId").asText()).isEqualTo(Long.toString(previousRun));
        assertThat(morning.get("stage").asText()).isEqualTo("NEW");
        assertThat(morning.get("allowedFacts").get("orderCount").asInt()).isEqualTo(1);

        // 오늘 새 주문이 생겨도 발행 전에는 조회 결과가 바뀌지 않음(실시간 계산 없음)
        order(orgA, c, today.minusDays(2));
        assertThat(state(owner, c, "").get("allowedFacts").get("orderCount").asInt()).isEqualTo(1);

        // 오늘 정기 실행이 이 고객에서 실패: 다른 고객 값은 실패한 run에 쓰였지만 발행되지 않음
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_published_state() RETURNS trigger AS $$
                BEGIN
                  IF NEW.customer_id = %d AND (SELECT purpose FROM customer_state_runs WHERE id = NEW.state_run_id) = 'SCHEDULED' THEN
                    RAISE EXCEPTION 'test failure';
                  END IF;
                  RETURN NEW;
                END; $$ LANGUAGE plpgsql""".formatted(c));
        db.execute("CREATE TRIGGER test_fail_published_state BEFORE INSERT ON customer_state_values FOR EACH ROW EXECUTE FUNCTION test_fail_published_state()");
        HttpProbe.Reply failed;
        try {
            failed = publish();
        } finally {
            db.execute("DROP TRIGGER test_fail_published_state ON customer_state_values");
        }
        assertThat(failed.json().get("status").asText()).as(failed.body()).isEqualTo("FAILED");
        long todayJob = scheduledJobRun(today);
        // 시험 준비: 실패한 run에 이 고객의 발행 전 값이 남아 있는 경우(청크가 저장된 뒤 실패)를 만든다
        long failedRun = db.queryForObject("SELECT id FROM customer_state_runs WHERE job_run_id = ?", Long.class, todayJob);
        db.update("""
                INSERT INTO customer_state_values(organization_id, state_run_id, customer_id, stage, reason_code, order_count, cycle_days, cycle_source)
                VALUES (?, ?, ?, 'CHURNED', 'UNPUBLISHED_TEST', 9, 60, 'DEFAULT')""", orgA, failedRun, c);

        JsonNode afterFailure = state(owner, c, "");
        assertThat(afterFailure.get("publication").get("status").asText()).isEqualTo("PREVIOUS");
        assertThat(afterFailure.get("publication").get("requestedRunStatus").asText()).isEqualTo("FAILED");
        assertThat(afterFailure.get("versions").get("stateRunId").asText()).isEqualTo(Long.toString(previousRun));
        assertThat(afterFailure.get("allowedFacts").get("orderCount").asInt()).isEqualTo(1);
        assertThat(afterFailure.get("reasonCode").asText()).as("발행 전 값을 읽지 않음").isNotEqualTo("UNPUBLISHED_TEST");

        // 계산 중(실행권이 살아 있는 RUNNING)에도 이전 성공 결과
        db.update("UPDATE job_runs SET status = 'RUNNING', lease_owner = 'test', lease_until = now() + interval '10 minutes' WHERE id = ?", todayJob);
        JsonNode running = state(owner, c, "");
        assertThat(running.get("publication").get("status").asText()).isEqualTo("PREVIOUS");
        assertThat(running.get("publication").get("requestedRunStatus").asText()).isEqualTo("RUNNING");
        assertThat(running.get("versions").get("stateRunId").asText()).isEqualTo(Long.toString(previousRun));
        db.update("UPDATE job_runs SET status = 'FAILED', lease_owner = NULL, lease_until = NULL WHERE id = ?", todayJob);

        // 같은 run의 새 시도로 이어 가 발행하면 오늘 결과
        HttpProbe.Reply resumed = publish();
        assertThat(resumed.json().get("status").asText()).as(resumed.body()).isEqualTo("SUCCEEDED");
        assertThat(scheduledJobRun(today)).isEqualTo(todayJob);
        JsonNode current = state(owner, c, "");
        assertThat(current.get("publication").get("status").asText()).isEqualTo("CURRENT");
        assertThat(current.get("publication").get("requestedRunStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(current.get("basisDate").asText()).isEqualTo(today.toString());
        assertThat(current.get("allowedFacts").get("orderCount").asInt()).isEqualTo(2);
        assertThat(current.get("sourceOrders")).hasSize(2);

        // 회사 A 실행 뒤에 생긴 고객은 결과에 없다고 알림(값을 계산해 채우지 않음)
        long late = customer(orgA);
        JsonNode notInRun = state(owner, late, "");
        assertThat(notInRun.get("publication").get("status").asText()).isEqualTo("NOT_IN_RUN");
        assertThat(notInRun.get("stage").isNull()).isTrue();
        assertThat(notInRun.get("allowedFacts").isNull()).isTrue();
    }

    @Test
    void aCorrectionIsShownByTheQueryButFlowEntryStillWaitsForTheScheduledRun() {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(40));
        Session owner = as(OWNER, orgA);
        Session marketer = as(MARKETER, orgA);
        int[] actionsBefore = actionCounts();

        correct(today.minusDays(1));
        JsonNode corrected = state(owner, c, "");
        assertThat(corrected.get("versions").get("purpose").asText()).isEqualTo("CORRECTION");
        assertThat(corrected.get("versions").get("revision").asInt()).isEqualTo(1);
        assertThat(corrected.get("publication").get("status").asText()).isEqualTo("CURRENT");
        assertThat(corrected.get("publication").get("requestedRunStatus").asText()).as("정기 실행은 아직").isEqualTo("NOT_STARTED");

        // 정정 결과가 활성이어도 흐름 진입 조건은 오늘 정기 실행 성공
        HttpProbe.Reply blocked = marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(c)), CSRF_HEADER,
                marketer.token());
        assertThat(blocked.status()).as(blocked.body()).isEqualTo(409);
        assertThat(blocked.json().get("code").asText()).isEqualTo("STATE_RUN_NOT_READY");

        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode afterScheduled = state(owner, c, "");
        assertThat(afterScheduled.get("versions").get("purpose").asText()).as("정기 실행이 정정을 덮지 않음").isEqualTo("CORRECTION");
        assertThat(afterScheduled.get("publication").get("requestedRunStatus").asText()).isEqualTo("SUCCEEDED");

        // 늦게 온 주문 → 두 번째 정정: 조회는 새 판을 읽고, 옛 판(정기·정정 1)은 남음
        order(orgA, c, today.minusDays(5));
        correct(today.minusDays(1));
        JsonNode second = state(owner, c, "");
        assertThat(second.get("versions").get("revision").asInt()).isEqualTo(2);
        assertThat(second.get("allowedFacts").get("orderCount").asInt()).isEqualTo(2);
        assertThat(second.get("sourceOrders")).hasSize(2);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE organization_id = ? AND basis_date = ?", Integer.class, orgA,
                Date.valueOf(today))).isEqualTo(3);

        // 정정·조회는 흐름 진입·발송·작업·회복 진입을 만들지 않음
        assertThat(actionCounts()).containsExactly(actionsBefore);

        // 흐름 평가는 열리고, 이 고객은 주기 상품이 없어 진입 없음
        HttpProbe.Reply evaluated = marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(c)), CSRF_HEADER,
                marketer.token());
        assertThat(evaluated.status()).as(evaluated.body()).isEqualTo(200);
        assertThat(evaluated.json().get("enrolledIds")).isEmpty();
    }

    /** 과거 조회: 그날 결과(CURRENT)와 그 이하 최신 결과(PREVIOUS, 실제 기준일·실행·판)를 구분. 정기 실행이 쌓은 과거 결과도 정정 없이 보임. */
    @Test
    void aPastQueryTellsAnExactDayFromTheLatestEarlierResult() {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(20));
        Session owner = as(OWNER, orgA);
        // 시험 준비: 오늘 정기 실행을 3일 전 기준일로 옮겨 "3일 전에 돈 정기 실행"을 만든다
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        long job = scheduledJobRun(today);
        LocalDate threeAgo = today.minusDays(3);
        db.update("UPDATE job_runs SET basis_date = ? WHERE id = ?", Date.valueOf(threeAgo), job);
        db.update("UPDATE customer_state_runs SET basis_date = ? WHERE job_run_id = ?", Date.valueOf(threeAgo), job);
        db.update("UPDATE crm_state_active_runs SET basis_date = ? WHERE organization_id = ? AND basis_date = ?", Date.valueOf(threeAgo), orgA,
                Date.valueOf(today));
        long scheduledRun = db.queryForObject("SELECT id FROM customer_state_runs WHERE job_run_id = ?", Long.class, job);
        correct(today.minusDays(1));

        JsonNode exactScheduled = state(owner, c, "?basisDate=" + threeAgo);
        assertThat(exactScheduled.get("publication").get("status").asText()).as("정정 없이 정기 실행 결과로 그날이 보임").isEqualTo("CURRENT");
        assertThat(exactScheduled.get("basisDate").asText()).isEqualTo(threeAgo.toString());
        assertThat(exactScheduled.get("versions").get("purpose").asText()).isEqualTo("SCHEDULED");
        assertThat(exactScheduled.get("publication").get("requestedRunStatus").asText()).isEqualTo("SUCCEEDED");

        JsonNode earlier = state(owner, c, "?basisDate=" + today.minusDays(2));
        assertThat(earlier.get("publication").get("status").asText()).as("그날 결과 없음 → 그 이하 최신").isEqualTo("PREVIOUS");
        assertThat(earlier.get("requestedBasisDate").asText()).isEqualTo(today.minusDays(2).toString());
        assertThat(earlier.get("basisDate").asText()).isEqualTo(threeAgo.toString());
        assertThat(earlier.get("versions").get("stateRunId").asText()).isEqualTo(Long.toString(scheduledRun));
        assertThat(earlier.get("versions").get("revision").asInt()).isZero();
        assertThat(earlier.get("publication").get("requestedRunStatus").asText()).isEqualTo("NOT_STARTED");

        JsonNode exactCorrection = state(owner, c, "?basisDate=" + today.minusDays(1));
        assertThat(exactCorrection.get("publication").get("status").asText()).isEqualTo("CURRENT");
        assertThat(exactCorrection.get("versions").get("purpose").asText()).isEqualTo("CORRECTION");
        assertThat(exactCorrection.get("versions").get("revision").asInt()).isEqualTo(1);

        assertThat(state(owner, c, "?basisDate=" + today.minusDays(5)).get("publication").get("status").asText()).isEqualTo("NOT_PUBLISHED");
    }

    /** V42 이전 행(근거 없음)은 NOT_RETAINED로 오류 없이 보이고, 새 실행에서 근거가 빠지면 발행하지 않음(둘을 구분). */
    @Test
    void legacyRowsShowEvidenceNotRetainedAndNewRunsNeverPublishWithoutEvidence() {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(20));
        long other = customer(orgA);
        Session owner = as(OWNER, orgA);

        // 새 정기 실행에서 근거가 빠지는 경우(시험용 트리거가 근거를 지움): 발행하지 않고 실패
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_published_state() RETURNS trigger AS $$
                BEGIN NEW.explanation := NULL; RETURN NEW; END; $$ LANGUAGE plpgsql""");
        db.execute("CREATE TRIGGER test_fail_published_state BEFORE INSERT OR UPDATE ON customer_state_values FOR EACH ROW EXECUTE FUNCTION test_fail_published_state()");
        HttpProbe.Reply missing;
        HttpProbe.Reply missingCorrection;
        try {
            missing = publish();
            Session admin = as(ADMIN, orgA);
            missingCorrection = admin.http().settle(admin.http().post("/api/console/crm/state-corrections", Map.of("fromDate", today.toString(), "reason", "근거 누락 시험"),
                    CSRF_HEADER, admin.token()));
        } finally {
            db.execute("DROP TRIGGER test_fail_published_state ON customer_state_values");
        }
        assertThat(missing.json().get("status").asText()).as(missing.body()).isEqualTo("FAILED");
        assertThat(missing.json().get("errorCode").asText()).as("근거를 쓰지 못한 고객에서 실패, 재개 때 다시 계산").isEqualTo("CUSTOMER_EVALUATION_FAILED");
        assertThat(missingCorrection.json().get("status").asText()).as(missingCorrection.body()).isEqualTo("FAILED");
        assertThat(db.queryForObject("SELECT count(*) FROM crm_state_active_runs WHERE organization_id = ?", Integer.class, orgA))
                .as("근거 없는 새 결과는 활성이 되지 않음").isZero();
        assertThat(state(owner, c, "").get("publication").get("status").asText()).isEqualTo("NOT_PUBLISHED");

        // 같은 실행을 이어 가면 근거와 함께 발행
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(state(owner, c, "").get("publication").get("evidenceStatus").asText()).isEqualTo("STORED");

        // 시험 준비: 이 고객 행을 V42 이전 행처럼 근거 없이 둔다
        db.update("""
                UPDATE customer_state_values SET explanation = NULL
                WHERE customer_id = ? AND state_run_id = (SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?)""",
                c, orgA, Date.valueOf(today));
        HttpProbe.Reply legacy = owner.http().get("/api/console/customers/" + c + "/state");
        assertThat(legacy.status()).as(legacy.body()).isEqualTo(200);
        JsonNode body = legacy.json();
        assertThat(body.get("publication").get("evidenceStatus").asText()).isEqualTo("NOT_RETAINED");
        assertThat(body.get("stage").asText()).as("단계·이유는 그대로").isEqualTo("NEW");
        assertThat(body.get("allowedFacts").isNull()).as("지금 원천으로 추정해 채우지 않음").isTrue();
        assertThat(body.get("sourceOrders")).isEmpty();
        assertThat(body.get("versions").get("calcVersion").isNull()).isTrue();
        assertThat(body.get("quarantinedFutureOrderCount").isNull()).isTrue();
        assertThat(state(owner, other, "").get("publication").get("evidenceStatus").asText()).isEqualTo("STORED");
        assertThat(state(owner, customer(orgA), "").get("publication").get("evidenceStatus").isNull()).as("실행 뒤 고객은 행이 없음").isTrue();
    }

    int[] actionCounts() {
        return new int[]{
                db.queryForObject("SELECT count(*) FROM crm_flow_enrollments", Integer.class),
                db.queryForObject("SELECT count(*) FROM crm_message_attempts", Integer.class),
                db.queryForObject("SELECT count(*) FROM crm_tasks", Integer.class),
                db.queryForObject("SELECT count(*) FROM crm_recovery_entries", Integer.class)};
    }

    record Expected(String stage, String reason, int orderCount, int sources, int revision, String hash) {}

    @Test
    void responsesNeverMixTwoRunsWhileTheActiveResultIsSwitched() throws Exception {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(10));
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        order(orgA, c, today.minusDays(3));
        correct(today);

        Map<Long, Expected> runs = new HashMap<>();
        db.query("""
                SELECT r.id, r.revision, r.result_hash, v.stage, v.reason_code, v.order_count, jsonb_array_length(v.explanation->'sourceOrders') AS sources
                FROM customer_state_runs r JOIN customer_state_values v ON v.state_run_id = r.id AND v.customer_id = ?
                WHERE r.organization_id = ? AND r.basis_date = ?""", rs -> {
            runs.put(rs.getLong("id"), new Expected(rs.getString("stage"), rs.getString("reason_code"), rs.getInt("order_count"), rs.getInt("sources"),
                    rs.getInt("revision"), rs.getString("result_hash")));
        }, c, orgA, Date.valueOf(today));
        assertThat(runs).hasSize(2);
        assertThat(runs.values()).extracting(Expected::orderCount).containsExactlyInAnyOrder(1, 2);
        List<Long> ids = new ArrayList<>(runs.keySet());

        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger flips = new AtomicInteger();
        Thread switcher = new Thread(() -> {
            Iterator<Long> next = null;
            while (!done.get()) {
                if (next == null || !next.hasNext()) next = ids.iterator();
                db.update("UPDATE crm_state_active_runs SET state_run_id = ?, switched_at = now() WHERE organization_id = ? AND basis_date = ?",
                        next.next(), orgA, Date.valueOf(today));
                flips.incrementAndGet();
            }
        });
        Session owner = as(OWNER, orgA);
        Set<Long> seen = new HashSet<>();
        switcher.start();
        int reads = 0;
        try {
            while (reads < 300 && (reads < 60 || seen.size() < 2)) {
                JsonNode body = state(owner, c, "");
                long run = Long.parseLong(body.get("versions").get("stateRunId").asText());
                Expected expected = runs.get(run);
                assertThat(expected).as("알려진 run").isNotNull();
                assertThat(body.get("stage").asText()).isEqualTo(expected.stage());
                assertThat(body.get("reasonCode").asText()).isEqualTo(expected.reason());
                assertThat(body.get("allowedFacts").get("orderCount").asInt()).isEqualTo(expected.orderCount());
                assertThat(body.get("sourceOrders")).hasSize(expected.sources());
                assertThat(body.get("versions").get("revision").asInt()).isEqualTo(expected.revision());
                assertThat(body.get("publication").get("resultHash").asText()).isEqualTo(expected.hash());
                seen.add(run);
                reads++;
            }
        } finally {
            done.set(true);
            switcher.join();
        }
        System.out.println("[STATE-READ-SWITCH] reads=" + reads + " flips=" + flips.get() + " seenRuns=" + seen.size());
        assertThat(seen).as("교체 중 두 판을 모두 읽었고 섞인 응답 없음").hasSize(2);
    }

    @Test
    void queryingDoesNotRecalculatePublishOrChangeBusinessState() {
        long c = customer(orgA);
        order(orgA, c, today.minusDays(20));
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");
        db.update("""
                INSERT INTO conversations(organization_id, customer_id, assigned_user_id, subject) VALUES (?, ?, ?, '근거 상담')""",
                orgA, c, userId(db, AGENT));
        Map<String, Object> before = snapshot();

        for (String email : new String[]{OWNER, ADMIN, MANAGER, MARKETER, AGENT}) {
            Session session = as(email, orgA);
            state(session, c, "");
            // 발행 결과가 없는 먼 과거 날짜: 예전 조회는 이때 상점 주기 행을 계산·저장했음
            state(session, c, "?basisDate=" + today.minusDays(200));
            state(session, c, "?basisDate=" + today.minusDays(1));
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    Map<String, Object> snapshot() {
        Map<String, Object> counts = new HashMap<>();
        for (String table : new String[]{"job_runs", "job_attempts", "customer_state_runs", "customer_state_values", "customer_stage_transitions",
                "crm_state_active_runs", "crm_state_corrections", "crm_store_cycle_daily", "audit_events", "crm_flow_enrollments", "crm_message_attempts",
                "crm_tasks", "crm_recovery_entries"}) {
            counts.put(table, db.queryForObject("SELECT count(*) FROM " + table, Integer.class));
        }
        counts.put("active", db.queryForList("SELECT organization_id || ':' || basis_date || ':' || state_run_id || ':' || switched_at FROM crm_state_active_runs ORDER BY 1",
                String.class));
        counts.put("runs", db.queryForList("SELECT id || ':' || status || ':' || processed_count FROM job_runs ORDER BY id", String.class));
        return counts;
    }

    @Test
    void otherCompaniesSeeNothingAndEveryRoleGetsTheSameFieldsWithoutValue() {
        long a = customer(orgA);
        order(orgA, a, today.minusDays(15));
        long b = customer(orgB);
        order(orgB, b, today.minusDays(15));
        assertThat(publish().json().get("status").asText()).isEqualTo("SUCCEEDED");

        Session owner = as(OWNER, orgA);
        HttpProbe.Reply cross = owner.http().get("/api/console/customers/" + b + "/state");
        assertThat(cross.status()).isEqualTo(404);
        assertThat(cross.json().get("code").asText()).isEqualTo("CUSTOMER_NOT_FOUND");
        Session bOwner = as(B_OWNER, orgB);
        assertThat(bOwner.http().get("/api/console/customers/" + a + "/state").status()).isEqualTo(404);
        JsonNode bView = state(bOwner, b, "");
        assertThat(bView.get("publication").get("status").asText()).as("회사 A 실행이 회사 B 조회에 보이지 않음").isEqualTo("NOT_PUBLISHED");

        db.update("INSERT INTO conversations(organization_id, customer_id, assigned_user_id, subject) VALUES (?, ?, ?, '비밀 제목 문장')",
                orgA, a, userId(db, AGENT));
        Set<String> fields = null;
        for (String email : new String[]{OWNER, ADMIN, MANAGER, MARKETER, AGENT}) {
            HttpProbe.Reply reply = as(email, orgA).http().get("/api/console/customers/" + a + "/state");
            assertThat(reply.status()).as(email).isEqualTo(200);
            assertThat(reply.body()).as(email).doesNotContainIgnoringCase("amount").doesNotContainIgnoringCase("lifetime")
                    .doesNotContainIgnoringCase("vip").doesNotContainIgnoringCase("grade").doesNotContain("10000").doesNotContain("비밀 제목");
            Set<String> names = new HashSet<>();
            reply.json().fieldNames().forEachRemaining(names::add);
            if (fields == null) fields = names;
            assertThat(names).as(email).isEqualTo(fields);
        }
        assertThat(fields).containsExactlyInAnyOrder("customerId", "requestedBasisDate", "basisDate", "stage", "reasonCode", "cycleSource",
                "calculatedAt", "allowedFacts", "sourceOrders", "versions", "quarantinedFutureOrderCount", "publication");
        HttpProbe.Reply planner = as(PLANNER, orgA).http().get("/api/console/customers/" + a + "/state");
        assertThat(planner.status()).isEqualTo(403);
    }
}
