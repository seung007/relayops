package com.relayops.crm.caution;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.session.SessionGate;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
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

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 주의 표시·재검토·해제와 인수인계의 세션 주소(설계서 부록 B-3). 등록·재검토·해제·인수인계는 CS 팀장만. 읽기는 상담을 다루는 역할(대표·운영 관리자·
 * CS 팀장·근거가 있는 담당자). 마케팅·기획 담당자에게는 보이지 않고, 고객 응답에는 어떤 경로로도 싣지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class CautionController {
    static final Set<String> READ = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");
    static final Set<String> MANAGE = Set.of("MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute cautionReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/customers/[^/]+/caution"), "CAUTION_READ", READ);
        }

        @Bean
        OpenedRoute cautionSetRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/customers/[^/]+/caution"), "CAUTION_MANAGE", MANAGE);
        }

        @Bean
        OpenedRoute cautionChangeRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/customers/[^/]+/caution/[^/]+/(review|release)"), "CAUTION_MANAGE", MANAGE);
        }

        @Bean
        OpenedRoute cautionReviewsRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/caution-reviews"), "CAUTION_MANAGE", MANAGE);
        }

        @Bean
        OpenedRoute handoffRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/conversations/[^/]+/handoff"), "CONVERSATION_HANDOFF", MANAGE);
        }

        @Bean
        OpenedRoute handoffReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/conversations/[^/]+/handoffs"), "CONVERSATION_READ", READ);
        }
    }

    private final SessionGate gate;
    private final CautionService cautions;
    private final HandoffService handoffs;
    private final CustomerStateService states;
    private final JdbcTemplate db;

    CautionController(SessionGate gate, CautionService cautions, HandoffService handoffs, CustomerStateService states, JdbcTemplate db) {
        this.gate = gate;
        this.cautions = cautions;
        this.handoffs = handoffs;
        this.states = states;
        this.db = db;
    }

    @GetMapping("/customers/{id}/caution")
    ResponseEntity<?> read(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long customer = visibleCustomer(staff, id);
        if (customer == null) return customerNotFound(request);
        return ResponseEntity.ok(cautions.summary(staff.organizationId(), customer));
    }

    @PostMapping("/customers/{id}/caution")
    ResponseEntity<?> set(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long customer = visibleCustomer(staff, id);
        if (customer == null) return customerNotFound(request);
        if (body == null) return invalid(request);
        LocalDate due;
        try {
            due = text(body, "reviewDueOn") == null ? null : LocalDate.parse(text(body, "reviewDueOn"));
        } catch (DateTimeParseException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "CAUTION_REVIEW_DATE_INVALID", "재검토 예정일 형식은 YYYY-MM-DD입니다.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(cautions.set(staff.organizationId(), staff.userId(), customer, new CautionService.SetRequest(
                text(body, "reasonCode"), SessionGate.id(text(body, "evidenceConversationId")), text(body, "description"),
                SessionGate.id(text(body, "protectedUserId")), due)));
    }

    @PostMapping("/customers/{id}/caution/{flagId}/review")
    ResponseEntity<?> review(@PathVariable("id") String id, @PathVariable("flagId") String flagId, @RequestBody(required = false) JsonNode body,
                             HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long customer = visibleCustomer(staff, id);
        Long flag = SessionGate.id(flagId);
        if (customer == null || flag == null) return customerNotFound(request);
        if (body == null || !body.hasNonNull("rowVersion")) return invalid(request);
        return ResponseEntity.ok(cautions.review(staff.organizationId(), staff.userId(), customer, flag, body.get("rowVersion").asLong(), text(body, "note")));
    }

    @PostMapping("/customers/{id}/caution/{flagId}/release")
    ResponseEntity<?> release(@PathVariable("id") String id, @PathVariable("flagId") String flagId, @RequestBody(required = false) JsonNode body,
                              HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long customer = visibleCustomer(staff, id);
        Long flag = SessionGate.id(flagId);
        if (customer == null || flag == null) return customerNotFound(request);
        if (body == null || !body.hasNonNull("rowVersion")) return invalid(request);
        return ResponseEntity.ok(cautions.release(staff.organizationId(), staff.userId(), customer, flag, body.get("rowVersion").asLong(), text(body, "reason")));
    }

    /** CS 팀장의 재검토 할 일: 예정일이 오늘이거나 지난 활성 표시. 회복 작업을 만들지 않고 표시 자체의 예정일로 고른다. */
    @GetMapping("/caution-reviews")
    ResponseEntity<?> dueReviews(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        return ResponseEntity.ok(Map.of("items", cautions.dueReviews(staff.organizationId())));
    }

    @PostMapping("/conversations/{id}/handoff")
    ResponseEntity<?> handoff(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, MANAGE);
        if (staff.denied() != null) return staff.denied();
        Long conversation = SessionGate.id(id);
        if (conversation == null) return conversationNotFound(request);
        if (body == null) return invalid(request);
        return ResponseEntity.ok(handoffs.handoff(staff.organizationId(), staff.userId(), conversation, new HandoffService.Request(
                SessionGate.id(text(body, "toUserId")), text(body, "reason"), text(body, "request"), text(body, "doneSoFar"),
                text(body, "cautions"), text(body, "evidenceRefs"))));
    }

    @GetMapping("/conversations/{id}/handoffs")
    ResponseEntity<?> handoffList(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long conversation = SessionGate.id(id);
        Long customer = conversation == null ? null : db.queryForList("SELECT customer_id FROM conversations WHERE organization_id = ? AND id = ?",
                Long.class, staff.organizationId(), conversation).stream().findFirst().orElse(null);
        if (customer == null || (staff.is("AGENT") && !states.agentHasBasis(staff.organizationId(), customer, staff.userId()))) {
            return conversationNotFound(request);
        }
        return ResponseEntity.ok(Map.of("items", handoffs.list(staff.organizationId(), conversation)));
    }

    /** 같은 회사의 고객, 담당자는 그 고객 근거(담당 상담·진행 중 작업)가 있을 때만. */
    private Long visibleCustomer(SessionGate.Staff staff, String id) {
        Long customer = SessionGate.id(id);
        if (customer == null || !states.customerExists(staff.organizationId(), customer)) return null;
        if (staff.is("AGENT") && !states.agentHasBasis(staff.organizationId(), customer, staff.userId())) return null;
        return customer;
    }

    private static String text(JsonNode body, String field) {
        return body.hasNonNull(field) ? body.get(field).asText() : null;
    }

    private static ResponseEntity<?> invalid(HttpServletRequest request) {
        return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 본문이 맞지 않습니다.");
    }

    private static ResponseEntity<?> customerNotFound(HttpServletRequest request) {
        return SessionGate.error(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
    }

    private static ResponseEntity<?> conversationNotFound(HttpServletRequest request) {
        return SessionGate.error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다.");
    }
}
