package com.relayops.crm.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 회복 보상 요청·승인(부록 B-8 "회복 보상 요청·승인 첫 구현"). 금액 한도가 정해지지 않아 모든 요청이 사람 승인이며 승인 전 실행 0.
 * 요청자 본인 승인 금지, 대표 예산 승인 경로는 열지 않는다. 실행은 FAKE 한 번(고정 키)이고 결과 미상이면 완료로 표시하지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console")
class CompensationController {
    static final Set<String> REQUEST = Set.of("AGENT", "MANAGER");
    static final Set<String> DECIDE = Set.of("MANAGER");
    static final Set<String> READ = Set.of("AGENT", "MANAGER", "OWNER");
    static final Set<String> SET_LIMIT = Set.of("OWNER");
    static final Set<String> KINDS = Set.of("COUPON", "GOODWILL_REFUND");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute compensationRequestRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/tasks/[^/]+/compensation-requests"), "COMPENSATION_REQUEST", REQUEST);
        }

        @Bean
        OpenedRoute compensationDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/compensation-requests/[^/]+/decision"), "COMPENSATION_DECIDE", DECIDE);
        }

        @Bean
        OpenedRoute compensationLimitRoute() {
            return new OpenedRoute("PUT", Pattern.compile("/api/console/settings/compensation-limit"), "COMPENSATION_LIMIT_SET", SET_LIMIT);
        }

        @Bean
        OpenedRoute compensationListRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/compensation-requests"), "COMPENSATION_READ", READ);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    CompensationController(StaffSessions sessions, JdbcTemplate db, TransactionTemplate transaction) {
        this.sessions = sessions;
        this.db = db;
        this.transaction = transaction;
    }

    record Staff(long organizationId, long userId, String role, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, null, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) {
            return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        }
        return new Staff(membership.get().organizationId(), current.get().staff().id(), membership.get().role(), null);
    }

    @PostMapping("/tasks/{id}/compensation-requests")
    ResponseEntity<?> request(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, REQUEST);
        if (staff.denied() != null) return staff.denied();
        Long taskId = parse(id);
        Map<String, Object> task = taskId == null ? null : db.queryForList("""
                SELECT customer_id, kind, status, assignee_user_id FROM crm_tasks WHERE organization_id = ? AND id = ?""", staff.organizationId(), taskId)
                .stream().findFirst().orElse(null);
        if (task == null || ("AGENT".equals(staff.role()) && !Long.valueOf(staff.userId()).equals(task.get("assignee_user_id") == null ? null
                : ((Number) task.get("assignee_user_id")).longValue()))) {
            return error(request, HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "볼 수 있는 작업이 없습니다.");
        }
        if (!"RECOVERY_CHECK".equals(task.get("kind")) || !"IN_PROGRESS".equals(task.get("status"))) {
            return error(request, HttpStatus.CONFLICT, "INVALID_TRANSITION", "진행 중인 회복 확인 작업에서만 보상을 요청할 수 있습니다.");
        }
        String kind = text(body, "kind");
        String reason = text(body, "reason");
        String key = text(body, "idempotencyKey");
        if (kind == null || !KINDS.contains(kind) || reason == null || key == null || body.get("amountKrw") == null
                || !body.get("amountKrw").canConvertToLong() || body.get("amountKrw").asLong() <= 0) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "kind(COUPON·GOODWILL_REFUND)·amountKrw(1 이상)·reason·idempotencyKey가 필요합니다.");
        }
        long amount = body.get("amountKrw").asLong();
        String hash = RecoveryConfirmations.sha256(taskId + "|" + kind + "|" + amount + "|" + reason);
        Optional<Map<String, Object>> existing = db.queryForList("""
                SELECT * FROM crm_compensation_requests WHERE organization_id = ? AND requested_by = ? AND idempotency_key = ?""",
                staff.organizationId(), staff.userId(), key).stream().findFirst();
        if (existing.isPresent()) {
            return existing.get().get("request_sha256").equals(hash) ? ResponseEntity.ok(view(existing.get()))
                    : error(request, HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용을 보낼 수 없습니다.");
        }
        long requestId = db.queryForObject("""
                INSERT INTO crm_compensation_requests(organization_id, task_id, customer_id, kind, amount_krw, reason, requested_by, idempotency_key, request_sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class, staff.organizationId(), taskId, task.get("customer_id"), kind, amount, reason,
                staff.userId(), key, hash);
        audit(staff, requestId, "COMPENSATION_REQUESTED", kind + " " + amount + "원");
        return ResponseEntity.status(HttpStatus.CREATED).body(view(load(staff.organizationId(), requestId)));
    }

    @PostMapping("/compensation-requests/{id}/decision")
    ResponseEntity<?> decide(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, DECIDE);
        if (staff.denied() != null) return staff.denied();
        Long requestId = parse(id);
        String decision = text(body, "decision");
        String reason = text(body, "reason");
        if (requestId == null || decision == null || !Set.of("APPROVED", "REJECTED").contains(decision) || reason == null
                || body.get("expectedVersion") == null || !body.get("expectedVersion").canConvertToLong()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision(APPROVED·REJECTED)·reason·expectedVersion이 필요합니다.");
        }
        Map<String, Object> current = db.queryForList("SELECT * FROM crm_compensation_requests WHERE organization_id = ? AND id = ?",
                staff.organizationId(), requestId).stream().findFirst().orElse(null);
        if (current == null) return error(request, HttpStatus.NOT_FOUND, "COMPENSATION_NOT_FOUND", "볼 수 있는 요청이 없습니다.");
        if (((Number) current.get("requested_by")).longValue() == staff.userId()) {
            return error(request, HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN", "자기 요청은 승인할 수 없습니다.");
        }
        long version = body.get("expectedVersion").asLong();
        return transaction.execute(status -> {
            Integer limitVersion = null;
            if ("APPROVED".equals(decision)) {
                // 팀장 승인은 대표가 정한 위임 한도 안에서만. 미설정·초과는 실행 없이 대기(REQUESTED 유지).
                Map<String, Object> limit = db.queryForList("""
                        SELECT version, manager_limit_krw FROM crm_compensation_limits WHERE organization_id = ? ORDER BY version DESC LIMIT 1""",
                        staff.organizationId()).stream().findFirst().orElse(null);
                if (limit == null) {
                    return error(request, HttpStatus.CONFLICT, "COMPENSATION_LIMIT_NOT_CONFIGURED", "보상 위임 한도가 정해지지 않아 승인할 수 없습니다. 대표가 한도를 정해야 합니다.");
                }
                if (((Number) current.get("amount_krw")).longValue() > ((Number) limit.get("manager_limit_krw")).longValue()) {
                    return error(request, HttpStatus.CONFLICT, "OWNER_APPROVAL_REQUIRED", "위임 한도를 넘는 금액이라 대표 승인이 필요합니다.");
                }
                limitVersion = ((Number) limit.get("version")).intValue();
            }
            int updated = db.update("""
                    UPDATE crm_compensation_requests SET status = ?, decided_by = ?, decision_reason = ?, decided_at = now(), decision_limit_version = ?,
                        row_version = row_version + 1
                    WHERE organization_id = ? AND id = ? AND status = 'REQUESTED' AND row_version = ?""",
                    decision, staff.userId(), reason, limitVersion, staff.organizationId(), requestId, version);
            if (updated == 0) {
                Map<String, Object> now = load(staff.organizationId(), requestId);
                return ((Number) now.get("row_version")).longValue() != version
                        ? error(request, HttpStatus.CONFLICT, "VERSION_CONFLICT", "요청이 그사이 바뀌었습니다.")
                        : error(request, HttpStatus.CONFLICT, "INVALID_TRANSITION", "이미 결정된 요청입니다.");
            }
            audit(staff, requestId, "COMPENSATION_" + decision, reason);
            if ("APPROVED".equals(decision)) execute(staff, requestId, ((Number) current.get("customer_id")).longValue());
            return ResponseEntity.ok(view(load(staff.organizationId(), requestId)));
        });
    }

    /** FAKE 실행 한 번. 실제 쿠폰·환불은 부르지 않는다. 결과 미상이면 완료로 표시하지 않는다. */
    private void execute(Staff staff, long requestId, long customerId) {
        String fake = db.queryForList("SELECT outcome FROM crm_fake_channel_outcomes WHERE organization_id = ? AND customer_id = ?", String.class,
                staff.organizationId(), customerId).stream().findFirst().orElse("ACCEPTED");
        if ("FAILED".equals(fake)) { // 확실히 실행되지 않음: 승인 상태로 두고 사람이 다시 본다
            audit(staff, requestId, "COMPENSATION_EXECUTION_FAILED", "FAKE 실행 실패");
            return;
        }
        String status = "ACCEPTED".equals(fake) ? "EXECUTED" : "EXECUTION_UNKNOWN";
        db.update("""
                UPDATE crm_compensation_requests SET status = ?, execution_key = ?, executed_at = CASE WHEN ? = 'EXECUTED' THEN now() END,
                    row_version = row_version + 1 WHERE organization_id = ? AND id = ? AND status = 'APPROVED'""",
                status, "compensation:" + requestId + ":FAKE", status, staff.organizationId(), requestId);
        audit(staff, requestId, "COMPENSATION_" + status, "FAKE 실행");
    }

    @PutMapping("/settings/compensation-limit")
    ResponseEntity<?> setLimit(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, SET_LIMIT);
        if (staff.denied() != null) return staff.denied();
        String reason = text(body, "reason");
        if (body == null || reason == null || body.get("managerLimitKrw") == null || !body.get("managerLimitKrw").canConvertToLong()
                || body.get("managerLimitKrw").asLong() < 0 || body.get("expectedVersion") == null || !body.get("expectedVersion").canConvertToLong()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "managerLimitKrw(0 이상)·reason·expectedVersion이 필요합니다.");
        }
        long expected = body.get("expectedVersion").asLong();
        return transaction.execute(status -> {
            db.queryForList("SELECT id FROM organizations WHERE id = ? FOR UPDATE", staff.organizationId());
            int current = db.queryForObject("SELECT COALESCE(max(version), 0) FROM crm_compensation_limits WHERE organization_id = ?",
                    Integer.class, staff.organizationId());
            if (current != expected) return error(request, HttpStatus.CONFLICT, "VERSION_CONFLICT", "한도가 그사이 바뀌었습니다.");
            long limit = body.get("managerLimitKrw").asLong();
            db.update("INSERT INTO crm_compensation_limits(organization_id, version, manager_limit_krw, reason, set_by) VALUES (?, ?, ?, ?, ?)",
                    staff.organizationId(), current + 1, limit, reason, staff.userId());
            db.update("""
                    INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                    VALUES (?, 'COMPENSATION_LIMIT', ?, 'COMPENSATION_LIMIT_SET', 'USER', ?, ?)""", staff.organizationId(), current + 1, staff.userId(),
                    (limit + "원 · " + reason).substring(0, Math.min(300, (limit + "원 · " + reason).length())));
            return ResponseEntity.ok(Map.of("version", current + 1, "managerLimitKrw", limit));
        });
    }

    @GetMapping("/compensation-requests")
    ResponseEntity<?> list(@RequestParam(name = "status", required = false) String status, HttpServletRequest request) {
        Staff staff = staff(request, READ);
        if (staff.denied() != null) return staff.denied();
        StringBuilder sql = new StringBuilder("SELECT * FROM crm_compensation_requests WHERE organization_id = ?");
        List<Object> args = new ArrayList<>(List.of(staff.organizationId()));
        if ("AGENT".equals(staff.role())) {
            sql.append(" AND requested_by = ?");
            args.add(staff.userId());
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT 100");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", db.queryForList(sql.toString(), args.toArray()).stream().map(CompensationController::view).toList());
        body.put("limit", db.queryForList("""
                SELECT version, manager_limit_krw FROM crm_compensation_limits WHERE organization_id = ? ORDER BY version DESC LIMIT 1""",
                staff.organizationId()).stream().findFirst()
                .map(row -> Map.of("version", row.get("version"), "managerLimitKrw", row.get("manager_limit_krw"))).orElse(null));
        body.put("asOfAt", Instant.now().toString());
        return ResponseEntity.ok(body);
    }

    private Map<String, Object> load(long organizationId, long id) {
        return db.queryForMap("SELECT * FROM crm_compensation_requests WHERE organization_id = ? AND id = ?", organizationId, id);
    }

    static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(row.get("id")));
        view.put("taskId", String.valueOf(row.get("task_id")));
        view.put("customerId", String.valueOf(row.get("customer_id")));
        view.put("kind", row.get("kind"));
        view.put("amountKrw", row.get("amount_krw"));
        view.put("reason", row.get("reason"));
        view.put("requestedBy", String.valueOf(row.get("requested_by")));
        view.put("status", row.get("status"));
        view.put("decidedBy", row.get("decided_by") == null ? null : String.valueOf(row.get("decided_by")));
        view.put("decisionReason", row.get("decision_reason"));
        view.put("executionKey", row.get("execution_key"));
        view.put("fakeExecution", row.get("is_fake_execution"));
        view.put("decisionLimitVersion", row.get("decision_limit_version"));
        view.put("rowVersion", row.get("row_version"));
        view.put("createdAt", ((Timestamp) row.get("created_at")).toInstant().toString());
        return view;
    }

    private void audit(Staff staff, long id, String event, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'COMPENSATION', ?, ?, 'USER', ?, ?)""", staff.organizationId(), id, event, staff.userId(),
                reason.substring(0, Math.min(300, reason.length())));
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field) || !body.get(field).isTextual() || body.get(field).asText().isBlank()) return null;
        return body.get(field).asText().trim();
    }

    private static Long parse(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
