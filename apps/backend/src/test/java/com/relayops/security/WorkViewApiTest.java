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
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 고정 업무 보기 3개(설계서 부록 B-3). 조건·정렬·키셋 다음 쪽, 담당자는 자기 담당만, 다른 회사·그림자 예측·해제된 표시는 들어오지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class WorkViewApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;
    long agent;
    long manager;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
        agent = userId(db, AGENT);
        manager = userId(db, MANAGER);
    }

    HttpProbe as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
        return http;
    }

    long customer(long org) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "view-" + System.nanoTime());
    }

    long conversation(long org, long customer, Long assignee, String status) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, assigned_user_id, resolution_outcome) VALUES (?, ?, '합성', ?, ?, ?) RETURNING id""",
                Long.class, org, customer, status, assignee, "CLOSED".equals(status) ? "CONFIRMED_RESOLVED" : null);
    }

    void confirmType(long org, long conversation, String type) {
        db.update("""
                INSERT INTO ml_type_decisions(organization_id, conversation_id, source_revision, decided_type, decision, decided_by)
                VALUES (?, ?, 1, ?, 'MANUAL', ?)""", org, conversation, type, manager);
    }

    /** 미결정 취소 승인 + 환급 기한(Java가 계산해 저장하는 칸)을 직접 넣는다. */
    long pendingApproval(long org, long customer, long conversation, LocalDate due, Instant expires, long amount) {
        long order = db.queryForObject("INSERT INTO orders(organization_id, customer_id, order_number, status, amount) VALUES (?, ?, ?, 'PAID', ?) RETURNING id",
                Long.class, org, customer, "WV-" + System.nanoTime(), amount);
        Long policy = db.queryForList("SELECT id FROM policy_versions WHERE organization_id = ? ORDER BY id LIMIT 1", Long.class, org).stream().findFirst()
                .orElseGet(() -> {
                    long doc = db.queryForObject("INSERT INTO policy_documents(organization_id, title) VALUES (?, '취소') RETURNING id", Long.class, org);
                    return db.queryForObject("""
                            INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, allows_cancellation, body)
                            VALUES (?, ?, 1, 'APPROVED', now() - interval '1 day', TRUE, '출고 전 취소') RETURNING id""", Long.class, org, doc);
                });
        long task = db.queryForObject("INSERT INTO task_runs(organization_id, conversation_id, status) VALUES (?, ?, 'WAITING_APPROVAL') RETURNING id",
                Long.class, org, conversation);
        long claim = db.queryForObject("""
                INSERT INTO cancellation_claims(organization_id, task_id, order_id, policy_version_id, idempotency_key, reason, amount, refund_due_on)
                VALUES (?, ?, ?, ?, ?, '고객 취소 요청', ?, ?) RETURNING id""", Long.class, org, task, order, policy, "wv-" + System.nanoTime(), amount,
                due == null ? null : Date.valueOf(due));
        return db.queryForObject("""
                INSERT INTO approvals(organization_id, conversation_id, status, claim_id, requested_by, reason, expires_at, required_authority)
                VALUES (?, ?, 'PENDING', ?, ?, '한도 초과', ?, 'MANAGER') RETURNING id""", Long.class, org, conversation, claim, agent, Timestamp.from(expires));
    }

    List<String> ids(JsonNode body, String field) {
        List<String> out = new ArrayList<>();
        body.get("items").forEach(item -> out.add(item.get(field).asText()));
        return out;
    }

    @Test
    void refundViewUsesConfirmedTypesOrOpenClaimsAndSortsByRecordedDueDateNullsLast() {
        long c = customer(orgA);
        long typed = conversation(orgA, c, agent, "IN_PROGRESS");
        confirmType(orgA, typed, "C1");
        long laterDue = conversation(orgA, c, null, "IN_PROGRESS");
        pendingApproval(orgA, c, laterDue, LocalDate.now().plusDays(3), Instant.now().plus(2, ChronoUnit.HOURS), 30000);
        long soonDue = conversation(orgA, c, null, "IN_PROGRESS");
        pendingApproval(orgA, c, soonDue, LocalDate.now().plusDays(1), Instant.now().plus(1, ChronoUnit.HOURS), 20000);
        long shadowOnly = conversation(orgA, c, null, "IN_PROGRESS"); // 그림자 예측만 있고 직원 확인 없음 → 제외
        long closed = conversation(orgA, c, null, "CLOSED");
        confirmType(orgA, closed, "C2");
        long shipping = conversation(orgA, c, null, "IN_PROGRESS");
        confirmType(orgA, shipping, "B1");
        long otherCompany = conversation(orgB, customer(orgB), null, "IN_PROGRESS");
        confirmType(orgB, otherCompany, "C1");

        JsonNode team = as(MANAGER).get("/api/console/crm/work-views/REFUND").json();
        assertThat(team.get("scope").asText()).isEqualTo("TEAM");
        List<String> order = ids(team, "conversationId");
        assertThat(order).containsSubsequence(Long.toString(soonDue), Long.toString(laterDue), Long.toString(typed));
        assertThat(order).doesNotContain(Long.toString(shadowOnly), Long.toString(closed), Long.toString(shipping), Long.toString(otherCompany));
        assertThat(team.get("items").get(order.indexOf(Long.toString(soonDue))).get("refundDueOn").asText()).isEqualTo(LocalDate.now().plusDays(1).toString());
        assertThat(team.get("items").get(order.indexOf(Long.toString(typed))).has("refundDueOn")).as("기록된 기한이 없으면 비움(빈 칸은 응답에서 빠짐)").isFalse();

        // 담당자는 자기 담당만(개인)
        JsonNode personal = as(AGENT).get("/api/console/crm/work-views/REFUND").json();
        assertThat(personal.get("scope").asText()).isEqualTo("PERSONAL");
        assertThat(ids(personal, "conversationId")).contains(Long.toString(typed)).doesNotContain(Long.toString(soonDue), Long.toString(laterDue));
        assertThat(as(MARKETER).get("/api/console/crm/work-views/REFUND").status()).isEqualTo(403);
    }

    @Test
    void approvalViewPagesByExpiryWithKeysetAndRejectsForeignCursors() {
        long c = customer(orgA);
        List<Long> approvals = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long conv = conversation(orgA, c, null, "IN_PROGRESS");
            approvals.add(pendingApproval(orgA, c, conv, null, Instant.now().plus(10 + i, ChronoUnit.MINUTES), 10000 + i));
        }
        HttpProbe mgr = as(MANAGER);
        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = mgr.get("/api/console/crm/work-views/APPROVAL?size=2" + (cursor == null ? "" : "&cursor=" + cursor)).json();
            seen.addAll(ids(page, "approvalId"));
            cursor = page.get("page").has("nextCursor") ? page.get("page").get("nextCursor").asText() : null;
        } while (cursor != null);
        List<String> mine = approvals.stream().map(String::valueOf).toList();
        assertThat(seen.stream().filter(mine::contains).toList()).as("만료 시각 순, 겹침·빠짐 없음").containsExactlyElementsOf(mine);
        assertThat(seen).doesNotHaveDuplicates();

        String refundCursor = WorkViewCursors.refundCursor();
        assertThat(mgr.get("/api/console/crm/work-views/APPROVAL?cursor=" + refundCursor).status()).as("다른 보기의 cursor").isEqualTo(400);
        assertThat(mgr.get("/api/console/crm/work-views/APPROVAL?size=101").status()).isEqualTo(400);
        assertThat(mgr.get("/api/console/crm/work-views/OTHER").status()).isNotEqualTo(200);
    }

    @Test
    void cautionViewShowsOnlyActiveFlagsWithOpenConversations() {
        long flagged = customer(orgA);
        long open = conversation(orgA, flagged, agent, "IN_PROGRESS");
        long closedConv = conversation(orgA, flagged, null, "CLOSED");
        long released = customer(orgA);
        long releasedConv = conversation(orgA, released, null, "IN_PROGRESS");
        db.update("""
                INSERT INTO customer_caution_flags(organization_id, customer_id, reason_code, evidence_conversation_id, description, protected_user_id, review_due_on, created_by)
                VALUES (?, ?, 'THREAT', ?, '위협 발언, 응대 한계 지침 적용', ?, current_date + 30, ?)""", orgA, flagged, open, agent, manager);
        db.update("""
                INSERT INTO customer_caution_flags(organization_id, customer_id, reason_code, evidence_conversation_id, description, protected_user_id, review_due_on, created_by,
                    status, released_by, released_at, release_reason)
                VALUES (?, ?, 'THREAT', ?, '해제됨', ?, current_date + 30, ?, 'RELEASED', ?, now(), '정상 응대')""", orgA, released, releasedConv, agent, manager, manager);
        JsonNode view = as(MANAGER).get("/api/console/crm/work-views/CAUTION").json();
        List<String> ids = ids(view, "conversationId");
        assertThat(ids).contains(Long.toString(open)).doesNotContain(Long.toString(closedConv), Long.toString(releasedConv));
        JsonNode row = view.get("items").get(ids.indexOf(Long.toString(open)));
        assertThat(row.get("reasonCode").asText()).isEqualTo("THREAT");
        assertThat(row.get("guidance").asText()).contains("응대 한계");
        assertThat(row.get("assigneeName").asText()).isNotBlank();
    }

    /** 다른 보기 이름이 든 정상 형식의 cursor. */
    static final class WorkViewCursors {
        static String refundCursor() {
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("v1|REFUND|infinity|2026-01-01T00:00:00Z|1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }
}
