package com.relayops.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.jobs.DailyCustomerRuns;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import java.time.ZonedDateTime;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 흐름 평가 하루 실행(부록 B-8 "흐름 평가 하루 실행 첫 구현"). 하루 실행이 고객 한 명 평가와 같은 진입을 만들고, 같은 날 두 번 돌지 않으며,
 * 꺼진 흐름은 새 고객을 후보로 삼지 않고, 권한은 ADMIN·MARKETER.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowEvaluationRunApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String PATH = "/api/console/crm/flow-evaluation-runs";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired com.relayops.crm.flow.ConsumableFlowService flows;
    long orgA;
    long marketer;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        clearDailyRuns(db);
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        marketer = userId(db, MARKETER);
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        return new Session(http, signedIn(http, email));
    }

    HttpProbe.Reply run(Session session) {
        return session.http().settle(session.http().post(PATH, Map.of(), CSRF_HEADER, session.token()));
    }

    void flow(boolean enabled) {
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at) VALUES (?, 'CONSUMABLE_REORDER_V1', ?, now() - interval '60 days')
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = EXCLUDED.enabled, activated_at = EXCLUDED.activated_at, emergency_paused = FALSE""",
                orgA, enabled);
    }

    /** 주기 30일 상품을 산 동의 고객. 1단계 예정(구매일 + 27일 10:00)이 지금 기준 48시간 창 안에 들게 구매일을 고른다. */
    long dueCustomer() {
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "RUN-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                orgA, product, marketer);
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "flow-run-" + System.nanoTime());
        ZonedDateTime now = ZonedDateTime.now(SEOUL);
        LocalDate base = now.toLocalDate().minusDays(now.getHour() < 10 ? 28 : 27);
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", orgA, customer, "consent-run-" + customer,
                Timestamp.from(base.minusDays(30).atTime(9, 0).atZone(SEOUL).toInstant()));
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, orgA, customer, "ORD-RUN-" + System.nanoTime(), Timestamp.from(base.atTime(12, 0).atZone(SEOUL).toInstant()));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                orgA, order, product);
        return customer;
    }

    /** 오늘 정기 상태 실행(운영 관리자). 흐름 진입은 이것이 성공한 뒤에만 시작한다. */
    void stateRun() {
        Session admin = as(ADMIN);
        HttpProbe.Reply state = admin.http().settle(admin.http().post("/api/console/crm/state-runs", Map.of(), CSRF_HEADER, admin.token()));
        assertThat(state.status()).as(state.body()).isEqualTo(200);
        assertThat(state.json().get("status").asText()).isEqualTo("SUCCEEDED");
    }

    int enrollments(long customer) {
        return db.queryForObject("SELECT count(*) FROM crm_flow_enrollments WHERE customer_id = ?", Integer.class, customer);
    }

    @Test
    void aDailyRunEnrollsDueCustomersOnceAndTheSameDayIsSkipped() {
        flow(true);
        long c = dueCustomer();
        HttpProbe.Reply blocked = run(as(MARKETER));
        assertThat(blocked.status()).as("오늘 상태 실행 전").isEqualTo(409);
        assertThat(blocked.json().get("code").asText()).isEqualTo("STATE_RUN_NOT_READY");
        Session marketer = as(MARKETER);
        assertThat(marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(c)), CSRF_HEADER, marketer.token())
                .status()).as("고객 한 명 평가도 같은 순서").isEqualTo(409);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).as("흐름 실행 행도 만들지 않음").isZero();
        assertThat(enrollments(c)).isZero();
        stateRun();
        // 관측(R5): 실행마다 시작·끝 한 줄 로그가 실행 번호(MDC runId)와 함께 남아 로그 검색으로 실행 하나를 찾을 수 있다
        ListAppender<ILoggingEvent> runLog = new ListAppender<>();
        runLog.start();
        ((Logger) LoggerFactory.getLogger(DailyCustomerRuns.class)).addAppender(runLog);
        HttpProbe.Reply first = run(as(MARKETER));
        ((Logger) LoggerFactory.getLogger(DailyCustomerRuns.class)).detachAppender(runLog);
        String runId = first.json().get("runId").asText();
        assertThat(runLog.list).filteredOn(e -> e.getFormattedMessage().startsWith("daily_run_"))
                .extracting(e -> e.getMDCPropertyMap().get("runId") + " " + e.getFormattedMessage().split(" ")[0])
                .containsExactly(runId + " daily_run_start", runId + " daily_run_end");
        assertThat(runLog.list.get(runLog.list.size() - 1).getFormattedMessage()).contains("result=SUCCEEDED");
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        System.out.println("[P3-RUN] " + first.body());
        JsonNode body = first.json();
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.get("processedCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(enrollments(c)).as("고객 한 명 평가와 같은 진입").isEqualTo(1);

        JsonNode second = run(as(ADMIN)).json();
        assertThat(second.get("skipped").asBoolean()).isTrue();
        assertThat(enrollments(c)).isEqualTo(1);
        assertThat(db.queryForList("SELECT job_key FROM job_runs ORDER BY id", String.class))
                .containsExactly("crm.customer-state", "crm.flow-evaluation.CONSUMABLE_REORDER_V1");
    }

    /** 진입 근거(부록 B-8 "흐름 진입 선정 근거 기록"): 허용한 정기 상태 실행·기준 시각·입력 범위·품목·주기 판·이유. 정정은 진입·근거·발송을 바꾸지 않음. */
    @Test
    void anEnrollmentRecordsWhatAllowedAndChoseItAndACorrectionLeavesItAlone() throws Exception {
        flow(true);
        long c = dueCustomer();
        long single = dueCustomer();
        stateRun();
        assertThat(run(as(MARKETER)).json().get("status").asText()).isEqualTo("SUCCEEDED");
        long stateJob = db.queryForObject("SELECT id FROM job_runs WHERE job_key = 'crm.customer-state' AND purpose = 'SCHEDULED'", Long.class);
        long flowJob = db.queryForObject("SELECT id FROM job_runs WHERE job_key = 'crm.flow-evaluation.CONSUMABLE_REORDER_V1'", Long.class);
        Map<String, Object> e = db.queryForMap("""
                SELECT id, base_order_id, base_line_id, product_id, product_cycle_version, enrolled_at, input_snapshot::text AS snapshot,
                       decision_reasons::text AS reasons FROM crm_flow_enrollments WHERE customer_id = ?""", c);
        System.out.println("[FLOW-SNAPSHOT] " + e.get("snapshot") + " reasons=" + e.get("reasons"));
        JsonNode snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree((String) e.get("snapshot"));
        assertThat(snapshot.get("stateGate").get("jobRunId").asLong()).as("진입을 허용한 정기 상태 실행").isEqualTo(stateJob);
        assertThat(java.time.Instant.parse(snapshot.get("stateGate").get("finishedAt").asText()))
                .as("상태 실행이 진입보다 먼저 끝남").isBefore(((Timestamp) e.get("enrolled_at")).toInstant());
        assertThat(snapshot.get("flowJobRunId").asLong()).isEqualTo(flowJob);
        Map<String, Object> flowRun = db.queryForMap("SELECT basis_date, as_of_at, input_watermark, input_event_seq FROM job_runs WHERE id = ?", flowJob);
        assertThat(java.time.Instant.parse(snapshot.get("evaluatedAt").asText())).as("선정 기준 시각 = 흐름 실행 행의 as_of_at")
                .isEqualTo(((Timestamp) flowRun.get("as_of_at")).toInstant());
        assertThat(snapshot.get("basisDate").asText()).isEqualTo(flowRun.get("basis_date").toString());
        JsonNode boundary = snapshot.get("inputBoundary");
        assertThat(boundary.get("source").asText()).isEqualTo("JOB_RUN");
        assertThat(boundary.get("kind").asText()).isEqualTo("EVENT_SEQ");
        assertThat(boundary.get("committedInputSeq").asLong()).as("선정 쿼리가 쓴 사건 번호 경계 = 실행 행의 input_event_seq")
                .isEqualTo(((Number) flowRun.get("input_event_seq")).longValue());
        assertThat(boundary.get("orderIdWatermarkReference").asLong()).as("주문 ID 상한은 참고값으로 따로")
                .isEqualTo(((Number) flowRun.get("input_watermark")).longValue());
        assertThat(snapshot.has("maxOrderIdAtWrite")).as("참고값은 경계와 따로").isTrue();
        JsonNode chosen = snapshot.get("chosen");
        assertThat(chosen.get("lineId").asLong()).isEqualTo(((Number) e.get("base_line_id")).longValue());
        assertThat(chosen.get("orderId").asLong()).isEqualTo(((Number) e.get("base_order_id")).longValue());
        assertThat(chosen.get("productCycleVersion").asInt()).isEqualTo(((Number) e.get("product_cycle_version")).intValue());
        assertThat(snapshot.get("dueCandidates")).hasSize(1);
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree((String) e.get("reasons"))).extracting(JsonNode::asText)
                .containsExactly("STEP1_DUE_WITHIN_48H", "NO_ACTIVE_PROMOTION", "CONSENT_GRANTED", "NO_CAUTION_FLAG", "NOT_IN_RECOVERY", "EARLIEST_DUE_PRODUCT");

        // 하루 실행이 이미 진입시킨 두 번째 고객의 근거도 같은 실행. 고객 한 명 평가로 새로 진입하는 경우는 흐름 실행 번호가 없음
        db.update("DELETE FROM crm_message_attempts WHERE customer_id = ?", single);
        db.update("DELETE FROM crm_flow_enrollments WHERE customer_id = ?", single);
        Session marketer = as(MARKETER);
        HttpProbe.Reply one = marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(single)), CSRF_HEADER,
                marketer.token());
        assertThat(one.status()).as(one.body()).isEqualTo(200);
        JsonNode singleSnapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(db.queryForObject(
                "SELECT input_snapshot::text FROM crm_flow_enrollments WHERE customer_id = ?", String.class, single));
        assertThat(singleSnapshot.get("flowJobRunId").isNull()).isTrue();
        assertThat(singleSnapshot.get("inputBoundary").get("source").asText()).isEqualTo("EVALUATION");
        assertThat(singleSnapshot.get("stateGate").get("jobRunId").asLong()).isEqualTo(stateJob);

        // 과거 날짜 정정: 진입·근거·발송 시도는 그대로
        String before = db.queryForObject("SELECT string_agg(id || ':' || status || ':' || input_snapshot::text, '|' ORDER BY id) FROM crm_flow_enrollments",
                String.class);
        int attempts = db.queryForObject("SELECT count(*) FROM crm_message_attempts", Integer.class);
        Session admin = as(ADMIN);
        HttpProbe.Reply correction = admin.http().settle(admin.http().post("/api/console/crm/state-corrections",
                Map.of("fromDate", LocalDate.now(SEOUL).minusDays(2).toString(), "reason", "늦게 온 주문 반영"), CSRF_HEADER, admin.token()));
        assertThat(correction.json().get("status").asText()).as(correction.body()).isEqualTo("SUCCEEDED");
        assertThat(db.queryForObject("SELECT string_agg(id || ':' || status || ':' || input_snapshot::text, '|' ORDER BY id) FROM crm_flow_enrollments",
                String.class)).isEqualTo(before);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_message_attempts", Integer.class)).isEqualTo(attempts);
    }

    /**
     * 입력 고정의 실제 범위(부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정): 실패 뒤 재개는 같은 실행 행의 기준 시각·주문 경계로 고르고,
     * 경계 뒤에 커밋된 주문은 그 실행에서 쓰지 않음. 경계 뒤 취소는 고정 입력에는 들어오지 않지만 진입 직전 최신 검사가 막음(BASE_LINE_NO_LONGER_VALID).
     * 진입 뒤 취소는 근거를 고치지 않고 다음 평가의 최신 검사가 멈춤.
     */
    @Test
    void aResumedRunSelectsWithTheOriginalBoundaryAndOnlyKnownCancellationsAreApplied() throws Exception {
        flow(true);
        long failing = dueCustomer();
        long canceledLater = dueCustomer();
        long lateBuyer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "late-" + System.nanoTime());
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, now() - interval '90 days', 'fake-evidence', TRUE)""", orgA, lateBuyer,
                "consent-late-" + lateBuyer);
        stateRun();
        // 시험에서만: 이 고객의 진입을 쓰려 하면 실패 → 같은 실행이 이 고객에서 FAILED
        db.execute("""
                CREATE OR REPLACE FUNCTION test_fail_flow_entry() RETURNS trigger AS $$
                BEGIN IF NEW.customer_id = %d THEN RAISE EXCEPTION 'test failure'; END IF; RETURN NEW; END; $$ LANGUAGE plpgsql""".formatted(failing));
        db.execute("CREATE TRIGGER test_fail_flow_entry BEFORE INSERT ON crm_flow_enrollments FOR EACH ROW EXECUTE FUNCTION test_fail_flow_entry()");
        JsonNode failed;
        try {
            failed = run(as(MARKETER)).json();
        } finally {
            db.execute("DROP TRIGGER test_fail_flow_entry ON crm_flow_enrollments");
        }
        assertThat(failed.get("status").asText()).isEqualTo("FAILED");
        Map<String, Object> flowRun = db.queryForMap("""
                SELECT id, basis_date, as_of_at, input_watermark, input_event_seq FROM job_runs WHERE job_key = 'crm.flow-evaluation.CONSUMABLE_REORDER_V1'""");
        long boundary = ((Number) flowRun.get("input_event_seq")).longValue();

        // 실패와 재개 사이: 경계 뒤 새 주문(늦게 들어온 구매), 아직 평가 안 된 고객의 기존 주문 취소
        long lateOrder = lateDuePurchase(lateBuyer);
        assertThat(db.queryForObject("SELECT min(input_seq) FROM crm_source_events WHERE source_type = 'ORDER' AND order_id = ?", Long.class, lateOrder))
                .as("늦은 주문의 사건 번호는 경계 뒤").isGreaterThan(boundary);
        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE customer_id = ?", canceledLater);

        java.time.Instant beforeResume = java.time.Instant.now();
        JsonNode resumed = run(as(MARKETER)).json();
        assertThat(resumed.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(resumed.get("attemptNo").asInt()).isEqualTo(2);
        assertThat(Long.parseLong(resumed.get("runId").asText())).isEqualTo(((Number) flowRun.get("id")).longValue());

        JsonNode snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(db.queryForObject(
                "SELECT input_snapshot::text FROM crm_flow_enrollments WHERE customer_id = ?", String.class, failing));
        assertThat(java.time.Instant.parse(snapshot.get("evaluatedAt").asText())).as("재개해도 처음 실행 행의 기준 시각")
                .isEqualTo(((Timestamp) flowRun.get("as_of_at")).toInstant()).isBefore(beforeResume);
        assertThat(snapshot.get("basisDate").asText()).isEqualTo(flowRun.get("basis_date").toString());
        assertThat(snapshot.get("stateGate").get("basisDate").asText()).isEqualTo(flowRun.get("basis_date").toString());
        assertThat(snapshot.get("inputBoundary").get("committedInputSeq").asLong()).as("재개해도 같은 사건 번호 경계").isEqualTo(boundary);
        assertThat(snapshot.get("maxOrderIdAtWrite").asLong()).as("참고값은 경계 뒤 주문까지 봄").isGreaterThanOrEqualTo(lateOrder);
        assertThat(enrollments(lateBuyer)).as("경계 뒤 주문은 이 실행에서 쓰지 않음").isZero();
        assertThat(enrollments(canceledLater)).as("경계 뒤 취소는 고정 입력에 없지만 진입 직전 최신 검사가 막음").isZero();
        assertThat(flows.eventLines(orgA, canceledLater, ((Timestamp) flowRun.get("as_of_at")).toInstant(), boundary).lines())
                .as("같은 경계로 다시 계산하면 취소 전 입력(원래 후보)이 나옴").hasSize(1);

        // 경계 뒤 주문은 다음 평가(고객 한 명 평가는 그 순간 경계)에서 쓰임
        Session marketer = as(MARKETER);
        assertThat(marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(lateBuyer)), CSRF_HEADER,
                marketer.token()).status()).isEqualTo(200);
        assertThat(enrollments(lateBuyer)).isEqualTo(1);

        // 진입 뒤 기준 주문 취소: 근거는 그대로, 다음 평가의 최신 검사가 멈춤
        String evidence = db.queryForObject("SELECT input_snapshot::text || decision_reasons::text FROM crm_flow_enrollments WHERE customer_id = ?",
                String.class, failing);
        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE customer_id = ?", failing);
        assertThat(marketer.http().post("/api/console/crm/flow-evaluations", Map.of("customerId", Long.toString(failing)), CSRF_HEADER,
                marketer.token()).status()).isEqualTo(200);
        Map<String, Object> stopped = db.queryForMap("""
                SELECT status, stop_reason, input_snapshot::text || decision_reasons::text AS evidence FROM crm_flow_enrollments WHERE customer_id = ?""", failing);
        assertThat(stopped.get("status")).isEqualTo("STOPPED");
        assertThat(stopped.get("stop_reason")).isEqualTo("RETURN");
        assertThat(stopped.get("evidence")).as("선정 근거는 고치지 않음").isEqualTo(evidence);
    }

    /** dueCustomer와 같은 날짜로 구매를 넣되 지금 커밋한다(실행 경계 뒤 주문 ID). */
    long lateDuePurchase(long customer) {
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "LATE-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                orgA, product, marketer);
        ZonedDateTime now = ZonedDateTime.now(SEOUL);
        LocalDate base = now.toLocalDate().minusDays(now.getHour() < 10 ? 28 : 27);
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, orgA, customer, "ORD-LATE-" + System.nanoTime(), Timestamp.from(base.atTime(12, 0).atZone(SEOUL).toInstant()));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                orgA, order, product);
        return order;
    }

    @Test
    void aDisabledFlowTakesNoNewCustomers() {
        flow(false);
        long c = dueCustomer();
        stateRun();
        JsonNode body = run(as(MARKETER)).json();
        assertThat(body.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(enrollments(c)).isZero();
        flow(true);
    }

    @Test
    void onlyFlowEvaluatorRolesMayRun() {
        assertThat(run(as(AGENT)).status()).isEqualTo(403);
        assertThat(run(as(OWNER)).status()).isEqualTo(403);
        assertThat(run(as(PLANNER)).status()).isEqualTo(403);
        assertThat(db.queryForObject("SELECT count(*) FROM job_runs", Integer.class)).isZero();
    }
}
