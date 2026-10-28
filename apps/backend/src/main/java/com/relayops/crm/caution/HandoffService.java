package com.relayops.crm.caution;

import com.relayops.api.ApiException;
import com.relayops.conversation.ConversationService;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 인수인계(설계서 부록 B-3, 2부 블랙 고객 이관 표). CS 팀장이 사유·요청사항·지금까지 처리·주의사항·근거를 남기고 상담 담당을 바꾼다.
 * 내부 메모(기존 상담 메시지의 내부 표시) 한 줄 + 구조화된 행 + 기존 담당 배정을 한 트랜잭션으로 한다. 받는 사람이 없으면 팀장 대기열로 돌린다.
 * 받는 사람 규칙은 기존 배정 그대로(배정 가능한 상담 담당자), 활성 주의 표시의 보호 대상 직원에게는 넘기지 않는다. 숙련도는 추정하지 않고 팀장이 고른다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class HandoffService {
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ConversationService conversations;
    private final CautionService cautions;

    public HandoffService(JdbcTemplate db, TransactionTemplate transaction, ConversationService conversations, CautionService cautions) {
        this.db = db;
        this.transaction = transaction;
        this.conversations = conversations;
        this.cautions = cautions;
    }

    public record Request(Long toUserId, String reason, String request, String doneSoFar, String cautions, String evidenceRefs) {}

    public Map<String, Object> handoff(long organizationId, long actorId, long conversationId, Request body) {
        String reason = required(body.reason(), "HANDOFF_REASON_REQUIRED", "인계 사유가 필요합니다.");
        String request = required(body.request(), "HANDOFF_REQUEST_REQUIRED", "요청사항이 필요합니다.");
        String done = required(body.doneSoFar(), "HANDOFF_DONE_REQUIRED", "지금까지 처리한 내용이 필요합니다.");
        String notes = optional(body.cautions());
        String refs = optional(body.evidenceRefs());
        return transaction.execute(status -> {
            Map<String, Object> current = db.queryForList("SELECT customer_id, assigned_user_id FROM conversations WHERE organization_id = ? AND id = ?",
                    organizationId, conversationId).stream().findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다."));
            long customer = ((Number) current.get("customer_id")).longValue();
            requireNotProtected(organizationId, customer, body.toUserId());
            StringBuilder note = new StringBuilder("[인수인계] 사유: ").append(reason).append("\n요청사항: ").append(request)
                    .append("\n지금까지 처리: ").append(done);
            if (notes != null) note.append("\n주의사항: ").append(notes);
            if (refs != null) note.append("\n근거: ").append(refs);
            conversations.addAgentMessage(organizationId, actorId, conversationId, note.toString(), true);
            long messageId = db.queryForObject("""
                    SELECT max(id) FROM messages WHERE organization_id = ? AND conversation_id = ? AND is_internal AND sender_type = 'AGENT' AND sender_id = ?""",
                    Long.class, organizationId, conversationId, actorId);
            Number from = (Number) current.get("assigned_user_id");
            long id = db.queryForObject("""
                    INSERT INTO conversation_handoffs(organization_id, conversation_id, message_id, from_user_id, to_user_id, requested_by, reason, request,
                        done_so_far, cautions, evidence_refs) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                    organizationId, conversationId, messageId, from == null ? null : from.longValue(), body.toUserId(), actorId, reason, request, done, notes, refs);
            conversations.assign(organizationId, actorId, conversationId, body.toUserId(), "인수인계: " + reason);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("handoffId", Long.toString(id));
            view.put("messageId", Long.toString(messageId));
            view.put("toUserId", body.toUserId() == null ? null : Long.toString(body.toUserId()));
            return view;
        });
    }

    /** 상담의 인수인계 기록(최근순). 내부 직원용. */
    public List<Map<String, Object>> list(long organizationId, long conversationId) {
        return db.query("""
                SELECT h.*, fu.display_name AS from_name, tu.display_name AS to_name, ru.display_name AS by_name FROM conversation_handoffs h
                LEFT JOIN users fu ON fu.id = h.from_user_id LEFT JOIN users tu ON tu.id = h.to_user_id LEFT JOIN users ru ON ru.id = h.requested_by
                WHERE h.organization_id = ? AND h.conversation_id = ? ORDER BY h.id DESC LIMIT 20""", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", Long.toString(rs.getLong("id")));
            row.put("from", rs.getString("from_name"));
            row.put("to", rs.getString("to_name"));
            row.put("by", rs.getString("by_name"));
            row.put("reason", rs.getString("reason"));
            row.put("request", rs.getString("request"));
            row.put("doneSoFar", rs.getString("done_so_far"));
            row.put("cautions", rs.getString("cautions"));
            row.put("evidenceRefs", rs.getString("evidence_refs"));
            row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            return row;
        }, organizationId, conversationId);
    }

    /** 활성 주의 표시의 보호 대상 직원에게는 담당을 넘기지 않는다(인수인계·일반 배정 모두). */
    public void requireNotProtected(long organizationId, long customerId, Long toUserId) {
        if (toUserId != null && cautions.protectedUser(organizationId, customerId).filter(toUserId::equals).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "CAUTION_PROTECTED_USER", "주의 표시의 보호 대상 직원에게는 이 고객의 상담을 배정하지 않습니다.");
        }
    }

    private static String required(String value, String code, String message) {
        String text = optional(value);
        if (text == null) throw new ApiException(HttpStatus.BAD_REQUEST, code, message);
        return text;
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (text.length() > 1000) throw new ApiException(HttpStatus.BAD_REQUEST, "HANDOFF_TEXT_TOO_LONG", "각 칸은 1,000자 이하여야 합니다.");
        return text;
    }
}
