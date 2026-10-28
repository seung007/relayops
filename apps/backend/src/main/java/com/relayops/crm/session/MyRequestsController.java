package com.relayops.crm.session;

import com.relayops.crm.state.CrmProfile;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 승인함의 "내가 낸 요청"(설계서 4부 화면 표 "승인함": 내가 낸 요청 / 내가 승인할 것). 사람이 승인해야 하는 요청 중 지금 로그인한 직원이 낸 것만,
 * 지금 회사 안에서 모은다: 회복 보상, 거래(취소) 승인, 개선 제안 승인 요청, 흐름 기준 조정 제안. 새 상태를 만들지 않고 각 원장의 상태를 그대로 읽는다.
 * 결정 대기는 OPEN, 결정됨은 DECIDED로 거른다. 고객 가치는 싣지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class MyRequestsController {
    static final Set<String> READ = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT", "MARKETER", "PLANNER");
    static final int LIMIT = 100;

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute myRequestsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/my-requests"), "MY_REQUESTS_READ", READ);
        }
    }

    private final SessionGate gate;
    private final JdbcTemplate db;

    MyRequestsController(SessionGate gate, JdbcTemplate db) {
        this.gate = gate;
        this.db = db;
    }

    @GetMapping("/my-requests")
    ResponseEntity<?> mine(@RequestParam(name = "state", required = false) String state, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        if (state != null && !Set.of("OPEN", "DECIDED").contains(state)) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_STATE", "state는 OPEN 또는 DECIDED입니다.");
        }
        long org = staff.organizationId();
        long me = staff.userId();
        List<Map<String, Object>> items = new ArrayList<>();
        db.query("""
                SELECT r.id, r.kind, r.amount_krw, r.customer_id, r.status, r.decision_reason, r.decided_at, r.created_at, u.display_name AS decider
                FROM crm_compensation_requests r LEFT JOIN users u ON u.id = r.decided_by
                WHERE r.organization_id = ? AND r.requested_by = ? ORDER BY r.created_at DESC LIMIT ?""", rs -> {
            items.add(item("COMPENSATION", rs.getLong("id"), rs.getString("status"), "REQUESTED".equals(rs.getString("status")),
                    rs.getString("kind") + " " + rs.getLong("amount_krw") + "원", "/customers/" + rs.getLong("customer_id"),
                    rs.getTimestamp("created_at"), rs.getTimestamp("decided_at"), rs.getString("decider"), rs.getString("decision_reason")));
        }, org, me, LIMIT);
        db.query("""
                SELECT a.id, a.conversation_id, a.status, a.reason, a.rejection_reason_code, a.requested_at, a.decided_at, u.display_name AS decider
                FROM approvals a LEFT JOIN users u ON u.id = a.decided_by
                WHERE a.organization_id = ? AND a.requested_by = ? ORDER BY a.requested_at DESC LIMIT ?""", rs -> {
            String why = rs.getString("rejection_reason_code") != null ? rs.getString("rejection_reason_code") : rs.getString("reason");
            items.add(item("TRANSACTION_APPROVAL", rs.getLong("id"), rs.getString("status"), "PENDING".equals(rs.getString("status")),
                    "취소 승인 · 상담 " + rs.getLong("conversation_id"), "/console",
                    rs.getTimestamp("requested_at"), rs.getTimestamp("decided_at"), rs.getString("decider"), why));
        }, org, me, LIMIT);
        db.query("""
                SELECT p.id, p.issue_id, i.title, p.status, p.approval_requested_at, p.decided_at, p.decision_reason, u.display_name AS decider
                FROM improvement_proposals p JOIN issues i ON i.organization_id = p.organization_id AND i.id = p.issue_id
                LEFT JOIN users u ON u.id = p.decided_by
                WHERE p.organization_id = ? AND p.approval_requested_by = ? ORDER BY p.approval_requested_at DESC LIMIT ?""", rs -> {
            items.add(item("IMPROVEMENT_PROPOSAL", rs.getLong("id"), rs.getString("status"), "DRAFT".equals(rs.getString("status")),
                    "개선 제안 · " + rs.getString("title"), "/issues",
                    rs.getTimestamp("approval_requested_at"), rs.getTimestamp("decided_at"), rs.getString("decider"), rs.getString("decision_reason")));
        }, org, me, LIMIT);
        db.query("""
                SELECT a.id, a.change_kind, a.status, a.created_at, a.decided_at, a.decision_reason, u.display_name AS decider
                FROM crm_flow_adjustments a LEFT JOIN users u ON u.id = a.decided_by
                WHERE a.organization_id = ? AND a.requested_by = ? ORDER BY a.created_at DESC LIMIT ?""", rs -> {
            items.add(item("FLOW_ADJUSTMENT", rs.getLong("id"), rs.getString("status"), "PROPOSED".equals(rs.getString("status")),
                    "흐름 기준 조정 · " + rs.getString("change_kind"), "/flows",
                    rs.getTimestamp("created_at"), rs.getTimestamp("decided_at"), rs.getString("decider"), rs.getString("decision_reason")));
        }, org, me, LIMIT);
        List<Map<String, Object>> filtered = items.stream()
                .filter(i -> state == null || ("OPEN".equals(state)) == (Boolean) i.get("open"))
                .sorted(Comparator.comparing((Map<String, Object> i) -> (String) i.get("requestedAt")).reversed())
                .limit(LIMIT).toList();
        return ResponseEntity.ok(Map.of("items", filtered));
    }

    private static Map<String, Object> item(String type, long id, String status, boolean open, String summary, String href,
                                            Timestamp requestedAt, Timestamp decidedAt, String decider, String decisionReason) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("type", type);
        v.put("id", Long.toString(id));
        v.put("status", status);
        v.put("open", open);
        v.put("summary", summary);
        v.put("href", href);
        v.put("requestedAt", requestedAt == null ? null : requestedAt.toInstant().toString());
        v.put("decidedAt", decidedAt == null ? null : decidedAt.toInstant().toString());
        v.put("decider", decider);
        v.put("decisionReason", decisionReason);
        return v;
    }
}
