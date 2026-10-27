package com.relayops.crm.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.crm.state.CustomerStateDailyRun;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 소모품 흐름의 설정·평가·결과 주소(부록 B-8 "소모품 재구매 흐름 첫 구현"). 바꾸는 요청은 CSRF·감사 기록. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console")
class FlowController {
    static final Set<String> MARKETER = Set.of("MARKETER");
    static final Set<String> EVALUATE = Set.of("ADMIN", "MARKETER");
    static final Set<String> RESULTS = Set.of("MARKETER", "OWNER", "ADMIN");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute productCycleRoute() {
            return new OpenedRoute("PUT", Pattern.compile("/api/console/products/[^/]+/cycle"), "PRODUCT_CYCLE_WRITE", MARKETER);
        }

        @Bean
        OpenedRoute flowEnableRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/flows/CONSUMABLE_REORDER_V1/(enable|disable)"), "FLOW_TOGGLE", MARKETER);
        }

        @Bean
        OpenedRoute flowEvaluateRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/flow-evaluations"), "FLOW_EVALUATE", EVALUATE);
        }

        @Bean
        OpenedRoute flowResultsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/flows/CONSUMABLE_REORDER_V1/results"), "FLOW_RESULTS_READ", RESULTS);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final CustomerStateService states;
    private final ConsumableFlowService flows;
    private final FlowResults results;
    private final CustomerStateDailyRun stateRun;
    private final com.relayops.crm.jobs.BusinessClock clock;

    FlowController(StaffSessions sessions, JdbcTemplate db, CustomerStateService states, ConsumableFlowService flows, FlowResults results,
                   CustomerStateDailyRun stateRun, com.relayops.crm.jobs.BusinessClock clock) {
        this.stateRun = stateRun;
        this.clock = clock;
        this.sessions = sessions;
        this.db = db;
        this.states = states;
        this.flows = flows;
        this.results = results;
    }

    record Staff(long organizationId, long userId, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) {
            return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        }
        return new Staff(membership.get().organizationId(), current.get().staff().id(), null);
    }

    @PutMapping("/products/{id}/cycle")
    ResponseEntity<?> cycle(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, MARKETER);
        if (staff.denied() != null) return staff.denied();
        Long product = parse(id);
        if (product == null || !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM products WHERE id = ? AND organization_id = ?)",
                Boolean.class, product, staff.organizationId()))) {
            return error(request, HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "볼 수 있는 상품이 없습니다.");
        }
        if (body == null || !body.hasNonNull("cycleDays") || !body.get("cycleDays").isIntegralNumber() || !body.hasNonNull("enabled")
                || !body.hasNonNull("expectedVersion") || !body.hasNonNull("reason") || body.get("reason").asText().isBlank()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "cycleDays·enabled·expectedVersion·reason이 필요합니다.");
        }
        int days = body.get("cycleDays").asInt();
        if (days < 7 || days > 365) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "CYCLE_OUT_OF_RANGE", "주기는 7~365일입니다.");
        int current = db.queryForObject("SELECT COALESCE(max(version), 0) FROM crm_product_cycles WHERE organization_id = ? AND product_id = ?",
                Integer.class, staff.organizationId(), product);
        if (body.get("expectedVersion").asInt() != current) {
            return error(request, HttpStatus.CONFLICT, "VERSION_CONFLICT", "상품 주기가 그사이 바뀌었습니다.");
        }
        try {
            db.update("""
                    INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, ?, ?, ?, ?, ?)""",
                    staff.organizationId(), product, current + 1, body.get("enabled").asBoolean(), days, body.get("reason").asText().trim(), staff.userId());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return error(request, HttpStatus.CONFLICT, "VERSION_CONFLICT", "상품 주기가 그사이 바뀌었습니다.");
        }
        audit(staff, "PRODUCT", product, "PRODUCT_CYCLE_SET", "판 " + (current + 1) + ", " + days + "일");
        return ResponseEntity.ok(Map.of("productId", Long.toString(product), "version", current + 1, "cycleDays", days, "enabled", body.get("enabled").asBoolean()));
    }

    @PostMapping("/flows/CONSUMABLE_REORDER_V1/{action}")
    ResponseEntity<?> toggle(@PathVariable("action") String action, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, MARKETER);
        if (staff.denied() != null) return staff.denied();
        if (!Set.of("enable", "disable").contains(action)) return error(request, HttpStatus.NOT_FOUND, "NOT_FOUND", "없는 주소입니다.");
        if (body == null || !body.hasNonNull("reason") || body.get("reason").asText().isBlank()) {
            return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "사유가 필요합니다.");
        }
        boolean enable = "enable".equals(action);
        // 켠 시각은 업무 시각(운영은 실제 시각, 합성 환경만 기동 설정의 차이). 이 시각 전에 지난 대상은 보내지 않는다(부록 B-6).
        java.time.Instant activated = clock.now();
        db.update("""
                INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at) VALUES (?, ?, ?, CASE WHEN ? THEN ?::timestamptz END)
                ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = EXCLUDED.enabled,
                    activated_at = CASE WHEN EXCLUDED.enabled AND NOT crm_flows.enabled THEN ?::timestamptz ELSE crm_flows.activated_at END,
                    row_version = crm_flows.row_version + 1, updated_at = now()""",
                staff.organizationId(), ConsumableFlowService.FLOW, enable, enable, java.sql.Timestamp.from(activated), java.sql.Timestamp.from(activated));
        audit(staff, "FLOW", staff.organizationId(), enable ? "FLOW_ENABLED" : "FLOW_DISABLED", body.get("reason").asText().trim());
        return ResponseEntity.ok(db.queryForMap("SELECT flow_key, enabled, activated_at, control_percent, emergency_paused, row_version FROM crm_flows WHERE organization_id = ? AND flow_key = ?",
                staff.organizationId(), ConsumableFlowService.FLOW));
    }

    @PostMapping("/crm/flow-evaluations")
    ResponseEntity<?> evaluate(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, EVALUATE);
        if (staff.denied() != null) return staff.denied();
        Long customer = body == null || !body.hasNonNull("customerId") ? null : parse(body.get("customerId").asText());
        if (customer == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "customerId가 필요합니다.");
        if (!states.customerExists(staff.organizationId(), customer)) return error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
        if (!stateRun.succeeded(staff.organizationId(), stateRun.today(staff.organizationId()))) {
            return error(request, HttpStatus.CONFLICT, "STATE_RUN_NOT_READY", "오늘 고객 상태 계산이 끝난 뒤에 흐름을 평가할 수 있습니다.");
        }
        ConsumableFlowService.Evaluation result = flows.evaluate(staff.organizationId(), customer, clock.now());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("flowStatus", result.flowStatus());
        view.put("enrolledIds", result.enrolled().stream().map(String::valueOf).toList());
        view.put("missed", result.missed());
        view.put("skippedReasons", result.skippedReasons());
        view.put("enrollments", result.enrollments().stream().map(row -> {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("id", String.valueOf(row.get("id")));
            copy.put("product_id", String.valueOf(row.get("product_id")));
            return copy;
        }).toList());
        return ResponseEntity.ok(view);
    }

    @GetMapping("/flows/CONSUMABLE_REORDER_V1/results")
    ResponseEntity<?> results(HttpServletRequest request) {
        Staff staff = staff(request, RESULTS);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(results.results(staff.organizationId(), clock.now()));
    }

    private void audit(Staff staff, String aggregate, long id, String event, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, ?, ?, ?, 'USER', ?, ?)""", staff.organizationId(), aggregate, id, event, staff.userId(),
                reason.substring(0, Math.min(300, reason.length())));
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
