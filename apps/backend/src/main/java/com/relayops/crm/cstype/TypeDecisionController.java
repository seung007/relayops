package com.relayops.crm.cstype;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ax.CsRouteMap;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 상담 유형 제안 보기·직원 확정(설계서 5부 3장 "Java 쪽 예측·확정 기록"). 그림자 예측은 보이지 않고, 확정은 처리 경로를 바꾸지 않는다. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/conversations")
class TypeDecisionController {
    static final Set<String> ROLES = Set.of("MANAGER", "AGENT");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute typeSuggestionRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/conversations/[^/]+/type-suggestion"), "CONVERSATION_TYPE_READ", ROLES);
        }

        @Bean
        OpenedRoute typeDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/conversations/[^/]+/type-decisions"), "CONVERSATION_TYPE_DECIDE", ROLES);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final TypeSuggestions suggestions;
    private final ObjectMapper json;
    private final CsRouteMap routeMap;

    TypeDecisionController(StaffSessions sessions, JdbcTemplate db, TransactionTemplate transaction, TypeSuggestions suggestions, ObjectMapper json,
                           CsRouteMap routeMap) {
        this.routeMap = routeMap;
        this.sessions = sessions;
        this.db = db;
        this.transaction = transaction;
        this.suggestions = suggestions;
        this.json = json;
    }

    record Staff(long organizationId, long userId, long conversationId, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, String id) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, 0, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, 0, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        String role = membership.get().role();
        if (!ROLES.contains(role)) return new Staff(0, 0, 0, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 상담 유형을 다룰 수 없습니다."));
        long org = membership.get().organizationId();
        long user = current.get().staff().id();
        Long conversation = parse(id);
        Map<String, Object> found = conversation == null ? null : db.queryForList(
                "SELECT assigned_user_id FROM conversations WHERE organization_id = ? AND id = ?", org, conversation).stream().findFirst().orElse(null);
        if (found == null || ("AGENT".equals(role) && (found.get("assigned_user_id") == null
                || ((Number) found.get("assigned_user_id")).longValue() != user))) {
            return new Staff(0, 0, 0, error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다."));
        }
        return new Staff(org, user, conversation, null);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record SuggestionView(String conversationId, long sourceRevision, Map<String, Object> suggestion, Map<String, Object> lastDecision,
                          List<Map<String, String>> types) {}

    /** 고를 수 있는 유형(코드·이름). 원본은 Java 유형 표이고 처리 경로는 넣지 않는다. */
    private List<Map<String, String>> types() {
        List<Map<String, String>> list = new java.util.ArrayList<>(new java.util.TreeMap<>(routeMap.types()).values().stream()
                .map(entry -> Map.of("code", entry.code(), "name", entry.name())).toList());
        list.add(Map.of("code", CsRouteMap.UNKNOWN, "name", "모름"));
        return list;
    }

    @GetMapping("/{id}/type-suggestion")
    ResponseEntity<?> view(@PathVariable("id") String id, HttpServletRequest request) {
        Staff staff = staff(request, id);
        if (staff.denied() != null) return staff.denied();
        long revision = suggestions.currentRevision(staff.organizationId(), staff.conversationId());
        Map<String, Object> suggestion = db.queryForList("""
                SELECT id, suggested_type, scores::text AS scores, rejected, reason, model_version FROM ml_predictions
                WHERE organization_id = ? AND conversation_id = ? AND source_revision = ? AND status = 'SUGGESTED'
                ORDER BY id DESC LIMIT 1""", staff.organizationId(), staff.conversationId(), revision).stream()
                .filter(row -> suggestions.suggesting(staff.organizationId(), (String) row.get("model_version"))).findFirst().map(row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("predictionId", String.valueOf(row.get("id")));
            view.put("suggestedType", row.get("suggested_type"));
            view.put("rejected", row.get("rejected"));
            view.put("reason", row.get("reason"));
            view.put("modelVersion", row.get("model_version"));
            // 합성 데모 범위로 켠 회사면 합성 평가 요약(저장값)을 함께 보인다. 운영 품질 달성을 뜻하지 않는다.
            view.put("evaluation", suggestions.scope().flatMap(s -> s.evaluation(staff.organizationId(), (String) row.get("model_version"))).orElse(null));
            try {
                view.put("scores", json.readTree((String) row.get("scores")));
            } catch (Exception e) {
                view.put("scores", null);
            }
            return view;
        }).orElse(null);
        return ResponseEntity.ok(new SuggestionView(Long.toString(staff.conversationId()), revision, suggestion,
                lastDecision(staff.organizationId(), staff.conversationId()), types()));
    }

    @PostMapping("/{id}/type-decisions")
    ResponseEntity<?> decide(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, id);
        if (staff.denied() != null) return staff.denied();
        String type = body == null || !body.hasNonNull("type") ? null : body.get("type").asText().trim();
        if (type == null || !TypeSuggestions.knownType(type) || body.get("sourceRevision") == null || !body.get("sourceRevision").canConvertToLong()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "type(27종 또는 UNKNOWN)과 sourceRevision이 필요합니다.");
        }
        long revision = body.get("sourceRevision").asLong();
        Long predictionId = body.hasNonNull("predictionId") ? parse(body.get("predictionId").asText()) : null;
        if (body.hasNonNull("predictionId") && predictionId == null) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "predictionId가 올바르지 않습니다.");
        String reason = body.hasNonNull("reason") ? body.get("reason").asText().trim() : null;
        return transaction.execute(tx -> {
            db.queryForList("SELECT id FROM conversations WHERE organization_id = ? AND id = ? FOR UPDATE", staff.organizationId(), staff.conversationId());
            long current = suggestions.currentRevision(staff.organizationId(), staff.conversationId());
            if (current != revision) {
                Map<String, Object> stale = ApiErrors.body(request, "STALE_REVISION", "상담에 새 고객 글이 있습니다. 다시 확인해 주세요.");
                stale.put("details", Map.of("sourceRevision", current));
                return ResponseEntity.status(HttpStatus.CONFLICT).body(stale);
            }
            String decision = "MANUAL";
            if (predictionId != null) {
                // 제안을 끈 뒤(회사 범위 SHADOW·모델 차단)에는 이미 저장된 제안도 받아들이지 않는다. 수동 확정은 그대로 된다.
                String suggested = db.queryForList("""
                        SELECT suggested_type, model_version FROM ml_predictions WHERE organization_id = ? AND id = ? AND conversation_id = ? AND source_revision = ?
                          AND status = 'SUGGESTED'""", staff.organizationId(), predictionId, staff.conversationId(), revision)
                        .stream().filter(row -> suggestions.suggesting(staff.organizationId(), (String) row.get("model_version")))
                        .map(row -> (String) row.get("suggested_type")).findFirst().orElse(null);
                if (suggested == null) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "PREDICTION_NOT_APPLICABLE", "이 상담의 현재 제안이 아닙니다.");
                decision = suggested.equals(type) ? "ACCEPTED" : "MODIFIED";
            }
            db.update("""
                    INSERT INTO ml_type_decisions(organization_id, conversation_id, source_revision, decided_type, decision, prediction_id, reason, decided_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", staff.organizationId(), staff.conversationId(), revision, type, decision, predictionId,
                    reason == null || reason.isEmpty() ? null : reason, staff.userId());
            return ResponseEntity.status(HttpStatus.CREATED).body(lastDecision(staff.organizationId(), staff.conversationId()));
        });
    }

    private Map<String, Object> lastDecision(long organizationId, long conversationId) {
        return db.queryForList("""
                SELECT decided_type, decision, prediction_id, source_revision, decided_by, created_at FROM ml_type_decisions
                WHERE organization_id = ? AND conversation_id = ? ORDER BY id DESC LIMIT 1""", organizationId, conversationId).stream().findFirst().map(row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("type", row.get("decided_type"));
            view.put("decision", row.get("decision"));
            view.put("predictionId", row.get("prediction_id") == null ? null : String.valueOf(row.get("prediction_id")));
            view.put("sourceRevision", row.get("source_revision"));
            view.put("decidedBy", String.valueOf(row.get("decided_by")));
            view.put("decidedAt", ((Timestamp) row.get("created_at")).toInstant().toString());
            return view;
        }).orElse(null);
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
