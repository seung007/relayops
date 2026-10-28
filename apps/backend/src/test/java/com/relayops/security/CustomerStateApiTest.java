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
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 고객 상태 조회(설계서 부록 B-8 "고객 상태 조회 첫 구현", 야간 위임 P1). f0 + crm 설정으로 띄워 서버 세션 신원으로 부른다.
 * 확인: 역할(PLANNER 403), 범위(다른 회사 404, AGENT 근거 고객만), 유효 주문(취소·환불 제외, 미래 주문 격리), 과거 기준일 재현, 칸 투영.
 * 상태는 발행된 활성 결과만 읽으므로(부록 B-8 "고객 상태 조회의 발행 결과 읽기") 값을 보는 시험은 먼저 오늘 정기 상태 실행이나 정정 실행으로 발행한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class CustomerStateApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        today = LocalDate.now(SEOUL);
        clearDailyRuns(db);
    }

    /** 오늘 정기 상태 실행(운영 관리자, 회사 A). 조회가 읽을 활성 결과를 만든다. */
    void publish() {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, ADMIN);
        HttpProbe.Reply run = http.settle(http.post("/api/console/crm/state-runs", Map.of(), CSRF_HEADER, token));
        assertThat(run.status()).as(run.body()).isEqualTo(200);
        assertThat(run.json().get("status").asText()).isEqualTo("SUCCEEDED");
    }

    long customer(long organizationId, String key) {
        return db.queryForObject("""
                INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id""",
                Long.class, organizationId, key + "-" + System.nanoTime());
    }

    long order(long organizationId, long customerId, ZonedDateTime orderedAt, String status) {
        return db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at)
                VALUES (?, ?, ?, ?, 10000, ?) RETURNING id""", Long.class, organizationId, customerId, "F0-" + System.nanoTime(), status,
                Timestamp.from(orderedAt.toInstant()));
    }

    ZonedDateTime daysAgo(long days) {
        return today.minusDays(days).atTime(12, 0).atZone(SEOUL);
    }

    HttpProbe as(String email, Long organizationId) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (organizationId != null) assertThat(select(http, token, Long.toString(organizationId)).status()).isEqualTo(200);
        return http;
    }

    HttpProbe.Reply state(HttpProbe http, long customerId, String query) {
        return http.get("/api/console/customers/" + customerId + "/state" + query);
    }

    @Test
    void ownerSeesStageFactsSourcesAndVersionsWithoutValueFields() {
        long c = customer(orgA, "active");
        long first = order(orgA, c, daysAgo(100), "PAID");
        long second = order(orgA, c, daysAgo(30), "PAID");
        long canceled = order(orgA, c, daysAgo(5), "CANCELED");
        long refunded = order(orgA, c, daysAgo(4), "PAID");
        db.update("INSERT INTO payments(order_id, organization_id, status, amount) VALUES (?, ?, 'REFUNDED', 10000)", refunded, orgA);
        long returned = order(orgA, c, daysAgo(3), "PAID");
        db.update("INSERT INTO order_returns(order_id, organization_id, received_at, refunded_at) VALUES (?, ?, now(), now())", returned, orgA);
        order(orgA, c, ZonedDateTime.now(SEOUL).plusDays(2), "PAID");
        publish();

        HttpProbe.Reply reply = state(as(OWNER, orgA), c, "");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        JsonNode body = reply.json();
        System.out.println("[P1-STATE] " + reply.body());
        assertThat(body.get("customerId").asText()).isEqualTo(Long.toString(c));
        // 상점 간격이 30개 미만 → s = 60(DEFAULT), H = 120. 개인 주기 70, 경과 30 → 활성.
        assertThat(body.get("stage").asText()).isEqualTo("ACTIVE");
        assertThat(body.get("reasonCode").asText()).isEqualTo("WITHIN_PERSONAL_CYCLE");
        assertThat(body.get("cycleSource").asText()).isEqualTo("DEFAULT");
        JsonNode facts = body.get("allowedFacts");
        assertThat(facts.get("orderCount").asInt()).as("취소·결제 환불·반품 환불·미래 주문 제외").isEqualTo(2);
        assertThat(facts.get("daysSinceLastPurchase").asLong()).isEqualTo(30);
        assertThat(facts.get("personalCycleDays").asInt()).isEqualTo(70);
        assertThat(facts.get("storeCycleDays").asInt()).isEqualTo(60);
        assertThat(facts.get("churnBoundaryDays").asInt()).isEqualTo(120);
        assertThat(body.get("quarantinedFutureOrderCount").asInt()).isEqualTo(1);
        assertThat(body.get("sourceOrders")).extracting(o -> o.get("orderId").asText())
                .containsExactly(Long.toString(first), Long.toString(second)).doesNotContain(Long.toString(canceled));
        assertThat(body.get("versions").get("calcVersion").asText()).isNotBlank();
        assertThat(body.get("versions").get("inputWatermark").isTextual()).isTrue();
        // 읽은 결과: 오늘 정기 실행(revision 0)의 발행 결과
        assertThat(body.get("basisDate").asText()).isEqualTo(today.toString());
        assertThat(body.get("versions").get("purpose").asText()).isEqualTo("SCHEDULED");
        assertThat(body.get("versions").get("revision").asInt()).isZero();
        assertThat(body.get("versions").get("inputKind").asText()).as("새 실행은 원천 사건 번호 경계").isEqualTo("EVENT_SEQ");
        assertThat(body.get("versions").get("inputEventSeq").asLong()).isEqualTo(db.queryForObject(
                "SELECT input_event_seq FROM customer_state_runs WHERE id = ?", Long.class, Long.parseLong(body.get("versions").get("stateRunId").asText())));
        assertThat(body.get("publication").get("status").asText()).isEqualTo("CURRENT");
        assertThat(body.get("publication").get("requestedRunStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.get("publication").get("resultHash").asText()).hasSize(64);
        assertThat(reply.body()).doesNotContainIgnoringCase("amount").doesNotContainIgnoringCase("lifetime")
                .doesNotContainIgnoringCase("vip").doesNotContainIgnoringCase("grade").doesNotContain("10000");

        // 상점 주기 행은 정기 실행이 기준일에 저장함(revision 0, 활성 1개)
        assertThat(db.queryForObject("SELECT count(*) FROM crm_store_cycle_daily WHERE organization_id=? AND cycle_date=? AND is_active",
                Integer.class, orgA, today)).isEqualTo(1);
    }

    @Test
    void aPastBasisDateReproducesTheStateFromOrdersUpToThatDay() {
        long c = customer(orgA, "past");
        order(orgA, c, daysAgo(100), "PAID");
        order(orgA, c, daysAgo(30), "PAID");
        publish();
        JsonNode before = state(as(MARKETER, orgA), c, "?basisDate=" + today.minusDays(31)).json();
        assertThat(before.get("publication").get("status").asText()).as("그 날짜 이하 발행 결과 없음, 조회 때 계산하지 않음").isEqualTo("NOT_PUBLISHED");
        assertThat(before.get("stage").isNull()).isTrue();

        // 과거 날짜는 정정 실행이 발행해야 읽힘(32일 범위라 운영 관리자 확인)
        HttpProbe admin = new HttpProbe(port);
        String token = signedIn(admin, ADMIN);
        HttpProbe.Reply correction = admin.settle(admin.post("/api/console/crm/state-corrections",
                Map.of("fromDate", today.minusDays(31).toString(), "reason", "과거 기준일 재현", "confirmLongRange", true), CSRF_HEADER, token));
        assertThat(correction.json().get("status").asText()).as(correction.body()).isEqualTo("SUCCEEDED");
        JsonNode past = state(as(MARKETER, orgA), c, "?basisDate=" + today.minusDays(31)).json();
        assertThat(past.get("stage").asText()).as("31일 전에는 1회 고객, 경과 69 ≤ max(90, 60)").isEqualTo("NEW");
        assertThat(past.get("allowedFacts").get("orderCount").asInt()).isEqualTo(1);
        assertThat(past.get("sourceOrders")).hasSize(1);
        assertThat(past.get("versions").get("purpose").asText()).isEqualTo("CORRECTION");
        assertThat(past.get("publication").get("status").asText()).isEqualTo("CURRENT");
        assertThat(past.get("publication").get("requestedRunStatus").asText()).as("그 날짜 정기 실행은 없음").isEqualTo("NOT_STARTED");

        HttpProbe.Reply future = state(as(MARKETER, orgA), c, "?basisDate=" + today.plusDays(1));
        assertThat(future.status()).isEqualTo(422);
        assertThat(future.json().get("code").asText()).isEqualTo("BASIS_DATE_IN_FUTURE");
        assertThat(state(as(MARKETER, orgA), c, "?basisDate=2026-13-01").status()).isEqualTo(400);
    }

    @Test
    void rolesAndScopesFollowPartThreeChapterOne() {
        long c = customer(orgA, "scope");
        order(orgA, c, daysAgo(10), "PAID");
        for (String email : new String[]{OWNER, ADMIN, MARKETER}) {
            assertThat(state(as(email, orgA), c, "").status()).as(email).isEqualTo(200);
        }
        assertThat(state(as(MANAGER, orgA), c, "").status()).as("CS 팀장").isEqualTo(200);

        HttpProbe.Reply planner = state(as(PLANNER, orgA), c, "");
        assertThat(planner.status()).isEqualTo(403);
        assertThat(planner.json().get("code").asText()).isEqualTo("ROLE_FORBIDDEN");

        // 상담 담당자: 담당 상담이 없으면 404, 담당자로 지정되면 200, 해제되면 다시 404
        HttpProbe agent = as(AGENT, orgA);
        assertThat(state(agent, c, "").status()).isEqualTo(404);
        long agentId = userId(db, AGENT);
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, assigned_user_id, subject) VALUES (?, ?, ?, '근거 상담') RETURNING id""",
                Long.class, orgA, c, agentId);
        assertThat(state(agent, c, "").status()).isEqualTo(200);
        db.update("UPDATE conversations SET assigned_user_id=NULL WHERE id=?", conversation);
        assertThat(state(agent, c, "").status()).isEqualTo(404);

        // 다른 회사 고객은 404(정보 없음), 그 회사 대표는 200
        long other = customer(orgB, "other");
        HttpProbe.Reply cross = state(as(OWNER, orgA), other, "");
        assertThat(cross.status()).isEqualTo(404);
        assertThat(cross.json().get("code").asText()).isEqualTo("CUSTOMER_NOT_FOUND");
        assertThat(state(as(B_OWNER, orgB), other, "").status()).isEqualTo(200);
        assertThat(state(as(OWNER, orgA), 99_999_999L, "").status()).isEqualTo(404);
    }

    @Test
    void sessionAndOrganizationAreRequiredAndHeadersAreIgnored() {
        long c = customer(orgA, "session");
        HttpProbe anonymous = new HttpProbe(port);
        HttpProbe.Reply noSession = anonymous.get("/api/console/customers/" + c + "/state", "X-Organization-Id", Long.toString(orgA),
                "X-Actor-Id", Long.toString(userId(db, OWNER)));
        assertThat(noSession.status()).isEqualTo(401);
        assertThat(noSession.json().get("code").asText()).isEqualTo("UNAUTHENTICATED");

        HttpProbe manager = as(MANAGER, null);
        HttpProbe.Reply notSelected = state(manager, c, "");
        assertThat(notSelected.status()).isEqualTo(403);
        assertThat(notSelected.json().get("code").asText()).isEqualTo("ORGANIZATION_NOT_SELECTED");

        // 회사 B(역할 AGENT)를 고른 팀장이 머리글로 회사 A를 주장해도 A 고객은 보이지 않음
        String token = csrf(manager);
        assertThat(select(manager, token, Long.toString(orgB)).status()).isEqualTo(200);
        assertThat(manager.get("/api/console/customers/" + c + "/state", "X-Organization-Id", Long.toString(orgA)).status()).isEqualTo(404);
    }

    @Test
    void meListsTheCapabilityOnlyForRolesThatMayUseIt() {
        assertThat(as(OWNER, orgA).get("/api/console/me").json().get("capabilities")).extracting(JsonNode::asText)
                .containsExactly("AB_EXPERIMENT_READ", "ASSIGNEE_CANDIDATES_READ", "CAUTION_READ", "COMPENSATION_LIMIT_SET", "COMPENSATION_READ", "CONVERSATION_READ", "CUSTOMER_PROFILE_READ", "CUSTOMER_RISK_READ",
                        "CUSTOMER_SEARCH", "CUSTOMER_STATE_READ", "CUSTOMER_TIMELINE_READ", "CYCLE_PROPOSAL_READ", "FLOW_ADJUSTMENT_READ", "FLOW_PERIOD_REPORT_READ", "FLOW_RESULTS_READ", "FLOW_STATE_READ", "IMPROVEMENT_DECISION_CONTEXT", "IMPROVEMENT_READ", "IMPROVEMENT_REPORT_READ", "ISSUE_READ",
                        "JOB_RUN_READ", "KPI_READ", "LINEAGE_READ", "MY_REQUESTS_READ", "POLICY_DECIDE", "POLICY_READ", "POLICY_WRITE", "PRODUCT_READ", "PROPOSAL_DECIDE", "RECOVERY_ENTRY_DETAIL_READ", "RECOVERY_ENTRY_READ", "RECOVERY_RESULTS_READ",
                        "STAGE_TRANSITIONS_READ", "STATE_CORRECTION_READ", "TASK_READ", "WORK_VIEW_READ");
        assertThat(as(PLANNER, orgA).get("/api/console/me").json().get("capabilities")).extracting(JsonNode::asText)
                .containsExactly("IMPROVEMENT_ACTION_WRITE", "IMPROVEMENT_DECISION_CONTEXT", "IMPROVEMENT_READ", "IMPROVEMENT_REPORT_READ", "ISSUE_READ", "LINEAGE_READ",
                        "MY_REQUESTS_READ", "PROPOSAL_REQUEST", "PROPOSAL_WRITE", "STAGE_TRANSITIONS_READ", "VOC_READ");
        assertThat(as(MANAGER, null).get("/api/console/me").json().get("capabilities")).as("회사 미선택").isEmpty();
    }

    @Test
    void otherBusinessPathsStayClosed() {
        HttpProbe owner = as(OWNER, orgA);
        HttpProbe.Reply closed = owner.get("/api/console/customers");
        assertThat(closed.status()).isEqualTo(403);
        assertThat(closed.json().get("code").asText()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(owner.get("/api/console/conversations").status()).isEqualTo(403);
        assertThat(owner.post("/api/console/customers/1/state", null).status()).as("열린 것은 GET뿐").isIn(403);
    }

    @Test
    void contactOnlyCustomersAreNotPutInTheStageTable() {
        long c = customer(orgA, "contact");
        long run = db.queryForObject("""
                INSERT INTO cdp_ingestion_runs(organization_id, source_system, batch_key, requested_by, status)
                VALUES (?, 'INTERACTION', ?, ?, 'COMPLETED') RETURNING id""", Long.class, orgA, "contact-batch-" + c, userId(db, ADMIN));
        long record = db.queryForObject("""
                INSERT INTO source_customer_records(organization_id, source_system, source_customer_id, record_kind, hash_key_version, ingestion_run_id)
                VALUES (?, 'INTERACTION', ?, 'CONTACT', 'v1', ?) RETURNING id""", Long.class, orgA, "contact-" + c, run);
        db.update("INSERT INTO identity_links(organization_id, record_id, customer_id, link_rule) VALUES (?, ?, ?, 'NEW_PROFILE')", orgA, record, c);
        long member = customer(orgA, "member-no-order");
        publish();
        JsonNode body = state(as(OWNER, orgA), c, "").json();
        assertThat(body.get("stage").isNull()).isTrue();
        assertThat(body.get("reasonCode").asText()).isEqualTo("CONTACT_NOT_IDENTIFIED");

        assertThat(state(as(OWNER, orgA), member, "").json().get("stage").asText()).isEqualTo("SIGNED_UP_ONLY");
    }

    @Test
    void theTimelinePagesThroughProjectedEventsWithoutAmountsOrText() {
        long c = customer(orgA, "timeline");
        long first = order(orgA, c, daysAgo(40), "PAID");
        long canceled = order(orgA, c, daysAgo(20), "CANCELED");
        db.update("UPDATE orders SET canceled_at = ? WHERE id = ?", Timestamp.from(daysAgo(19).toInstant()), canceled);
        db.update("INSERT INTO order_returns(order_id, organization_id, requested_at, received_at, refunded_at) VALUES (?, ?, ?, ?, ?)",
                first, orgA, Timestamp.from(daysAgo(10).toInstant()), Timestamp.from(daysAgo(9).toInstant()), Timestamp.from(daysAgo(8).toInstant()));
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, created_at) VALUES (?, ?, '비밀 제목 문장', ?) RETURNING id""",
                Long.class, orgA, c, Timestamp.from(daysAgo(7).toInstant()));
        db.update("""
                INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
                VALUES (?, ?, 'IN_PROGRESS', 'RESOLVED', '사유 원문 문장', 'SYSTEM', ?)""", orgA, conversation, Timestamp.from(daysAgo(6).toInstant()));
        db.update("""
                INSERT INTO customer_satisfaction_responses(organization_id, conversation_id, customer_id, score, comment, submitted_at)
                VALUES (?, ?, ?, 2, '의견 원문 문장', ?)""", orgA, conversation, c, Timestamp.from(daysAgo(5).toInstant()));

        HttpProbe owner = as(OWNER, orgA);
        HttpProbe.Reply all = owner.get("/api/console/customers/" + c + "/timeline");
        assertThat(all.status()).as(all.body()).isEqualTo(200);
        System.out.println("[P1-TIMELINE] " + all.body());
        assertThat(all.json().get("items")).extracting(item -> item.get("type").asText()).containsExactly(
                "SATISFACTION_SUBMITTED", "CONVERSATION_STATUS_CHANGED", "RETURN_REFUNDED", "RETURN_REQUESTED", "ORDER_CANCELED",
                "ORDER_PLACED", "ORDER_PLACED");
        assertThat(all.json().get("items").get(0).get("score").asInt()).isEqualTo(2);
        assertThat(all.json().get("items").get(6).get("validOrder").asBoolean()).as("반품 환불된 첫 주문").isFalse();
        assertThat(all.json().get("nextCursor").isNull()).isTrue();
        assertThat(all.body()).doesNotContain("비밀 제목").doesNotContain("사유 원문").doesNotContain("의견 원문")
                .doesNotContainIgnoringCase("amount").doesNotContain("10000");

        // 3건씩 넘기면 같은 순서로 끝까지 이어짐
        List<String> paged = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 5; page++) {
            HttpProbe.Reply reply = owner.get("/api/console/customers/" + c + "/timeline?limit=3" + (cursor == null ? "" : "&cursor=" + cursor));
            reply.json().get("items").forEach(item -> paged.add(item.get("type").asText()));
            if (reply.json().get("nextCursor").isNull()) break;
            cursor = reply.json().get("nextCursor").asText();
        }
        assertThat(paged).hasSize(7);

        // 종류 거르기, 마케터에게는 만족도 점수 없음
        JsonNode orders = owner.get("/api/console/customers/" + c + "/timeline?eventTypes=ORDER_PLACED").json();
        assertThat(orders.get("items")).hasSize(2);
        JsonNode marketer = as(MARKETER, orgA).get("/api/console/customers/" + c + "/timeline?eventTypes=SATISFACTION_SUBMITTED").json();
        assertThat(marketer.get("items").get(0).has("score")).isFalse();

        assertThat(owner.get("/api/console/customers/" + c + "/timeline?eventTypes=NOPE").status()).isEqualTo(400);
        assertThat(owner.get("/api/console/customers/" + c + "/timeline?cursor=bm9wZQ").status()).isEqualTo(400);
        assertThat(owner.get("/api/console/customers/" + c + "/timeline?limit=101").status()).isEqualTo(400);
        assertThat(as(PLANNER, orgA).get("/api/console/customers/" + c + "/timeline").status()).isEqualTo(403);
        assertThat(as(OWNER, orgA).get("/api/console/customers/" + customer(orgB, "x") + "/timeline").status()).isEqualTo(404);
    }
}
