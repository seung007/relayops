package com.relayops.crm.flow;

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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 상품 주기 조정 제안 주소(설계서 2부 5장 "일수 조정"). 보기 마케팅 담당자·대표·운영 관리자, 계산 요청·결정은 마케팅 담당자. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console")
class CycleProposalController {
    static final Set<String> STATUSES = Set.of("PROPOSED", "APPROVED", "REJECTED", "STALE");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute cycleProposalReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/cycle-proposals"), "CYCLE_PROPOSAL_READ", FlowController.RESULTS);
        }

        @Bean
        OpenedRoute cycleProposalComputeRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/products/[^/]+/cycle-proposals"), "CYCLE_PROPOSAL_COMPUTE", FlowController.MARKETER);
        }

        @Bean
        OpenedRoute cycleProposalDecideRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/cycle-proposals/[^/]+/decision"), "CYCLE_PROPOSAL_DECIDE", FlowController.MARKETER);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final CycleProposals proposals;

    CycleProposalController(StaffSessions sessions, JdbcTemplate db, CycleProposals proposals) {
        this.sessions = sessions;
        this.db = db;
        this.proposals = proposals;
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

    @GetMapping("/cycle-proposals")
    ResponseEntity<?> list(@RequestParam(value = "status", required = false) String status, HttpServletRequest request) {
        Staff staff = staff(request, FlowController.RESULTS);
        if (staff.denied() != null) return staff.denied();
        if (status != null && !STATUSES.contains(status)) return error(request, HttpStatus.BAD_REQUEST, "INVALID_STATUS", "status 값을 확인해 주세요.");
        return ResponseEntity.ok(Map.of("items", proposals.list(staff.organizationId(), status)));
    }

    @PostMapping("/products/{id}/cycle-proposals")
    ResponseEntity<?> compute(@PathVariable("id") String id, HttpServletRequest request) {
        Staff staff = staff(request, FlowController.MARKETER);
        if (staff.denied() != null) return staff.denied();
        Long product = parse(id);
        if (product == null || !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM products WHERE id = ? AND organization_id = ?)",
                Boolean.class, product, staff.organizationId()))) {
            return error(request, HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "볼 수 있는 상품이 없습니다.");
        }
        CycleProposals.Outcome outcome = proposals.compute(staff.organizationId(), product, Instant.now());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", outcome.status());
        view.put("proposalId", outcome.proposalId() == null ? null : Long.toString(outcome.proposalId()));
        view.put("evidence", outcome.evidence());
        return ResponseEntity.ok(view);
    }

    @PostMapping("/cycle-proposals/{id}/decision")
    ResponseEntity<?> decide(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, FlowController.MARKETER);
        if (staff.denied() != null) return staff.denied();
        Long proposal = parse(id);
        String decision = body == null || !body.hasNonNull("decision") ? null : body.get("decision").asText();
        if (proposal == null) return error(request, HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND", "볼 수 있는 제안이 없습니다.");
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision은 APPROVE 또는 REJECT입니다.");
        }
        if (!body.hasNonNull("reason") || body.get("reason").asText().isBlank()) {
            return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "사유가 필요합니다.");
        }
        String reason = body.get("reason").asText().trim();
        reason = reason.substring(0, Math.min(300, reason.length()));
        CycleProposals.Decided decided = proposals.decide(staff.organizationId(), proposal, "APPROVE".equals(decision), reason, staff.userId(), Instant.now());
        if (decided.failure() != null) {
            return switch (decided.failure()) {
                case "NOT_FOUND" -> error(request, HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND", "볼 수 있는 제안이 없습니다.");
                case "STALE_PROPOSAL" -> error(request, HttpStatus.CONFLICT, "STALE_PROPOSAL", "제안 뒤 상품 주기가 바뀌어 이 제안은 쓸 수 없습니다.");
                default -> error(request, HttpStatus.CONFLICT, "ALREADY_DECIDED", "이미 결정한 제안입니다.");
            };
        }
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'CYCLE_PROPOSAL', ?, ?, 'USER', ?, ?)""", staff.organizationId(), proposal,
                "APPROVE".equals(decision) ? "CYCLE_PROPOSAL_APPROVED" : "CYCLE_PROPOSAL_REJECTED", staff.userId(), reason);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("proposalId", Long.toString(proposal));
        view.put("status", "APPROVE".equals(decision) ? "APPROVED" : "REJECTED");
        view.put("cycleVersion", decided.version());
        return ResponseEntity.ok(view);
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
