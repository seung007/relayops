package com.relayops.crm.recovery;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 회복 평가 실행과 CS 팀 확인 작업(설계서 부록 B-8 "회복 진입·확인 작업 첫 구현", 3부 1장 회복 작업 행).
 * 회사·직원·역할은 서버 세션과 지금 소속 행으로만 정한다. 바꾸는 요청은 CSRF(보안 필터)·expectedVersion·감사 기록.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console")
class RecoveryController {
    static final Set<String> EVALUATE = Set.of("ADMIN", "MANAGER");
    static final Set<String> READ = Set.of("OWNER", "MANAGER", "AGENT");
    static final Set<String> CLAIM = Set.of("AGENT", "MANAGER");
    static final Set<String> MANAGE = Set.of("MANAGER");
    static final Set<String> COMPLETE = Set.of("AGENT", "MANAGER");
    static final Set<String> RESULTS = Set.of("OWNER", "ADMIN", "MARKETER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute recoveryEvaluateRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/recovery-evaluations"), "RECOVERY_EVALUATE", EVALUATE);
        }

        @Bean
        OpenedRoute recoveryResultsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/recovery-results"), "RECOVERY_RESULTS_READ", RESULTS);
        }

        @Bean
        OpenedRoute taskListRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/tasks"), "TASK_READ", READ);
        }

        @Bean
        OpenedRoute taskClaimRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/tasks/[^/]+/claim"), "TASK_CLAIM", CLAIM);
        }

        @Bean
        OpenedRoute taskAssignRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/tasks/[^/]+/assign"), "TASK_ASSIGN", MANAGE);
        }

        @Bean
        OpenedRoute taskCompleteRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/tasks/[^/]+/complete"), "TASK_COMPLETE", COMPLETE);
        }

        @Bean
        OpenedRoute taskCancelRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/tasks/[^/]+/cancel"), "TASK_CANCEL", MANAGE);
        }
    }

    private final StaffSessions sessions;
    private final CustomerStateService states;
    private final RecoveryService recovery;
    private final TaskService tasks;
    private final RecoveryResults results;

    RecoveryController(StaffSessions sessions, CustomerStateService states, RecoveryService recovery, TaskService tasks, RecoveryResults results) {
        this.sessions = sessions;
        this.states = states;
        this.recovery = recovery;
        this.tasks = tasks;
        this.results = results;
    }

    @GetMapping("/crm/recovery-results")
    ResponseEntity<?> results(HttpServletRequest request) {
        Staff staff = staff(request, RESULTS);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(results.results(staff.organizationId(), Instant.now()));
    }

    record Staff(long organizationId, long userId, String role, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, null, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) {
            return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        }
        if (!roles.contains(membership.get().role())) {
            return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        }
        return new Staff(membership.get().organizationId(), current.get().staff().id(), membership.get().role(), null);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record EvaluationResponse(String customerId, int score, String episodeStart, Map<String, Object> entry, boolean entryCreated,
                              List<String> createdTaskIds, Instant evaluatedAt) {}

    @PostMapping("/crm/recovery-evaluations")
    ResponseEntity<?> evaluate(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, EVALUATE);
        if (staff.denied() != null) return staff.denied();
        Long customerId = longField(body, "customerId");
        if (customerId == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "customerId가 필요합니다.");
        if (!states.customerExists(staff.organizationId(), customerId)) {
            return error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
        }
        RecoveryService.Evaluation result = recovery.evaluate(staff.organizationId(), customerId, staff.userId());
        return ResponseEntity.ok(new EvaluationResponse(Long.toString(customerId), result.score(),
                result.episodeStart() == null ? null : result.episodeStart().toString(), entryView(result.entry()), result.entryCreated(),
                result.createdTaskIds().stream().map(String::valueOf).toList(), Instant.now()));
    }

    @GetMapping("/tasks")
    ResponseEntity<?> list(@RequestParam(name = "scope", required = false) String scope, @RequestParam(name = "status", required = false) String status,
                           HttpServletRequest request) {
        Staff staff = staff(request, READ);
        if (staff.denied() != null) return staff.denied();
        String chosen = scope == null ? ("AGENT".equals(staff.role()) ? "mine" : "all") : scope;
        if (!Set.of("queue", "mine", "all").contains(chosen) || (status != null && !Set.of("OPEN", "IN_PROGRESS", "DONE", "CANCELLED").contains(status))) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "scope·status 값이 맞지 않습니다.");
        }
        if ("AGENT".equals(staff.role()) && "all".equals(chosen)) {
            return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "상담 담당자는 가져간 작업과 대기열 요약만 볼 수 있습니다.");
        }
        boolean summaryOnly = "AGENT".equals(staff.role()) && "queue".equals(chosen);
        List<Map<String, Object>> items = tasks.list(staff.organizationId(), chosen, staff.userId(), status).stream()
                .map(task -> TaskService.view(task, summaryOnly)).toList();
        return ResponseEntity.ok(Map.of("items", items, "asOfAt", Instant.now().toString()));
    }

    @PostMapping("/tasks/{id}/claim")
    ResponseEntity<?> claim(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, CLAIM);
        if (staff.denied() != null) return staff.denied();
        Long taskId = parse(id);
        Long version = longField(body, "expectedVersion");
        if (taskId == null || version == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "작업 ID와 expectedVersion이 필요합니다.");
        return respond(request, tasks.claim(staff.organizationId(), taskId, version, staff.userId()));
    }

    @PostMapping("/tasks/{id}/assign")
    ResponseEntity<?> assign(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long taskId = parse(id);
        Long version = longField(body, "expectedVersion");
        Long assignee = longField(body, "assigneeUserId");
        if (taskId == null || version == null || assignee == null) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "작업 ID·assigneeUserId·expectedVersion이 필요합니다.");
        }
        return respond(request, tasks.assign(staff.organizationId(), taskId, version, assignee, staff.userId()));
    }

    @PostMapping("/tasks/{id}/complete")
    ResponseEntity<?> complete(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, COMPLETE);
        if (staff.denied() != null) return staff.denied();
        Long taskId = parse(id);
        Long version = longField(body, "expectedVersion");
        String code = textField(body, "resolutionCode");
        String note = textField(body, "note");
        if (taskId == null || version == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "작업 ID와 expectedVersion이 필요합니다.");
        if (code == null || note == null) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "RESOLUTION_REQUIRED", "결과 코드와 메모가 필요합니다.");
        return respond(request, tasks.complete(staff.organizationId(), taskId, version, code, note, staff.userId(), "MANAGER".equals(staff.role())));
    }

    @PostMapping("/tasks/{id}/cancel")
    ResponseEntity<?> cancel(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long taskId = parse(id);
        Long version = longField(body, "expectedVersion");
        String reason = textField(body, "reason");
        if (taskId == null || version == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "작업 ID와 expectedVersion이 필요합니다.");
        if (reason == null) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "취소 사유가 필요합니다.");
        return respond(request, tasks.cancel(staff.organizationId(), taskId, version, reason, staff.userId()));
    }

    private static Map<String, Object> entryView(RecoveryService.Entry entry) {
        if (entry == null) return null;
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("id", Long.toString(entry.id()));
        view.put("episodeStart", entry.episodeStart().toString());
        view.put("enteredAt", entry.enteredAt().toString());
        view.put("experimentGroup", entry.experimentGroup());
        view.put("basisConversationIds", entry.basisConversationIds().stream().map(String::valueOf).toList());
        view.put("basisRevision", entry.basisRevision());
        view.put("waitUntil", entry.waitUntil().toString());
        view.put("autoStepStatus", entry.autoStepStatus());
        view.put("sendBasisAt", entry.sendBasisAt() == null ? null : entry.sendBasisAt().toString());
        view.put("sendExpiresAt", entry.sendExpiresAt() == null ? null : entry.sendExpiresAt().toString());
        view.put("messageStatus", entry.messageStatus());
        view.put("controlGateStatus", entry.controlGateStatus());
        view.put("controlGateReason", entry.controlGateReason());
        return view;
    }

    private static ResponseEntity<?> respond(HttpServletRequest request, TaskService.Change change) {
        if (change.failure() == null) return ResponseEntity.ok(TaskService.view(change.task(), false));
        return switch (change.failure()) {
            case NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "볼 수 있는 작업이 없습니다.");
            case VERSION_CONFLICT -> error(request, HttpStatus.CONFLICT, "VERSION_CONFLICT", "작업이 그사이 바뀌었습니다. 다시 불러와 주세요.");
            case INVALID_TRANSITION -> error(request, HttpStatus.CONFLICT, "INVALID_TRANSITION", "지금 상태에서는 할 수 없습니다.");
            case NOT_ASSIGNEE -> error(request, HttpStatus.FORBIDDEN, "NOT_ASSIGNEE", "담당자만 끝낼 수 있습니다.");
            case ASSIGNEE_NOT_ALLOWED -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "ASSIGNEE_NOT_ALLOWED", "이 직원에게 배정할 수 없습니다.");
        };
    }

    private static Long longField(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        JsonNode node = body.get(field);
        if (node.isIntegralNumber()) return node.asLong();
        return node.isTextual() ? parse(node.asText()) : null;
    }

    private static String textField(JsonNode body, String field) {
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
