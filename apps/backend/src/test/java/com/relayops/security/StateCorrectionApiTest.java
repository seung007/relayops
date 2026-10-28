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
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 과거 날짜 정정 실행(부록 B-8 "과거 날짜 정정 실행 첫 구현", 설계서 2부 6장). 늦게 온 주문으로 과거 날짜를 정정하면 날짜순 새 run·단계 이동·
 * 상점 주기 새 판·활성 결과 교체가 생기고 옛 run은 남으며, 흐름 진입·발송·작업·회복 진입은 0건이다. 실패 재개·기간 확인·권한.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class StateCorrectionApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String PATH = "/api/console/crm/state-corrections";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = LocalDate.now(SEOUL);
        db.update("UPDATE crm_state_corrections SET status = 'SUCCEEDED' WHERE status <> 'SUCCEEDED'");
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

    HttpProbe.Reply start(Session session, Map<String, Object> body) {
        return session.http().settle(session.http().post(PATH, body, CSRF_HEADER, session.token()));
    }

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "corr-" + System.nanoTime());
    }

    void order(long customer, LocalDate day) {
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, ?)",
                orgA, customer, "COR-" + System.nanoTime(), Timestamp.from(day.atTime(12, 0).atZone(SEOUL).toInstant()));
    }

    Map<String, Integer> actionCounts() {
        return Map.of(
                "enrollments", db.queryForObject("SELECT count(*) FROM crm_flow_enrollments", Integer.class),
                "messages", db.queryForObject("SELECT count(*) FROM crm_message_attempts", Integer.class),
                "tasks", db.queryForObject("SELECT count(*) FROM crm_tasks", Integer.class),
                "recoveryEntries", db.queryForObject("SELECT count(*) FROM crm_recovery_entries", Integer.class),
                "compensations", db.queryForObject("SELECT count(*) FROM crm_compensation_requests", Integer.class));
    }

    Map<String, Object> value(long customer, LocalDate day) {
        return db.queryForMap("""
                SELECT v.stage, v.order_count, r.revision FROM crm_state_active_runs a JOIN customer_state_runs r ON r.id = a.state_run_id
                JOIN customer_state_values v ON v.state_run_id = r.id AND v.customer_id = ? WHERE a.organization_id = ? AND a.basis_date = ?""",
                customer, orgA, Date.valueOf(day));
    }

    @Test
    void aLateOrderIsCorrectedDateByDateWithoutAnyAction() {
        long c = customer();
        order(c, today.minusDays(40));
        Map<String, Integer> before = actionCounts();

        Session admin = as(ADMIN);
        order(c, today.minusDays(3)); // 늦게 들어온 3일 전 주문
        HttpProbe.Reply first = start(admin, Map.of("fromDate", today.minusDays(5).toString(), "reason", "늦게 들어온 주문 반영"));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        System.out.println("[P1-CORRECTION] " + first.body());
        JsonNode batch = first.json();
        assertThat(batch.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(batch.get("datesDone").asInt()).isEqualTo(6);
        int revision = batch.get("revision").asInt();

        assertThat(value(c, today.minusDays(4)).get("order_count")).isEqualTo(1);
        assertThat(value(c, today.minusDays(3)).get("order_count")).as("기준일 당일 주문부터 반영").isEqualTo(2);
        assertThat(value(c, today).get("revision")).isEqualTo(revision);
        List<Map<String, Object>> moves = db.queryForList("""
                SELECT t.basis_date, t.previous_stage, t.next_stage FROM customer_stage_transitions t WHERE t.customer_id = ? ORDER BY t.basis_date""", c);
        System.out.println("[P1-TRANSITIONS] " + moves);
        assertThat(moves.get(0).get("previous_stage")).as("첫 등록은 이전 단계 없음").isNull();
        assertThat(moves).as("실제 변경만 저장").hasSizeLessThanOrEqualTo(3);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_store_cycle_daily WHERE organization_id = ? AND revision = ? AND is_active", Integer.class,
                orgA, revision)).isEqualTo(6);
        assertThat(actionCounts()).as("정정은 진입·발송·작업·회복 진입·보상을 만들지 않음").isEqualTo(before);

        HttpProbe.Reply second = start(admin, Map.of("fromDate", today.minusDays(1).toString(), "reason", "다시 정정"));
        assertThat(second.json().get("revision").asInt()).isEqualTo(revision + 1);
        assertThat(value(c, today).get("revision")).as("활성 결과는 새 판").isEqualTo(revision + 1);
        assertThat(value(c, today.minusDays(2)).get("revision")).as("범위 밖 날짜는 그대로").isEqualTo(revision);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE organization_id = ? AND basis_date = ?", Integer.class, orgA,
                Date.valueOf(today))).as("옛 run은 남음").isGreaterThanOrEqualTo(2);
    }

    @Test
    void aFailedDateResumesWithTheSameRunAndFinishedDatesAreSkipped() {
        customer();
        LocalDate failing = today.minusDays(1);
        // 시험에서만: 이 기준일의 상태 값을 쓰려 하면 실패하는 트리거로 실제 중간 실패를 만든다(그 날짜 트랜잭션은 되돌려짐).
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_state_value() RETURNS trigger AS $$
                BEGIN
                  IF (SELECT basis_date FROM customer_state_runs WHERE id = NEW.state_run_id) = DATE '%s' THEN RAISE EXCEPTION 'test failure'; END IF;
                  RETURN NEW;
                END; $$ LANGUAGE plpgsql""".formatted(failing));
        db.execute("CREATE TRIGGER test_fail_state_value BEFORE INSERT ON customer_state_values FOR EACH ROW EXECUTE FUNCTION test_fail_state_value()");
        Session admin = as(ADMIN);
        JsonNode batch;
        try {
            batch = start(admin, Map.of("fromDate", today.minusDays(2).toString(), "reason", "재개 시험")).json();
        } finally {
            db.execute("DROP TRIGGER test_fail_state_value ON customer_state_values");
        }
        assertThat(batch.get("status").asText()).isEqualTo("FAILED");
        assertThat(batch.get("failedDate").asText()).isEqualTo(failing.toString());
        assertThat(batch.get("datesDone").asInt()).as("앞 날짜만 끝남").isEqualTo(1);
        int revision = batch.get("revision").asInt();
        long failedRun = db.queryForObject("""
                SELECT id FROM job_runs WHERE organization_id = ? AND job_key = 'crm.customer-state' AND purpose = 'CORRECTION' AND revision = ? AND basis_date = ?""",
                Long.class, orgA, revision, Date.valueOf(failing));
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE job_run_id = ?", Integer.class, failedRun)).as("실패한 날짜는 결과 없음").isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM crm_store_cycle_daily WHERE organization_id = ? AND cycle_date = ? AND revision = ?", Integer.class,
                orgA, Date.valueOf(failing), revision)).as("상점 주기 새 판도 되돌려짐").isZero();
        long firstDateRun = db.queryForObject("""
                SELECT id FROM job_runs WHERE organization_id = ? AND job_key = 'crm.customer-state' AND purpose = 'CORRECTION' AND revision = ? AND basis_date = ?""",
                Long.class, orgA, revision, Date.valueOf(today.minusDays(2)));

        HttpProbe.Reply resumed = admin.http().settle(admin.http().post(PATH + "/" + batch.get("id").asText() + "/resume", Map.of(), CSRF_HEADER, admin.token()));
        assertThat(resumed.status()).as(resumed.body()).isEqualTo(200);
        assertThat(resumed.json().get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(resumed.json().get("datesDone").asInt()).isEqualTo(3);
        assertThat(db.queryForObject("SELECT max(attempt_no) FROM job_attempts WHERE job_run_id = ?", Integer.class, failedRun)).as("같은 run의 새 시도").isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts WHERE job_run_id = ?", Integer.class, firstDateRun)).as("끝난 날짜는 건너뜀").isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_state_runs WHERE job_run_id = ?", Integer.class, failedRun)).isEqualTo(1);
    }

    @Test
    void longRangesNeedConfirmationAndOnlyAdminRuns() {
        Session admin = as(ADMIN);
        HttpProbe.Reply longRange = start(admin, Map.of("fromDate", today.minusDays(31).toString(), "reason", "긴 정정"));
        assertThat(longRange.status()).isEqualTo(409);
        assertThat(longRange.json().get("code").asText()).isEqualTo("RANGE_CONFIRMATION_REQUIRED");
        assertThat(start(admin, Map.of("fromDate", today.plusDays(1).toString(), "reason", "미래")).status()).isEqualTo(400);
        assertThat(start(admin, Map.of("fromDate", today.toString())).status()).as("사유 없음").isEqualTo(400);
        assertThat(start(as(MANAGER), Map.of("fromDate", today.toString(), "reason", "x")).status()).isEqualTo(403);
        Session owner = as(OWNER);
        assertThat(start(owner, Map.of("fromDate", today.toString(), "reason", "x")).status()).isEqualTo(403);
        String id = start(admin, Map.of("fromDate", today.toString(), "reason", "오늘만")).json().get("id").asText();
        assertThat(owner.http().get(PATH + "/" + id).json().get("status").asText()).isEqualTo("SUCCEEDED");
    }
}
