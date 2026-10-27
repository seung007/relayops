package com.relayops.crm.risk;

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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 직원 확인 위험 근거 주소(부록 B-8 "직원 확인 위험 근거와 회복 근거 갱신 첫 구현"). 역할은 3부 1장 "고객 의견 분류 고치기"를 따른다:
 * CS 팀장은 회사 범위, CS·고객경험 담당자는 담당 상담만. 근거 취소는 CS 팀장만. 모두 CSRF·감사 기록.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/risk-evidence")
class RiskEvidenceController {
    static final Set<String> CONFIRM = Set.of("MANAGER", "AGENT");
    static final Set<String> CANCEL = Set.of("MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute riskReinquiryRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/risk-evidence/reinquiries"), "RISK_EVIDENCE_CONFIRM", CONFIRM);
        }

        @Bean
        OpenedRoute riskSevereOpinionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/risk-evidence/severe-opinions"), "RISK_EVIDENCE_CONFIRM", CONFIRM);
        }

        @Bean
        OpenedRoute riskCancellationRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/risk-evidence/cancellations"), "RISK_EVIDENCE_CANCEL", CANCEL);
        }
    }

    private final StaffSessions sessions;
    private final RiskEvidenceService evidence;
    private final CustomerStateService states;

    RiskEvidenceController(StaffSessions sessions, RiskEvidenceService evidence, CustomerStateService states) {
        this.sessions = sessions;
        this.evidence = evidence;
        this.states = states;
    }

    record Staff(long organizationId, long userId, String role, ResponseEntity<?> denied) {}

    @PostMapping("/reinquiries")
    ResponseEntity<?> reinquiry(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, CONFIRM);
        if (staff.denied() != null) return staff.denied();
        Long previous = id(body, "previousConversationId");
        Long next = id(body, "newConversationId");
        if (previous == null || next == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "previousConversationId와 newConversationId가 필요합니다.");
        if ("AGENT".equals(staff.role()) && !evidence.assignedTo(staff.organizationId(), previous, staff.userId())
                && !evidence.assignedTo(staff.organizationId(), next, staff.userId())) {
            return error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다.");
        }
        return respond(request, evidence.confirmReinquiry(staff.organizationId(), previous, next, text(body, "reason"), staff.userId()));
    }

    @PostMapping("/severe-opinions")
    ResponseEntity<?> severeOpinion(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, CONFIRM);
        if (staff.denied() != null) return staff.denied();
        Long observation = id(body, "observationId");
        if (observation == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "observationId와 severity(HIGH·CRITICAL)가 필요합니다.");
        if ("AGENT".equals(staff.role())) {
            Long conversation = evidence.opinionConversation(staff.organizationId(), observation);
            if (conversation == null || !evidence.assignedTo(staff.organizationId(), conversation, staff.userId())) {
                return error(request, HttpStatus.NOT_FOUND, "OPINION_NOT_FOUND", "볼 수 있는 고객 의견이 없습니다.");
            }
        }
        return respond(request, evidence.confirmSevereOpinion(staff.organizationId(), observation, text(body, "severity"), text(body, "reason"),
                staff.userId()));
    }

    @PostMapping("/cancellations")
    ResponseEntity<?> cancel(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, CANCEL);
        if (staff.denied() != null) return staff.denied();
        Long customer = id(body, "customerId");
        String reason = text(body, "reason");
        if (customer == null || text(body, "condition") == null || text(body, "sourceRef") == null || reason == null || reason.isBlank()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "customerId·condition·sourceRef·reason이 필요합니다.");
        }
        if (!states.customerExists(staff.organizationId(), customer)) return error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
        return respond(request, evidence.cancel(staff.organizationId(), customer, text(body, "condition"), text(body, "sourceRef"), reason.trim(),
                staff.userId()));
    }

    private ResponseEntity<?> respond(HttpServletRequest request, RiskEvidenceService.Recorded recorded) {
        if (recorded.failure() != null) {
            return switch (recorded.failure()) {
                case NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, "NOT_FOUND", "볼 수 있는 상담이나 의견이 없습니다.");
                case NOT_SAME_CUSTOMER -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "NOT_SAME_CUSTOMER", "두 상담의 고객이 다릅니다.");
                case PREVIOUS_NOT_CLOSED -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "PREVIOUS_NOT_CLOSED", "이전 상담이 종료되지 않았습니다.");
                case OUTSIDE_REINQUIRY_WINDOW -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "OUTSIDE_REINQUIRY_WINDOW",
                        "새 문의가 이전 상담 종료 뒤 7일 안에 시작하지 않았습니다.");
                case OPINION_DISMISSED -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "OPINION_DISMISSED", "의견 아님으로 처리된 조각입니다.");
                case OPINION_NOT_IN_CONVERSATION -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, "OPINION_NOT_IN_CONVERSATION",
                        "상담에 속하지 않은 의견은 관계 위험 근거가 되지 않습니다.");
                case INVALID_SEVERITY -> error(request, HttpStatus.BAD_REQUEST, "INVALID_SEVERITY", "확인한 심각도는 HIGH 또는 CRITICAL이어야 합니다.");
                case EVIDENCE_NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, "EVIDENCE_NOT_FOUND", "취소할 근거가 없습니다.");
                case ALREADY_CANCELLED -> error(request, HttpStatus.CONFLICT, "ALREADY_CANCELLED", "이미 취소한 근거입니다.");
            };
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("customerId", Long.toString(recorded.customerId()));
        view.put("conversationId", Long.toString(recorded.conversationId()));
        view.put("condition", recorded.condition());
        view.put("sourceRef", recorded.sourceRef());
        view.put("action", recorded.action());
        view.put("experiencedAt", recorded.experiencedAt() == null ? null : recorded.experiencedAt().toString());
        view.put("created", recorded.created());
        view.put("severeReviewTaskId", recorded.severeReviewTaskId() == null ? null : Long.toString(recorded.severeReviewTaskId()));
        return ResponseEntity.status(recorded.created() ? HttpStatus.CREATED : HttpStatus.OK).body(view);
    }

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

    private static Long id(JsonNode body, String field) {
        String value = text(body, field);
        if (value == null) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String text(JsonNode body, String field) {
        return body == null || !body.hasNonNull(field) ? null : body.get(field).asText();
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
