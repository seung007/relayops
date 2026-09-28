package com.relayops.conversation;

import com.relayops.commerce.CancellationService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class ConversationRepository {
    private final JdbcClient jdbc;

    public ConversationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean customerExists(long organizationId, long customerId) {
        return jdbc.sql("SELECT count(*) FROM customers WHERE organization_id = :organizationId AND id = :customerId")
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .query(Integer.class)
                .single() == 1;
    }

    public String customerTier(long organizationId, long customerId) {
        return jdbc.sql("SELECT tier FROM customers WHERE organization_id = :organizationId AND id = :customerId")
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .query(String.class)
                .optional()
                .orElseThrow();
    }

    public long create(long organizationId, long customerId, Long relatedConversationId, String subject,
                       String priority, String prioritySource, Instant nextResponseDueAt) {
        return jdbc.sql("""
                        INSERT INTO conversations(
                            organization_id, customer_id, related_conversation_id, subject, priority, priority_source,
                            next_actor, next_response_due_at
                        ) VALUES (
                            :organizationId, :customerId, :relatedConversationId, :subject, :priority, :prioritySource,
                            'AI', :nextResponseDueAt
                        ) RETURNING id
                        """)
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .param("relatedConversationId", relatedConversationId)
                .param("subject", subject)
                .param("priority", priority)
                .param("prioritySource", prioritySource)
                .param("nextResponseDueAt", Timestamp.from(nextResponseDueAt))
                .query(Long.class)
                .single();
    }

    public Optional<Conversation> find(long organizationId, long conversationId) {
        return findBySql("""
                SELECT * FROM conversations
                WHERE organization_id = :organizationId AND id = :conversationId
                """, organizationId, conversationId);
    }

    public Optional<Conversation> findForCustomer(long organizationId, long customerId, long conversationId) {
        return jdbc.sql("""
                        SELECT * FROM conversations
                        WHERE organization_id = :organizationId AND customer_id = :customerId AND id = :conversationId
                        """)
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .param("conversationId", conversationId)
                .query(this::mapConversation)
                .optional();
    }

    public Conversation findForUpdate(long organizationId, long conversationId) {
        return findBySql("""
                SELECT * FROM conversations
                WHERE organization_id = :organizationId AND id = :conversationId
                FOR UPDATE
                """, organizationId, conversationId).orElseThrow();
    }

    public boolean relatedClosedCaseExists(long organizationId, long customerId, long relatedConversationId) {
        return jdbc.sql("""
                        SELECT count(*) FROM conversations
                        WHERE organization_id = :organizationId
                          AND customer_id = :customerId
                          AND id = :relatedConversationId
                          AND status = 'CLOSED'
                        """)
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .param("relatedConversationId", relatedConversationId)
                .query(Integer.class)
                .single() == 1;
    }

    public List<Message> messages(long organizationId, long conversationId, boolean customerVisibleOnly) {
        String visibility = customerVisibleOnly
                ? " AND is_internal = FALSE AND sender_type <> 'SYSTEM' "
                : "";
        return jdbc.sql("""
                        SELECT id, sender_type, sender_id, generated_by, is_internal, automation_purpose,
                               analysis_run_id, body, edited_at, deleted_at, created_at
                        FROM messages
                        WHERE organization_id = :organizationId AND conversation_id = :conversationId
                        """ + visibility + " ORDER BY id")
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query((rs, rowNum) -> new Message(
                        rs.getLong("id"),
                        rs.getString("sender_type"),
                        rs.getObject("sender_id", Long.class),
                        rs.getString("generated_by"),
                        rs.getBoolean("is_internal"),
                        rs.getString("automation_purpose"),
                        rs.getObject("analysis_run_id", Long.class),
                        rs.getTimestamp("deleted_at") == null ? rs.getString("body") : "삭제된 메시지입니다.",
                        rs.getTimestamp("edited_at") == null ? null : rs.getTimestamp("edited_at").toInstant(),
                        rs.getTimestamp("deleted_at") == null ? null : rs.getTimestamp("deleted_at").toInstant(),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .list();
    }

    /** FR-121 후보: 해결 확인 유예가 지났거나, 고객 정보 대기의 안내 시점·기한이 된 Case */
    public List<long[]> graceClosureCandidates() {
        return jdbc.sql("""
                        SELECT c.organization_id, c.id FROM conversations c
                        JOIN organization_settings s ON s.organization_id = c.organization_id
                        WHERE (c.status = 'SNOOZED' AND c.snooze_until IS NOT NULL
                               AND (c.snooze_until <= CURRENT_TIMESTAMP
                                    OR (c.snooze_reminded_at IS NULL
                                        AND c.snooze_until - INTERVAL '24 hours' <= CURRENT_TIMESTAMP)))
                           OR (c.status = 'RESOLVED' AND (
                               SELECT max(h.created_at) FROM conversation_status_history h
                               WHERE h.organization_id = c.organization_id AND h.conversation_id = c.id
                                 AND h.to_status = 'RESOLVED'
                           ) <= CURRENT_TIMESTAMP - make_interval(hours => s.resolution_grace_hours))
                        ORDER BY c.id LIMIT 100
                        """)
                .query((rs, rowNum) -> new long[]{rs.getLong("organization_id"), rs.getLong("id")})
                .list();
    }

    public Instant lastEnteredAt(long organizationId, long conversationId, ConversationStatus status) {
        Timestamp at = jdbc.sql("""
                        SELECT max(created_at) FROM conversation_status_history
                        WHERE organization_id = :organizationId AND conversation_id = :conversationId AND to_status = :status
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .param("status", status.name())
                .query(Timestamp.class)
                .optional().orElse(null);
        return at == null ? null : at.toInstant();
    }

    public int resolutionGraceHours(long organizationId) {
        return jdbc.sql("SELECT resolution_grace_hours FROM organization_settings WHERE organization_id = :organizationId")
                .param("organizationId", organizationId)
                .query(Integer.class)
                .single();
    }

    public boolean snoozeReminded(long organizationId, long conversationId) {
        return Boolean.TRUE.equals(jdbc.sql("""
                        SELECT snooze_reminded_at IS NOT NULL FROM conversations
                        WHERE organization_id = :organizationId AND id = :conversationId
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(Boolean.class)
                .single());
    }

    public void markSnoozeReminded(Conversation current, Instant deadline) {
        jdbc.sql("""
                        UPDATE conversations SET snooze_reminded_at = CURRENT_TIMESTAMP, snooze_until = :deadline,
                            version = version + 1, updated_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :conversationId
                        """)
                .param("deadline", Timestamp.from(deadline))
                .param("organizationId", current.organizationId())
                .param("conversationId", current.id())
                .update();
    }

    public long addMessage(long organizationId, long conversationId, String senderType, Long senderId,
                           String generatedBy, boolean internal, String body) {
        return jdbc.sql("""
                        INSERT INTO messages(
                            organization_id, conversation_id, sender_type, sender_id, generated_by, is_internal, body
                        ) VALUES (
                            :organizationId, :conversationId, :senderType, :senderId, :generatedBy, :internal, :body
                        ) RETURNING id
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .param("senderType", senderType)
                .param("senderId", senderId)
                .param("generatedBy", generatedBy)
                .param("internal", internal)
                .param("body", body)
                .query(Long.class)
                .single();
    }

    public int transition(Conversation current, ConversationStatus target, String waitReason, Instant snoozeUntil,
                          ResolutionOutcome outcome, boolean autoReplyBlocked) {
        return jdbc.sql("""
                        UPDATE conversations
                        SET status = :target,
                            snooze_reminded_at = NULL,
                            wait_reason = :waitReason,
                            snooze_until = :snoozeUntil,
                            resolution_outcome = :outcome,
                            auto_reply_blocked = :autoReplyBlocked,
                            version = version + 1,
                            updated_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :conversationId AND version = :version
                        """)
                .param("target", target.name())
                .param("waitReason", waitReason)
                .param("snoozeUntil", snoozeUntil == null ? null : Timestamp.from(snoozeUntil))
                .param("outcome", outcome == null ? null : outcome.name())
                .param("autoReplyBlocked", autoReplyBlocked)
                .param("organizationId", current.organizationId())
                .param("conversationId", current.id())
                .param("version", current.version())
                .update();
    }

    public void addStatusHistory(long organizationId, long conversationId, ConversationStatus from,
                                 ConversationStatus to, String reason, String actorType, Long actorId) {
        jdbc.sql("""
                        INSERT INTO conversation_status_history(
                            organization_id, conversation_id, from_status, to_status, reason, actor_type, actor_id
                        ) VALUES (
                            :organizationId, :conversationId, :fromStatus, :toStatus, :reason, :actorType, :actorId
                        )
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .param("fromStatus", from == null ? null : from.name())
                .param("toStatus", to.name())
                .param("reason", reason)
                .param("actorType", actorType)
                .param("actorId", actorId)
                .update();
    }

    public boolean hasPendingApproval(long organizationId, long conversationId) {
        return count("approvals", "status = 'PENDING'", organizationId, conversationId) > 0;
    }

    public boolean hasOpenRequiredTask(long organizationId, long conversationId) {
        return count("task_runs", "required = TRUE AND status NOT IN ('SUCCEEDED', 'CANCELED')", organizationId, conversationId) > 0;
    }

    public boolean hasPublicFinalResponse(long organizationId, long conversationId) {
        return jdbc.sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM messages response
                            WHERE response.organization_id = :organizationId
                              AND response.conversation_id = :conversationId
                              AND response.sender_type = 'AGENT'
                              AND response.is_internal = FALSE
                              AND response.deleted_at IS NULL
                              AND response.id > COALESCE((
                                  SELECT max(customer_message.id) FROM messages customer_message
                                  WHERE customer_message.organization_id = :organizationId
                                    AND customer_message.conversation_id = :conversationId
                                    AND customer_message.sender_type = 'CUSTOMER'
                                    AND customer_message.deleted_at IS NULL
                              ), 0)
                        )
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(Boolean.class)
                .single();
    }

    public String memberRole(long organizationId, long userId) {
        return jdbc.sql("""
                        SELECT role FROM organization_members
                        WHERE organization_id = :organizationId AND user_id = :userId
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    public boolean assignableAgent(long organizationId, long userId) {
        return jdbc.sql("""
                        SELECT count(*) FROM organization_members
                        WHERE organization_id = :organizationId AND user_id = :userId
                          AND role = 'AGENT' AND available_for_assignment = TRUE
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .query(Integer.class)
                .single() == 1;
    }

    public int assign(Conversation current, Long assigneeId, long assignedBy, String reason,
                      Instant assignedAt, Instant nextResponseDueAt) {
        int updated = jdbc.sql("""
                        UPDATE conversations
                        SET assigned_user_id = :assigneeId,
                            assigned_at = :assignedAt,
                            assigned_by = :assignedBy,
                            next_actor = :nextActor,
                            next_response_due_at = :nextResponseDueAt,
                            version = version + 1,
                            updated_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :conversationId AND version = :version
                        """)
                .param("assigneeId", assigneeId)
                .param("assignedAt", assigneeId == null ? null : Timestamp.from(assignedAt))
                .param("assignedBy", assignedBy)
                .param("nextActor", assigneeId == null ? "TEAM_LEAD" : "AGENT")
                .param("nextResponseDueAt", Timestamp.from(nextResponseDueAt))
                .param("organizationId", current.organizationId())
                .param("conversationId", current.id())
                .param("version", current.version())
                .update();
        if (updated == 1) {
            jdbc.sql("""
                            INSERT INTO conversation_assignment_history(
                                organization_id, conversation_id, from_user_id, to_user_id,
                                assigned_by, reason
                            ) VALUES (
                                :organizationId, :conversationId, :fromUserId, :toUserId,
                                :assignedBy, :reason
                            )
                            """)
                    .param("organizationId", current.organizationId())
                    .param("conversationId", current.id())
                    .param("fromUserId", current.assignedUserId())
                    .param("toUserId", assigneeId)
                    .param("assignedBy", assignedBy)
                    .param("reason", reason)
                    .update();
        }
        return updated;
    }

    public void updateResponsibility(long organizationId, long conversationId, String nextActor,
                                     Instant nextResponseDueAt) {
        jdbc.sql("""
                        UPDATE conversations SET next_actor = :nextActor,
                            next_response_due_at = :nextResponseDueAt,
                            updated_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :conversationId
                        """)
                .param("nextActor", nextActor)
                .param("nextResponseDueAt", nextResponseDueAt == null ? null : Timestamp.from(nextResponseDueAt))
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .update();
    }

    public void markRead(long organizationId, long conversationId, long userId) {
        Long lastMessageId = jdbc.sql("""
                        SELECT max(id) FROM messages
                        WHERE organization_id = :organizationId AND conversation_id = :conversationId
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (lastMessageId == null) {
            return;
        }
        jdbc.sql("""
                        INSERT INTO conversation_reads(organization_id, conversation_id, user_id, last_read_message_id)
                        VALUES (:organizationId, :conversationId, :userId, :lastMessageId)
                        ON CONFLICT (organization_id, conversation_id, user_id)
                        DO UPDATE SET last_read_message_id = GREATEST(conversation_reads.last_read_message_id, EXCLUDED.last_read_message_id),
                                      read_at = CURRENT_TIMESTAMP
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .param("userId", userId)
                .param("lastMessageId", lastMessageId)
                .update();
    }

    public List<ConversationSummary> summaries(long organizationId, long userId) {
        return jdbc.sql("""
                        SELECT c.id, c.customer_id, cu.name AS customer_name, c.subject, c.status,
                               c.priority, c.assigned_user_id, u.display_name AS assignee_name,
                               c.next_actor, c.next_response_due_at, c.handoff_reason,
                               c.status = 'IN_PROGRESS' AND c.next_response_due_at < CURRENT_TIMESTAMP AS response_overdue,
                               latest_analysis.intent,
                               COALESCE(latest_message.id, 0) > COALESCE(cr.last_read_message_id, 0) AS unread,
                               c.status = 'IN_PROGRESS' AND (
                                   -- AX-ROUTE: TOOL_FAILURE는 실행 실패 Queue에서 다룬다
                                   (c.handoff_reason IS NOT NULL AND c.handoff_reason <> 'TOOL_FAILURE') OR
                                   COALESCE(latest_customer.id, 0) > COALESCE(latest_public_response.id, 0)
                               ) AS response_required,
                               EXISTS (
                                   SELECT 1 FROM ax_analysis_runs ar
                                   WHERE ar.organization_id = c.organization_id
                                     AND ar.conversation_id = c.id AND ar.decided_at IS NULL
                               ) AS ai_processing,
                               EXISTS (
                                   SELECT 1 FROM approvals a
                                   WHERE a.organization_id = c.organization_id
                                     AND a.conversation_id = c.id AND a.status = 'PENDING'
                               ) AS approval_pending,
                               (
                                   SELECT a.required_authority FROM approvals a
                                   WHERE a.organization_id = c.organization_id
                                     AND a.conversation_id = c.id AND a.status = 'PENDING'
                                   ORDER BY a.id DESC LIMIT 1
                               ) AS approval_authority,
                               (
                                   SELECT min(a.requested_at) FROM approvals a
                                   WHERE a.organization_id = c.organization_id
                                     AND a.conversation_id = c.id AND a.status = 'PENDING'
                               ) AS approval_requested_at,
                               refund.refund_due_on, COALESCE(refund.refund_overdue, FALSE) AS refund_overdue,
                               EXISTS (
                                   SELECT 1 FROM task_runs t
                                   WHERE t.organization_id = c.organization_id
                                     AND t.conversation_id = c.id AND t.status = 'FAILED'
                               ) AS execution_failed,
                               c.created_at, c.updated_at
                        FROM conversations c
                        JOIN customers cu ON cu.organization_id = c.organization_id AND cu.id = c.customer_id
                        LEFT JOIN users u ON u.id = c.assigned_user_id
                        LEFT JOIN conversation_reads cr ON cr.organization_id = c.organization_id
                            AND cr.conversation_id = c.id AND cr.user_id = :userId
                        LEFT JOIN LATERAL (
                            SELECT m.id FROM messages m
                            WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                            ORDER BY m.id DESC LIMIT 1
                        ) latest_message ON TRUE
                        LEFT JOIN LATERAL (
                            SELECT m.id FROM messages m
                            WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                              AND m.sender_type = 'CUSTOMER' AND m.deleted_at IS NULL
                            ORDER BY m.id DESC LIMIT 1
                        ) latest_customer ON TRUE
                        LEFT JOIN LATERAL (
                            SELECT m.id FROM messages m
                            WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                              AND m.sender_type = 'AGENT' AND m.is_internal = FALSE AND m.deleted_at IS NULL
                            ORDER BY m.id DESC LIMIT 1
                        ) latest_public_response ON TRUE
                        LEFT JOIN LATERAL (
                            SELECT ar.intent FROM ax_analysis_runs ar
                            WHERE ar.organization_id = c.organization_id AND ar.conversation_id = c.id
                            ORDER BY ar.id DESC LIMIT 1
                        ) latest_analysis ON TRUE
                        LEFT JOIN LATERAL (
                            -- ADR-049 A-2: 거절되지 않은 마지막 출고 전 취소의 환급 기한. 승인 만료·Tool 실패로 넘어간 Case에도 남는다
                            SELECT cc.refund_due_on, """ + CancellationService.refundOverdueSql("cc", "t", "a", "s") + """
                                   AS refund_overdue
                            FROM cancellation_claims cc
                            JOIN task_runs t ON t.id = cc.task_id AND t.organization_id = cc.organization_id
                            JOIN approvals a ON a.claim_id = cc.id
                            JOIN organization_settings s ON s.organization_id = cc.organization_id
                            WHERE t.organization_id = c.organization_id AND t.conversation_id = c.id AND a.status <> 'REJECTED'
                            ORDER BY cc.id DESC LIMIT 1
                        ) refund ON TRUE
                        WHERE c.organization_id = :organizationId
                        ORDER BY CASE c.priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END,
                                 c.next_response_due_at NULLS LAST, c.updated_at DESC
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .query((rs, rowNum) -> new ConversationSummary(
                        rs.getLong("id"), rs.getLong("customer_id"), rs.getString("customer_name"),
                        rs.getString("subject"), ConversationStatus.valueOf(rs.getString("status")),
                        rs.getString("priority"), rs.getObject("assigned_user_id", Long.class),
                        rs.getString("assignee_name"), rs.getString("next_actor"),
                        rs.getTimestamp("next_response_due_at") == null ? null : rs.getTimestamp("next_response_due_at").toInstant(),
                        rs.getBoolean("response_overdue"),
                        rs.getString("handoff_reason"), rs.getString("intent"), rs.getBoolean("unread"),
                        rs.getBoolean("response_required"), rs.getBoolean("ai_processing"),
                        rs.getBoolean("approval_pending"), rs.getString("approval_authority"),
                        rs.getTimestamp("approval_requested_at") == null ? null : rs.getTimestamp("approval_requested_at").toInstant(),
                        rs.getObject("refund_due_on", java.time.LocalDate.class), rs.getBoolean("refund_overdue"),
                        rs.getBoolean("execution_failed"),
                        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()
                ))
                .list();
    }

    public List<Map<String, Object>> members(long organizationId) {
        return jdbc.sql("""
                        SELECT u.id, u.display_name, om.role, om.available_for_assignment
                        FROM organization_members om JOIN users u ON u.id = om.user_id
                        WHERE om.organization_id = :organizationId ORDER BY u.id
                        """)
                .param("organizationId", organizationId)
                .query().listOfRows();
    }

    public Map<String, Object> member(long organizationId, long userId) {
        return jdbc.sql("""
                        SELECT u.id, u.display_name, om.role, om.available_for_assignment
                        FROM organization_members om JOIN users u ON u.id = om.user_id
                        WHERE om.organization_id = :organizationId AND om.user_id = :userId
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .query().singleRow();
    }

    public MessageTarget messageTarget(long organizationId, long messageId) {
        return jdbc.sql("""
                        SELECT id, conversation_id, sender_type, sender_id, generated_by, deleted_at
                        FROM messages WHERE organization_id = :organizationId AND id = :messageId
                        """)
                .param("organizationId", organizationId)
                .param("messageId", messageId)
                .query((rs, rowNum) -> new MessageTarget(
                        rs.getLong("id"), rs.getLong("conversation_id"), rs.getString("sender_type"),
                        rs.getObject("sender_id", Long.class), rs.getString("generated_by"),
                        rs.getTimestamp("deleted_at") != null
                ))
                .optional()
                .orElse(null);
    }

    public void editMessage(long organizationId, long messageId, String body) {
        jdbc.sql("""
                        UPDATE messages SET body = :body, edited_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :messageId AND deleted_at IS NULL
                        """)
                .param("body", body)
                .param("organizationId", organizationId)
                .param("messageId", messageId)
                .update();
    }

    public void deleteMessage(long organizationId, long messageId) {
        jdbc.sql("""
                        UPDATE messages SET deleted_at = CURRENT_TIMESTAMP
                        WHERE organization_id = :organizationId AND id = :messageId AND deleted_at IS NULL
                        """)
                .param("organizationId", organizationId)
                .param("messageId", messageId)
                .update();
    }

    public void addSatisfaction(long organizationId, long conversationId, long customerId,
                                int score, String comment) {
        jdbc.sql("""
                        INSERT INTO customer_satisfaction_responses(
                            organization_id, conversation_id, customer_id, score, comment
                        ) VALUES (:organizationId, :conversationId, :customerId, :score, :comment)
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .param("customerId", customerId)
                .param("score", score)
                .param("comment", comment)
                .update();
    }

    public boolean satisfactionExists(long organizationId, long conversationId) {
        return jdbc.sql("""
                        SELECT count(*) FROM customer_satisfaction_responses
                        WHERE organization_id = :organizationId AND conversation_id = :conversationId
                        """)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(Integer.class)
                .single() > 0;
    }

    public Map<String, Object> customer(long organizationId, long customerId) {
        return jdbc.sql("""
                        SELECT id, external_key, name, phone_masked, tier, automation_excluded
                        FROM customers WHERE organization_id = :organizationId AND id = :customerId
                        """)
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .query().singleRow();
    }

    public List<Map<String, Object>> customerConversations(long organizationId, long customerId) {
        return jdbc.sql("""
                        SELECT id, related_conversation_id, subject, status, resolution_outcome,
                               created_at, updated_at
                        FROM conversations
                        WHERE organization_id = :organizationId AND customer_id = :customerId
                        ORDER BY updated_at DESC
                        """)
                .param("organizationId", organizationId)
                .param("customerId", customerId)
                .query().listOfRows();
    }

    private int count(String table, String condition, long organizationId, long conversationId) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE organization_id = :organizationId AND conversation_id = :conversationId AND " + condition)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(Integer.class)
                .single();
    }

    private Optional<Conversation> findBySql(String sql, long organizationId, long conversationId) {
        return jdbc.sql(sql)
                .param("organizationId", organizationId)
                .param("conversationId", conversationId)
                .query(this::mapConversation)
                .optional();
    }

    private Conversation mapConversation(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Conversation(
                rs.getLong("id"),
                rs.getLong("organization_id"),
                rs.getLong("customer_id"),
                rs.getObject("related_conversation_id", Long.class),
                rs.getObject("assigned_user_id", Long.class),
                rs.getString("subject"),
                ConversationStatus.valueOf(rs.getString("status")),
                rs.getString("priority"),
                rs.getString("automation_mode"),
                rs.getBoolean("auto_reply_blocked"),
                rs.getString("handoff_reason"),
                rs.getString("wait_reason"),
                rs.getTimestamp("snooze_until") == null ? null : rs.getTimestamp("snooze_until").toInstant(),
                rs.getString("next_actor"),
                rs.getTimestamp("next_response_due_at") == null ? null : rs.getTimestamp("next_response_due_at").toInstant(),
                rs.getTimestamp("assigned_at") == null ? null : rs.getTimestamp("assigned_at").toInstant(),
                rs.getString("resolution_outcome") == null ? null : ResolutionOutcome.valueOf(rs.getString("resolution_outcome")),
                rs.getInt("version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    public record MessageTarget(long id, long conversationId, String senderType, Long senderId,
                                String generatedBy, boolean deleted) {
    }
}
