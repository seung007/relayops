package com.relayops.crm.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.session.SessionGate;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 정책 최소 업무 주소(설계서 4부 "정책·문서 목록·상세", 3부 1장 정책 승인자). 보기·등록은 운영 관리자·CS 팀장·대표, 결정·폐기는 유형별 승인자(대표·CS 팀장)만.
 * 시행 시각은 ISO 시각 또는 날짜(회사 시간대 0시)로 받는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class PolicyWorkflowController {
    static final Set<String> READ = Set.of("OWNER", "ADMIN", "MANAGER");
    static final Set<String> DECIDE = Set.of("OWNER", "MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute policyReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/(policies(/[^/]+)?|policy-index)"), "POLICY_READ", READ);
        }

        @Bean
        OpenedRoute policyWriteRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/policies(/[^/]+/versions)?"), "POLICY_WRITE", READ);
        }

        @Bean
        OpenedRoute policyDecideRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/policies/[^/]+/(versions/[^/]+/decision|retire)"), "POLICY_DECIDE", DECIDE);
        }

        @Bean
        OpenedRoute policyApprovalsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/policy-approvals"), "POLICY_DECIDE", DECIDE);
        }
    }

    private final SessionGate gate;
    private final PolicyWorkflow policies;
    private final JdbcTemplate db;

    PolicyWorkflowController(SessionGate gate, PolicyWorkflow policies, JdbcTemplate db) {
        this.gate = gate;
        this.policies = policies;
        this.db = db;
    }

    @GetMapping("/policies")
    ResponseEntity<?> list(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("items", policies.list(staff.organizationId()), "supportedInput", "TEXT"));
    }

    @GetMapping("/policies/{id}")
    ResponseEntity<?> detail(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long policy = SessionGate.id(id);
        Map<String, Object> view = policy == null ? null : policies.detail(staff.organizationId(), policy);
        if (view == null) return SessionGate.error(request, HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND", "볼 수 있는 정책이 없습니다.");
        return ResponseEntity.ok(view);
    }

    @GetMapping("/policy-index")
    ResponseEntity<?> index(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(policies.indexStatus(staff.organizationId()));
    }

    @GetMapping("/policy-approvals")
    ResponseEntity<?> approvals(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, DECIDE);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("items", policies.pendingFor(staff.organizationId(), staff.userId(), staff.role())));
    }

    @PostMapping("/policies")
    ResponseEntity<?> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        String title = text(body, "title");
        if (title == null || title.length() > 160) return SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_TITLE", "제목(1~160자)이 필요합니다.");
        ZoneId zone = zone(staff.organizationId());
        Instant from;
        Instant until;
        try {
            from = when(text(body, "effectiveFrom"), zone);
            until = when(text(body, "effectiveUntil"), zone);
        } catch (DateTimeParseException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_RANGE", "시행 시각은 ISO 시각 또는 YYYY-MM-DD입니다.");
        }
        PolicyWorkflow.Created created = policies.create(staff.organizationId(), staff.userId(), title, text(body, "kind"), raw(body, "body"), from, until);
        return created(request, created);
    }

    @PostMapping("/policies/{id}/versions")
    ResponseEntity<?> draft(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long policy = SessionGate.id(id);
        if (policy == null) return SessionGate.error(request, HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND", "볼 수 있는 정책이 없습니다.");
        ZoneId zone = zone(staff.organizationId());
        Instant from;
        Instant until;
        try {
            from = when(text(body, "effectiveFrom"), zone);
            until = when(text(body, "effectiveUntil"), zone);
        } catch (DateTimeParseException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_RANGE", "시행 시각은 ISO 시각 또는 YYYY-MM-DD입니다.");
        }
        return created(request, policies.draft(staff.organizationId(), staff.userId(), policy, raw(body, "body"), from, until));
    }

    @PostMapping("/policies/{id}/versions/{versionId}/decision")
    ResponseEntity<?> decide(@PathVariable("id") String id, @PathVariable("versionId") String versionId, @RequestBody(required = false) JsonNode body,
                             HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, DECIDE);
        if (staff.denied() != null) return staff.denied();
        Long policy = SessionGate.id(id);
        Long version = SessionGate.id(versionId);
        String decision = text(body, "decision");
        String reason = text(body, "reason");
        if (policy == null || version == null) return SessionGate.error(request, HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND", "볼 수 있는 정책이 없습니다.");
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision은 APPROVE 또는 REJECT입니다.");
        }
        if (reason == null) return SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "사유가 필요합니다.");
        PolicyWorkflow.Decided decided = policies.decide(staff.organizationId(), staff.userId(), staff.role(), policy, version, "APPROVE".equals(decision),
                reason.substring(0, Math.min(300, reason.length())), Instant.now());
        if (decided.failure() == null) return ResponseEntity.ok(decided.version());
        return failure(request, decided.failure());
    }

    @PostMapping("/policies/{id}/retire")
    ResponseEntity<?> retire(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, DECIDE);
        if (staff.denied() != null) return staff.denied();
        Long policy = SessionGate.id(id);
        String reason = text(body, "reason");
        if (policy == null) return SessionGate.error(request, HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND", "볼 수 있는 정책이 없습니다.");
        if (reason == null) return SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "사유가 필요합니다.");
        String failure = policies.retire(staff.organizationId(), staff.userId(), staff.role(), policy, reason);
        if (failure == null) return ResponseEntity.ok(policies.detail(staff.organizationId(), policy));
        return failure(request, failure);
    }

    private static ResponseEntity<?> created(HttpServletRequest request, PolicyWorkflow.Created created) {
        if (created.failure() == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("policyId", Long.toString(created.policyId()));
            body.put("versionId", Long.toString(created.versionId()));
            body.put("status", "DRAFT");
            return ResponseEntity.status(HttpStatus.CREATED).body(body);
        }
        return failure(request, created.failure());
    }

    private static ResponseEntity<?> failure(HttpServletRequest request, String code) {
        return switch (code) {
            case "NOT_FOUND" -> SessionGate.error(request, HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND", "볼 수 있는 정책이 없습니다.");
            case "NOT_APPROVER" -> SessionGate.error(request, HttpStatus.FORBIDDEN, code, "이 유형의 정책 승인자가 아닙니다(사업 정책은 대표, 상담 운영 정책은 CS 팀장).");
            case "SELF_DECISION_FORBIDDEN" -> SessionGate.error(request, HttpStatus.FORBIDDEN, code, "자기가 작성한 판은 결정할 수 없습니다. 다른 승인자를 기다려 주세요.");
            case "INVALID_KIND" -> SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, code, "유형은 BUSINESS 또는 CS_OPERATIONS입니다.");
            case "INVALID_BODY" -> SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, code,
                    "원문 텍스트(1~" + PolicyWorkflow.MAX_BODY + "자)가 필요합니다. PDF·이미지는 아직 지원하지 않습니다.");
            case "INVALID_RANGE" -> SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, code, "시행 시작이 필요하고 끝은 시작보다 뒤여야 합니다.");
            case "DRAFT_EXISTS" -> SessionGate.error(request, HttpStatus.CONFLICT, code, "결정을 기다리는 초안이 이미 있습니다.");
            case "NOTHING_TO_RETIRE" -> SessionGate.error(request, HttpStatus.CONFLICT, code, "폐기할 승인 판이 없습니다.");
            default -> SessionGate.error(request, HttpStatus.CONFLICT, "ALREADY_DECIDED", "이미 결정한 판입니다.");
        };
    }

    private ZoneId zone(long org) {
        return ZoneId.of(db.queryForList("SELECT organization_timezone FROM organization_settings WHERE organization_id = ?", String.class, org)
                .stream().findFirst().orElse("Asia/Seoul"));
    }

    private static Instant when(String text, ZoneId zone) {
        if (text == null) return null;
        if (text.length() == 10) return LocalDate.parse(text).atStartOfDay(zone).toInstant();
        return Instant.parse(text);
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    /** 원문은 앞뒤 공백만 정리하고 줄바꿈·표 모양은 그대로 둔다. */
    private static String raw(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        return body.get(field).asText().strip();
    }
}
