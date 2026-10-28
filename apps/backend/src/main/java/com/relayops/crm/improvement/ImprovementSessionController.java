package com.relayops.crm.improvement;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.state.CrmProfile;
import com.relayops.improvement.ImprovementService;
import com.relayops.improvement.LineageService;
import com.relayops.improvement.OutcomeService;
import com.relayops.issue.IssueService;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 기존 개선 기능을 세션 신원으로 잇는 주소(부록 B-8 "기존 개선 계보 연결 첫 구현"). 역할은 설계서 3부 1장 "개선 과제"·"반복 문제 확정"으로 먼저 거르고,
 * 본문 검사·상태 전이는 기존 서비스가 한다. 운영 관리자는 "별도 매핑 검토"라 닫는다. 옛 머리글 주소와 겹치지 않게 /crm/ 아래에 둔다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class ImprovementSessionController {
    static final Set<String> ISSUE_READ = Set.of("OWNER", "MANAGER", "PLANNER");
    static final Set<String> ISSUE_DECIDE = Set.of("MANAGER");
    static final Set<String> PROPOSAL_WRITE = Set.of("MANAGER", "PLANNER");
    /** 결정하는 팀장은 승인 요청을 하지 않는다(기존 규칙 유지). */
    static final Set<String> PROPOSAL_REQUEST = Set.of("PLANNER");
    static final Set<String> PROPOSAL_DECIDE = Set.of("OWNER", "MANAGER", "PLANNER");
    static final Set<String> ACTION_WRITE = Set.of("MANAGER", "PLANNER");
    static final Set<String> LINEAGE_READ = Set.of("OWNER", "MANAGER", "PLANNER");
    /** 승인 화면의 판단 재료(담당 후보·기획자 승인 설정·합성 여부)는 결정하거나 과제를 다루는 역할이 읽는다. */
    static final Set<String> DECISION_CONTEXT = Set.of("OWNER", "MANAGER", "PLANNER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean OpenedRoute crmIssueListRoute() { return new OpenedRoute("GET", Pattern.compile("/api/console/crm/issues"), "ISSUE_READ", ISSUE_READ); }
        @Bean OpenedRoute crmIssueViewRoute() { return new OpenedRoute("GET", Pattern.compile("/api/console/crm/issues/[^/]+"), "ISSUE_READ", ISSUE_READ); }
        @Bean OpenedRoute crmIssueInquiryRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/issues/[^/]+/inquiry-links"), "ISSUE_INQUIRY_LINK", ISSUE_DECIDE);
        }
        @Bean OpenedRoute crmIssueDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/issues/[^/]+/decision"), "ISSUE_DECIDE", ISSUE_DECIDE);
        }
        @Bean OpenedRoute crmProposalCreateRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/issues/[^/]+/proposals"), "PROPOSAL_WRITE", PROPOSAL_WRITE);
        }
        @Bean OpenedRoute crmProposalRequestRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/proposals/[^/]+/approval-requests"), "PROPOSAL_REQUEST", PROPOSAL_REQUEST);
        }
        @Bean OpenedRoute crmProposalDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/proposals/[^/]+/decision"), "PROPOSAL_DECIDE", PROPOSAL_DECIDE);
        }
        @Bean OpenedRoute crmActionStatusRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/improvement-actions/[^/]+/status"), "IMPROVEMENT_ACTION_WRITE", ACTION_WRITE);
        }
        @Bean OpenedRoute crmActionOutcomeRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/improvement-actions/[^/]+/outcome"), "IMPROVEMENT_ACTION_WRITE", ACTION_WRITE);
        }
        @Bean OpenedRoute crmLineageRoute() { return new OpenedRoute("GET", Pattern.compile("/api/console/crm/lineage"), "LINEAGE_READ", LINEAGE_READ); }
        @Bean OpenedRoute crmIssueDetectionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/issue-detections"), "ISSUE_DETECT", ISSUE_DECIDE);
        }
        @Bean OpenedRoute crmProposalReportRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/proposals/[^/]+/report"), "IMPROVEMENT_REPORT_READ", LINEAGE_READ);
        }
        @Bean OpenedRoute crmDecisionContextRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/improvement-decision-context"), "IMPROVEMENT_DECISION_CONTEXT", DECISION_CONTEXT);
        }

        /** 기획 담당자의 개선 제안 결정은 회사가 켰을 때만 /me에 보인다(서버의 plannerCanApprove 조건과 같음). 주소 검사는 서비스가 한다. */
        @Bean com.relayops.security.CapabilityCondition plannerDecisionCondition(ImprovementService improvements) {
            return (capability, role, organizationId) -> !("PROPOSAL_DECIDE".equals(capability) && "PLANNER".equals(role))
                    || improvements.plannerCanApprove(organizationId);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final IssueService issues;
    private final ImprovementService improvements;
    private final OutcomeService outcomes;
    private final LineageService lineage;

    ImprovementSessionController(StaffSessions sessions, JdbcTemplate db, IssueService issues, ImprovementService improvements, OutcomeService outcomes,
                                 LineageService lineage) {
        this.sessions = sessions;
        this.db = db;
        this.issues = issues;
        this.improvements = improvements;
        this.outcomes = outcomes;
        this.lineage = lineage;
    }

    record Staff(long organizationId, long userId, String role, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, null, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) return new Staff(0, 0, null, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        return new Staff(membership.get().organizationId(), current.get().staff().id(), membership.get().role(), null);
    }

    /** 지난 판단 기준 시각을 받아도 되는 허용 오차. 실제 회사는 지금(이 오차 안)만, 합성 회사만 과거를 고를 수 있다. */
    static final java.time.Duration PAST_TOLERANCE = java.time.Duration.ofMinutes(10);

    /**
     * 과거 판단 기준 시각은 합성 회사에서만 받는다(설계서 부록 B-8 "개선 업무 화면 완주 보강"의 결과 단계 재현). 실제 회사가 지난 시각을 보내면 422.
     * 형식 오류·미래 시각 거절은 서비스가 그대로 한다.
     */
    private ResponseEntity<?> pastAsOfRefused(HttpServletRequest request, long organizationId, String text) {
        if (text == null || outcomes.syntheticOrganization(organizationId)) return null;
        java.time.Instant at;
        try {
            at = java.time.OffsetDateTime.parse(text).toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
        if (!at.isBefore(java.time.Instant.now().minus(PAST_TOLERANCE))) return null;
        return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "PAST_AS_OF_SYNTHETIC_ONLY", "지난 판단 기준 시각은 합성 회사에서만 고를 수 있습니다.");
    }

    /** 반복 문제 탐지(기존 IssueService.detect). asOf 필수, preview면 저장하지 않음. 규칙·기간·원천·중복 처리는 서비스 그대로. */
    @PostMapping("/issue-detections")
    ResponseEntity<?> detect(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, ISSUE_DECIDE);
        if (staff.denied() != null) return staff.denied();
        boolean preview = body != null && body.hasNonNull("preview") && body.get("preview").asBoolean();
        ResponseEntity<?> past = pastAsOfRefused(request, staff.organizationId(), body == null ? null : text(body, "asOf"));
        if (past != null) return past;
        return ResponseEntity.ok(issues.detect(staff.organizationId(), staff.userId(), body == null ? null : text(body, "asOf"), preview));
    }

    /** 승인된 제안의 보고서(기존 ImprovementService.report). 기획 담당자에게는 원문 발췌를 가린다. */
    @GetMapping("/proposals/{id}/report")
    ResponseEntity<?> report(@PathVariable("id") long id, HttpServletRequest request) {
        Staff staff = staff(request, LINEAGE_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(improvements.report(staff.organizationId(), staff.userId(), id));
    }

    /**
     * 승인 화면의 판단 재료. 담당 후보는 서비스가 받는 담당 역할 중 세션 화면에서 과제를 진행할 수 있는 역할(팀장·기획자)만 고른다.
     * 합성 회사면 화면이 과거 판단 기준 시각을 입력하게 한다(서버의 미래 asOf 거절·28~90일·성숙 기간은 그대로).
     */
    @GetMapping("/improvement-decision-context")
    ResponseEntity<?> decisionContext(HttpServletRequest request) {
        Staff staff = staff(request, DECISION_CONTEXT);
        if (staff.denied() != null) return staff.denied();
        List<Map<String, Object>> owners = db.query("""
                SELECT m.user_id, u.display_name, m.role FROM organization_members m JOIN users u ON u.id = m.user_id
                WHERE m.organization_id = ? AND m.role = ANY (?) ORDER BY m.role, u.display_name, m.user_id""", (rs, n) -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("userId", Long.toString(rs.getLong("user_id")));
            row.put("displayName", rs.getString("display_name"));
            row.put("role", rs.getString("role"));
            return row;
        }, staff.organizationId(), ImprovementService.OWNER_ROLES.stream().filter(ACTION_WRITE::contains).toArray(String[]::new));
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("ownerCandidates", owners);
        body.put("plannerCanApprove", improvements.plannerCanApprove(staff.organizationId()));
        body.put("syntheticData", outcomes.syntheticOrganization(staff.organizationId()));
        body.put("outcomeMaturationDays", db.queryForList("SELECT outcome_maturation_days FROM organization_settings WHERE organization_id = ?", Integer.class,
                staff.organizationId()).stream().findFirst().orElse(30));
        return ResponseEntity.ok(body);
    }

    @GetMapping("/issues")
    ResponseEntity<?> list(@RequestParam(name = "status", required = false) String status, HttpServletRequest request) {
        Staff staff = staff(request, ISSUE_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(issues.list(staff.organizationId(), staff.userId(), status, 0, 50));
    }

    @GetMapping("/issues/{id}")
    ResponseEntity<?> view(@PathVariable("id") long id, HttpServletRequest request) {
        Staff staff = staff(request, ISSUE_READ);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(issues.get(staff.organizationId(), staff.userId(), id));
    }

    /** 흐름 메시지와 직원 확인으로 연결된 상담만 반복 문제(후보·확정)의 근거로 잇는다. 문의를 불만으로 확정하지 않는다. */
    @PostMapping("/issues/{id}/inquiry-links")
    ResponseEntity<?> linkInquiry(@PathVariable("id") long id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, ISSUE_DECIDE);
        if (staff.denied() != null) return staff.denied();
        Long conversation = body == null || !body.hasNonNull("conversationId") ? null : parse(body.get("conversationId").asText());
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        if (conversation == null || reason.isEmpty()) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "conversationId와 reason이 필요합니다.");
        String issueStatus = db.queryForList("SELECT status FROM issues WHERE organization_id = ? AND id = ?", String.class, staff.organizationId(), id)
                .stream().findFirst().orElse(null);
        if (issueStatus == null) return error(request, HttpStatus.NOT_FOUND, "NOT_FOUND", "반복 문제를 찾을 수 없습니다.");
        if (!Set.of("CANDIDATE", "CONFIRMED").contains(issueStatus)) {
            return error(request, HttpStatus.CONFLICT, "ISSUE_NOT_OPEN", "후보·확정 상태의 반복 문제에만 이을 수 있습니다.");
        }
        Long messageLink = db.queryForList("SELECT id FROM crm_conversation_message_links WHERE organization_id = ? AND conversation_id = ?", Long.class,
                staff.organizationId(), conversation).stream().findFirst().orElse(null);
        if (messageLink == null) {
            return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "INQUIRY_NOT_LINKED", "흐름 메시지와 직원 확인으로 연결된 문의만 이을 수 있습니다.");
        }
        int inserted = db.update("""
                INSERT INTO issue_inquiry_links(organization_id, issue_id, conversation_id, message_link_id, linked_by, reason) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (organization_id, issue_id, conversation_id) DO NOTHING""", staff.organizationId(), id, conversation, messageLink, staff.userId(), reason);
        if (inserted == 0) return error(request, HttpStatus.CONFLICT, "ALREADY_LINKED", "이미 이은 문의입니다.");
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'ISSUE', ?, 'ISSUE_INQUIRY_LINKED', 'USER', ?, ?)""", staff.organizationId(), id, staff.userId(),
                ("상담 " + conversation + " · " + reason).substring(0, Math.min(300, ("상담 " + conversation + " · " + reason).length())));
        return ResponseEntity.status(HttpStatus.CREATED).body(issues.get(staff.organizationId(), staff.userId(), id));
    }

    @PostMapping("/issues/{id}/decision")
    ResponseEntity<?> decideIssue(@PathVariable("id") long id, @RequestBody JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, ISSUE_DECIDE);
        if (staff.denied() != null) return staff.denied();
        ResponseEntity<?> past = pastAsOfRefused(request, staff.organizationId(), text(body, "decidedAsOf"));
        if (past != null) return past;
        return ResponseEntity.ok(issues.decide(staff.organizationId(), staff.userId(), id, text(body, "decision"), text(body, "reason"), text(body, "decidedAsOf")));
    }

    @PostMapping("/issues/{id}/proposals")
    ResponseEntity<?> propose(@PathVariable("id") long id, @RequestBody JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, PROPOSAL_WRITE);
        if (staff.denied() != null) return staff.denied();
        List<String> drivers = new ArrayList<>();
        if (body.has("ltvDrivers")) body.get("ltvDrivers").forEach(d -> drivers.add(d.asText()));
        ImprovementService.Content content = new ImprovementService.Content(text(body, "problem"), text(body, "scope"), text(body, "rootCauseHypothesis"),
                text(body, "proposedAction"), drivers, text(body, "businessImpactHypothesis"), text(body, "metricCode"));
        return ResponseEntity.status(HttpStatus.CREATED).body(improvements.propose(staff.organizationId(), staff.userId(), id, content, null, null));
    }

    @PostMapping("/proposals/{id}/approval-requests")
    ResponseEntity<?> requestApproval(@PathVariable("id") long id, HttpServletRequest request) {
        Staff staff = staff(request, PROPOSAL_REQUEST);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(improvements.requestApproval(staff.organizationId(), staff.userId(), id));
    }

    @PostMapping("/proposals/{id}/decision")
    ResponseEntity<?> decideProposal(@PathVariable("id") long id, @RequestBody JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, PROPOSAL_DECIDE);
        if (staff.denied() != null) return staff.denied();
        ResponseEntity<?> past = pastAsOfRefused(request, staff.organizationId(), text(body, "asOf"));
        if (past != null) return past;
        List<String> secondary = new ArrayList<>();
        if (body.has("secondaryTargets")) body.get("secondaryTargets").forEach(t -> secondary.add(t.asText()));
        ImprovementService.Approval approval = new ImprovementService.Approval(text(body, "decision"), text(body, "reason"),
                body.hasNonNull("ownerId") ? parse(body.get("ownerId").asText()) : null, text(body, "primaryTarget"), secondary, text(body, "metricCode"),
                body.hasNonNull("periodDays") ? body.get("periodDays").asInt() : null, text(body, "measureFrom"), text(body, "asOf"));
        return ResponseEntity.ok(improvements.decide(staff.organizationId(), staff.userId(), id, approval));
    }

    @PostMapping("/improvement-actions/{id}/status")
    ResponseEntity<?> actionStatus(@PathVariable("id") long id, @RequestBody JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, ACTION_WRITE);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(improvements.actionStatus(staff.organizationId(), staff.userId(), id, text(body, "status"), text(body, "reason")));
    }

    @PostMapping("/improvement-actions/{id}/outcome")
    ResponseEntity<?> outcome(@PathVariable("id") long id, @RequestBody JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, ACTION_WRITE);
        if (staff.denied() != null) return staff.denied();
        ResponseEntity<?> past = pastAsOfRefused(request, staff.organizationId(), text(body, "asOf"));
        if (past != null) return past;
        return ResponseEntity.ok(outcomes.record(staff.organizationId(), staff.userId(), id, text(body, "asOf"), text(body, "externalFactors"),
                text(body, "limitations")));
    }

    @GetMapping("/lineage")
    ResponseEntity<?> lineage(@RequestParam("from") String from, @RequestParam("id") long id, HttpServletRequest request) {
        Staff staff = staff(request, LINEAGE_READ);
        if (staff.denied() != null) return staff.denied();
        Map<String, Object> view = lineage.lineage(staff.organizationId(), staff.userId(), from, id);
        return ResponseEntity.ok(view);
    }

    private static String text(JsonNode body, String field) {
        return body == null || !body.hasNonNull(field) ? null : body.get(field).asText();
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
