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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 흐름 메시지 → 문의 연결(부록 B-8 "흐름 메시지 → 문의 연결 첫 구현"). 직원이 확인한 참조만 저장하고 서버가 회사·고객·메시지 종류·시각을 검증한다.
 * 시간이 가깝다는 이유로 추정 연결하지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/conversations")
class MessageLinkController {
    static final Set<String> ROLES = Set.of("MANAGER", "AGENT");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute messageLinkRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/conversations/[^/]+/message-link"), "CONVERSATION_MESSAGE_LINK", ROLES);
        }
    }

    private final StaffSessions sessions;
    private final JdbcTemplate db;

    MessageLinkController(StaffSessions sessions, JdbcTemplate db) {
        this.sessions = sessions;
        this.db = db;
    }

    @PostMapping("/{id}/message-link")
    ResponseEntity<?> link(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        if (!ROLES.contains(role)) return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 문의를 연결할 수 없습니다.");
        long org = membership.get().organizationId();
        long user = current.get().staff().id();
        Long conversation = parse(id);
        Map<String, Object> found = conversation == null ? null : db.queryForList("""
                SELECT customer_id, assigned_user_id, created_at FROM conversations WHERE organization_id = ? AND id = ?""", org, conversation)
                .stream().findFirst().orElse(null);
        if (found == null || ("AGENT".equals(role) && !Long.valueOf(user).equals(found.get("assigned_user_id") == null ? null
                : ((Number) found.get("assigned_user_id")).longValue()))) {
            return error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다.");
        }
        Long attempt = body == null || !body.hasNonNull("messageAttemptId") ? null : parse(body.get("messageAttemptId").asText());
        String reason = body == null || !body.hasNonNull("reason") ? null : body.get("reason").asText().trim();
        if (attempt == null || reason == null || reason.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "messageAttemptId와 reason이 필요합니다.");
        }
        Map<String, Object> message = db.queryForList("""
                SELECT m.enrollment_id, m.step FROM crm_message_attempts m
                WHERE m.organization_id = ? AND m.id = ? AND m.customer_id = ? AND m.purpose = 'ADVERTISING' AND m.enrollment_id IS NOT NULL
                  AND m.status IN ('ACCEPTED', 'UNKNOWN') AND m.attempted_at < ?""", org, attempt, found.get("customer_id"), found.get("created_at"))
                .stream().findFirst().orElse(null);
        if (message == null) return error(request, HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_LINK_INVALID", "이 상담에 연결할 수 있는 메시지가 아닙니다.");
        try {
            db.update("""
                    INSERT INTO crm_conversation_message_links(organization_id, conversation_id, message_attempt_id, enrollment_id, step, basis, linked_by, reason)
                    VALUES (?, ?, ?, ?, ?, 'STAFF_CONFIRMED', ?, ?)""", org, conversation, attempt, message.get("enrollment_id"), message.get("step"), user, reason);
        } catch (DuplicateKeyException e) {
            return error(request, HttpStatus.CONFLICT, "ALREADY_LINKED", "이미 메시지에 연결된 상담입니다.");
        }
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'CONVERSATION', ?, 'FLOW_MESSAGE_LINKED', 'USER', ?, ?)""", org, conversation, user,
                reason.substring(0, Math.min(300, reason.length())));
        return ResponseEntity.ok(Map.of("conversationId", Long.toString(conversation), "messageAttemptId", Long.toString(attempt),
                "enrollmentId", String.valueOf(message.get("enrollment_id")), "step", message.get("step"), "basis", "STAFF_CONFIRMED"));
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
