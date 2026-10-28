package com.relayops.crm.flow;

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
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 흐름 기준 조정 주소(흐름 파일 1번 ⑨ 문의 층·흐름 효과 층). 보기는 흐름 결과를 보는 직책(마케팅·대표·운영 관리자)과 CS 팀장(흐름 뒤 문의 쪽만).
 * 문의 층 제안은 CS 팀장(의견 필수), 흐름 효과 검토와 결정은 마케팅 담당자.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/flow-adjustments")
class FlowAdjustmentController {
    static final Set<String> READ = Set.of("MARKETER", "OWNER", "ADMIN", "MANAGER");
    static final Set<String> PROPOSE_INQUIRY = Set.of("MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute flowAdjustmentReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/flow-adjustments(/review)?"), "FLOW_ADJUSTMENT_READ", READ);
        }

        @Bean
        OpenedRoute flowAdjustmentInquiryRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/flow-adjustments/inquiry"), "FLOW_ADJUSTMENT_PROPOSE", PROPOSE_INQUIRY);
        }

        @Bean
        OpenedRoute flowAdjustmentEffectRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/flow-adjustments/effect-review"), "FLOW_ADJUSTMENT_DECIDE", FlowController.MARKETER);
        }

        @Bean
        OpenedRoute flowAdjustmentDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/flow-adjustments/[^/]+/decision"), "FLOW_ADJUSTMENT_DECIDE", FlowController.MARKETER);
        }
    }

    private final SessionGate gate;
    private final FlowAdjustments adjustments;

    FlowAdjustmentController(SessionGate gate, FlowAdjustments adjustments) {
        this.gate = gate;
        this.adjustments = adjustments;
    }

    @GetMapping("/review")
    ResponseEntity<?> review(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Map<String, Object> card = new LinkedHashMap<>(adjustments.review(staff.organizationId(), staff.is("MANAGER"), Instant.now()));
        card.put("templates", AbExperiments.TEMPLATES);
        return ResponseEntity.ok(card);
    }

    @GetMapping
    ResponseEntity<?> list(@RequestParam(name = "status", required = false) String status, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        if (status != null && !Set.of("PROPOSED", "APPROVED", "REJECTED", "STALE").contains(status)) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_STATUS", "status 값을 확인해 주세요.");
        }
        return ResponseEntity.ok(Map.of("items", adjustments.list(staff.organizationId(), status, staff.is("MANAGER"))));
    }

    @PostMapping("/inquiry")
    ResponseEntity<?> proposeInquiry(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, PROPOSE_INQUIRY);
        if (staff.denied() != null) return staff.denied();
        String note = text(body, "note");
        if (note == null) return SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, "NOTE_REQUIRED", "CS 팀장 의견이 필요합니다.");
        FlowAdjustments.Outcome outcome = adjustments.proposeInquiry(staff.organizationId(), staff.userId(), text(body, "changeKind"),
                text(body, "variantTemplate"), note.substring(0, Math.min(1000, note.length())), Instant.now());
        return reply(request, outcome);
    }

    @PostMapping("/effect-review")
    ResponseEntity<?> effectReview(HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, FlowController.MARKETER);
        if (staff.denied() != null) return staff.denied();
        return reply(request, adjustments.reviewEffect(staff.organizationId(), staff.userId(), Instant.now()));
    }

    @PostMapping("/{id}/decision")
    ResponseEntity<?> decide(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, FlowController.MARKETER);
        if (staff.denied() != null) return staff.denied();
        Long adjustment = SessionGate.id(id);
        String decision = text(body, "decision");
        String reason = text(body, "reason");
        if (adjustment == null) return SessionGate.error(request, HttpStatus.NOT_FOUND, "ADJUSTMENT_NOT_FOUND", "볼 수 있는 제안이 없습니다.");
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision은 APPROVE 또는 REJECT입니다.");
        }
        if (reason == null) return SessionGate.error(request, HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED", "사유가 필요합니다.");
        FlowAdjustments.Decided decided = adjustments.decide(staff.organizationId(), adjustment, staff.userId(), "APPROVE".equals(decision),
                reason.substring(0, Math.min(300, reason.length())), Instant.now());
        if (decided.failure() == null) return ResponseEntity.ok(decided.view());
        return switch (decided.failure()) {
            case "NOT_FOUND" -> SessionGate.error(request, HttpStatus.NOT_FOUND, "ADJUSTMENT_NOT_FOUND", "볼 수 있는 제안이 없습니다.");
            case "SELF_DECISION_FORBIDDEN" -> SessionGate.error(request, HttpStatus.FORBIDDEN, "SELF_DECISION_FORBIDDEN", "자기가 낸 제안은 결정할 수 없습니다.");
            case "EXPERIMENT_ALREADY_RUNNING" -> SessionGate.error(request, HttpStatus.CONFLICT, "EXPERIMENT_ALREADY_RUNNING", "진행 중인 문구 A/B가 끝난 뒤 결정해 주세요.");
            case "INVALID_VARIANT" -> SessionGate.error(request, HttpStatus.CONFLICT, "INVALID_VARIANT", "지금 기본 문구와 같거나 쓸 수 없는 문구입니다.");
            default -> SessionGate.error(request, HttpStatus.CONFLICT, "ALREADY_DECIDED", "이미 결정한 제안입니다.");
        };
    }

    private static ResponseEntity<?> reply(HttpServletRequest request, FlowAdjustments.Outcome outcome) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", outcome.status());
        body.put("adjustmentId", outcome.adjustmentId() == null ? null : Long.toString(outcome.adjustmentId()));
        return switch (outcome.status()) {
            case "PROPOSED" -> ResponseEntity.status(HttpStatus.CREATED).body(body);
            case "OBSERVING", "NO_PROPOSAL" -> ResponseEntity.ok(body);
            case "INVALID_CHANGE", "INVALID_VARIANT" -> SessionGate.error(request, HttpStatus.BAD_REQUEST, outcome.status(), "바꿀 내용을 확인해 주세요.");
            case "INSUFFICIENT_SAMPLE" -> SessionGate.error(request, HttpStatus.CONFLICT, outcome.status(),
                    "단계마다 접수 고객이 " + FlowAdjustments.MIN_ACCEPTED_PER_STEP + "명 이상일 때 제안할 수 있습니다(지금은 관측 중).");
            case "OPEN_PROPOSAL_EXISTS" -> SessionGate.error(request, HttpStatus.CONFLICT, outcome.status(), "결정을 기다리는 제안이 이미 있습니다.");
            default -> SessionGate.error(request, HttpStatus.CONFLICT, outcome.status(), "이미 1단계로 보내고 있습니다.");
        };
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }
}
