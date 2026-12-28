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

    /** 사람 전용 고객사(V61 human_only_tenants, 설계서 2부 10장)인가. */
    public boolean humanOnlyTenant(long organizationId) {
        return Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS (SELECT 1 FROM human_only_tenants WHERE organization_id = :organizationId)")
                .param("organizationId", organizationId).query(Boolean.class).single());
    }

    /** FR-121 후보: 해결 확인 유예가 지났거나, 고객 정보 대기의 안내 시점·기한이 된 Case */
    public List<long[]> graceClosureCandidates() {
        return jdbc.sql("""
                        SELECT c.organization_id, c.id FROM conversations c
                        JOIN organization_settings s ON s.organization_id = c.organization_id
                        WHERE ((c.status = 'SNOOZED' AND c.snooze_until IS NOT NULL
                               AND (c.snooze_until <= CURRENT_TIMESTAMP
                                    OR (c.snooze_reminded_at IS NULL
                                        AND c.snooze_until - INTERVAL '24 hours' <= CURRENT_TIMESTAMP)))
                           OR (c.status = 'RESOLVED' AND (
                               SELECT max(h.created_at) FROM conversation_status_history h
                               WHERE h.organization_id = c.organization_id AND h.conversation_id = c.id
                                 AND h.to_status = 'RESOLVED'
                           ) <= CURRENT_TIMESTAMP - make_interval(hours => s.resolution_grace_hours)))
                        -- 사람 전용 고객사(설계서 2부 10장)는 안내 글·자동 종결 대상이 아니다. 후보에서 빼 다른 회사 차례를 막지 않게 한다
                        AND NOT EXISTS (SELECT 1 FROM human_only_tenants t WHERE t.organization_id = c.organization_id)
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

    /** 상담 목록 한 줄의 표시 값. 기한·승인·실행 실패·읽음 표시를 행마다 붙인다. 뒤에 WHERE·ORDER를 붙여 쓴다. */
    private static final String SUMMARY_SELECT = """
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
                        """;

    private static final org.springframework.jdbc.core.RowMapper<ConversationSummary> SUMMARY_ROW = (rs, rowNum) -> new ConversationSummary(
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
                );

    public List<ConversationSummary> summaries(long organizationId, long userId) {
        return jdbc.sql(SUMMARY_SELECT + """
                        WHERE c.organization_id = :organizationId
                        ORDER BY CASE c.priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END,
                                 c.next_response_due_at NULLS LAST, c.updated_at DESC
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .query(SUMMARY_ROW)
                .list();
    }

    /** 상담 목록 한 쪽의 순서 열쇠(값만 담는다). 기본 순서 = 우선순위 → 응답 기한(없으면 뒤) → 최근 변경 → id. 행동 큐는 기한 넘김을 앞에, 승인 큐는 요청 순서를 그 앞에 둔다. */
    public record PageKey(int overdueLast, int noApproval, Instant approvalAt, int priority, int noDue, Instant dueAt,
                          Instant updatedAt, long id) {
    }

    /**
     * 상담 목록 한 쪽(R1). 회사·담당 범위·문의 유형·큐 조건을 SQL에서 먼저 걸고, 열쇠 뒤의 행만 limit건 고른다.
     * 표시 값은 고른 id에만 {@link #summaries}와 같은 SELECT로 붙인다.
     * @param assignee 담당자 범위(상담사는 자기 담당만). null이면 회사 전체
     * @param intent 최신 분석 의도. null이면 거르지 않음
     */
    public List<PageKey> pageKeys(long organizationId, long userId, Long assignee, ConversationService.QueueKey queue, String intent,
                                  PageKey after, int limit) {
        boolean action = queue != ConversationService.QueueKey.ALL && queue != ConversationService.QueueKey.UNREAD
                && queue != ConversationService.QueueKey.CLOSED;
        boolean approval = queue == ConversationService.QueueKey.EXECUTION_CONFIRMATION || queue == ConversationService.QueueKey.EXCEPTION_APPROVAL;
        String predicate = switch (queue) {
            case ALL -> "";
            case UNREAD -> """
                    AND EXISTS (SELECT 1 FROM messages m WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                                  AND m.id > COALESCE(cr.last_read_message_id, 0))""";
            case AI_PROCESSING -> """
                    AND EXISTS (SELECT 1 FROM ax_analysis_runs ar WHERE ar.organization_id = c.organization_id
                                  AND ar.conversation_id = c.id AND ar.decided_at IS NULL)""";
            case HUMAN_RESPONSE_REQUIRED -> """
                    AND c.status = 'IN_PROGRESS' AND (
                        (c.handoff_reason IS NOT NULL AND c.handoff_reason <> 'TOOL_FAILURE') OR
                        -- "마지막 고객 메시지 > 마지막 공개 답변"과 같은 판정을 한 번에 찾는다(고객·공개 답변 중 가장 최근 것이 고객 것)
                        (SELECT m.sender_type FROM messages m WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                           AND m.deleted_at IS NULL AND (m.sender_type = 'CUSTOMER' OR (m.sender_type = 'AGENT' AND m.is_internal = FALSE))
                         ORDER BY m.id DESC LIMIT 1) = 'CUSTOMER')""";
            case EXECUTION_CONFIRMATION -> "AND pend.authority = 'AGENT'";
            case EXCEPTION_APPROVAL -> "AND pend.authority = 'MANAGER'";
            case EXECUTION_FAILED -> """
                    AND EXISTS (SELECT 1 FROM task_runs t WHERE t.organization_id = c.organization_id
                                  AND t.conversation_id = c.id AND t.status = 'FAILED')""";
            case RESOLUTION_CONFIRMATION -> "AND c.status = 'RESOLVED'";
            case CLOSED -> "AND c.status = 'CLOSED'";
        };
        String overdue = action ? """
                CASE WHEN (c.status = 'IN_PROGRESS' AND c.next_response_due_at < CURRENT_TIMESTAMP)
                          OR COALESCE(refund.refund_overdue, FALSE) THEN 0 ELSE 1 END""" : "0";
        String refundJoin = !action ? "" : """
                LEFT JOIN LATERAL (
                    SELECT\s""" + CancellationService.refundOverdueSql("cc", "t", "a", "s") + """
                           AS refund_overdue
                    FROM cancellation_claims cc
                    JOIN task_runs t ON t.id = cc.task_id AND t.organization_id = cc.organization_id
                    JOIN approvals a ON a.claim_id = cc.id
                    JOIN organization_settings s ON s.organization_id = cc.organization_id
                    WHERE t.organization_id = c.organization_id AND t.conversation_id = c.id AND a.status <> 'REJECTED'
                    ORDER BY cc.id DESC LIMIT 1
                ) refund ON TRUE""";
        String pendJoin = !approval ? "" : """
                JOIN LATERAL (
                    SELECT min(a.requested_at) AS requested_at, (array_agg(a.required_authority ORDER BY a.id DESC))[1] AS authority
                    FROM approvals a
                    WHERE a.organization_id = c.organization_id AND a.conversation_id = c.id AND a.status = 'PENDING'
                ) pend ON TRUE""";
        String keyset = after == null ? "" : """
                WHERE (k.o, k.an, k.at, k.p, k.dn, k.d) > (:o, :an, :at, :p, :dn, :d)
                   OR ((k.o, k.an, k.at, k.p, k.dn, k.d) = (:o, :an, :at, :p, :dn, :d) AND (k.u, k.id) < (:u, :id))""";
        var spec = jdbc.sql("""
                        SELECT k.* FROM (
                            SELECT c.id, %s AS o,
                                   %s AS an, %s AS at,
                                   CASE c.priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END AS p,
                                   (c.next_response_due_at IS NULL)::int AS dn,
                                   COALESCE(c.next_response_due_at, 'epoch'::timestamptz) AS d,
                                   c.updated_at AS u
                            FROM conversations c
                            LEFT JOIN conversation_reads cr ON cr.organization_id = c.organization_id
                                AND cr.conversation_id = c.id AND cr.user_id = :userId
                            %s
                            %s
                            WHERE c.organization_id = :organizationId %s %s
                              %s
                        ) k
                        %s
                        ORDER BY k.o, k.an, k.at, k.p, k.dn, k.d, k.u DESC, k.id DESC
                        LIMIT :limit
                        """.formatted(overdue,
                        approval ? "(pend.requested_at IS NULL)::int" : "0",
                        approval ? "COALESCE(pend.requested_at, 'epoch'::timestamptz)" : "'epoch'::timestamptz",
                        refundJoin, pendJoin,
                        assignee == null ? "" : "AND c.assigned_user_id = :assignee",
                        intent == null ? "" : """
                                AND (SELECT ar.intent FROM ax_analysis_runs ar WHERE ar.organization_id = c.organization_id
                                       AND ar.conversation_id = c.id ORDER BY ar.id DESC LIMIT 1) = :intent""",
                        predicate, keyset))
                .param("organizationId", organizationId)
                .param("userId", userId)
                .param("limit", limit);
        if (assignee != null) spec = spec.param("assignee", assignee);
        if (intent != null) spec = spec.param("intent", intent);
        if (after != null) {
            spec = spec.param("o", after.overdueLast()).param("an", after.noApproval()).param("at", Timestamp.from(after.approvalAt()))
                    .param("p", after.priority()).param("dn", after.noDue()).param("d", Timestamp.from(after.dueAt()))
                    .param("u", Timestamp.from(after.updatedAt())).param("id", after.id());
        }
        return spec.query((rs, rowNum) -> new PageKey(rs.getInt("o"), rs.getInt("an"), rs.getTimestamp("at").toInstant(),
                rs.getInt("p"), rs.getInt("dn"), rs.getTimestamp("d").toInstant(), rs.getTimestamp("u").toInstant(), rs.getLong("id"))).list();
    }

    /** 고른 id들의 표시 값. 순서는 부른 쪽이 맞춘다. */
    public List<ConversationSummary> summariesOf(long organizationId, long userId, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(SUMMARY_SELECT + """
                        WHERE c.organization_id = :organizationId AND c.id IN (:ids)
                        """)
                .param("organizationId", organizationId)
                .param("userId", userId)
                .param("ids", ids)
                .query(SUMMARY_ROW)
                .list();
    }

    /**
     * 큐별 상담 수(첫 쪽에만 보냄). 행마다 메시지를 다시 찾지 않고 회사 메시지를 상담별로 한 번 묶어 센다(R1, 10만 명 합성 자료에서 11.2초 → 0.3초대).
     * 판정은 {@link #summaries}의 표시 값과 같다.
     */
    public Map<String, Long> queueCounts(long organizationId, long userId, String intent) {
        if (intent == null) return queueCountsFast(organizationId, userId);
        String sql = """
                WITH lm AS (
                    SELECT conversation_id, max(id) AS last_id,
                           max(id) FILTER (WHERE sender_type = 'CUSTOMER' AND deleted_at IS NULL) AS last_customer,
                           max(id) FILTER (WHERE sender_type = 'AGENT' AND is_internal = FALSE AND deleted_at IS NULL) AS last_public
                    FROM messages WHERE organization_id = :organizationId GROUP BY conversation_id),
                pend AS (
                    SELECT conversation_id, (array_agg(required_authority ORDER BY id DESC))[1] AS authority
                    FROM approvals WHERE organization_id = :organizationId AND status = 'PENDING' GROUP BY conversation_id),
                aip AS (SELECT DISTINCT conversation_id FROM ax_analysis_runs WHERE organization_id = :organizationId AND decided_at IS NULL),
                tf AS (SELECT DISTINCT conversation_id FROM task_runs WHERE organization_id = :organizationId AND status = 'FAILED'),
                la AS (SELECT DISTINCT ON (conversation_id) conversation_id, intent FROM ax_analysis_runs
                       WHERE organization_id = :organizationId AND %s ORDER BY conversation_id, id DESC)
                SELECT count(*) AS all_count,
                       count(*) FILTER (WHERE COALESCE(lm.last_id, 0) > COALESCE(cr.last_read_message_id, 0)) AS unread,
                       count(*) FILTER (WHERE aip.conversation_id IS NOT NULL) AS ai_processing,
                       count(*) FILTER (WHERE c.status = 'IN_PROGRESS' AND (
                           (c.handoff_reason IS NOT NULL AND c.handoff_reason <> 'TOOL_FAILURE') OR
                           COALESCE(lm.last_customer, 0) > COALESCE(lm.last_public, 0))) AS human_response_required,
                       count(*) FILTER (WHERE pend.authority = 'AGENT') AS execution_confirmation,
                       count(*) FILTER (WHERE pend.authority = 'MANAGER') AS exception_approval,
                       count(*) FILTER (WHERE tf.conversation_id IS NOT NULL) AS execution_failed,
                       count(*) FILTER (WHERE c.status = 'RESOLVED') AS resolution_confirmation,
                       count(*) FILTER (WHERE c.status = 'CLOSED') AS closed
                FROM conversations c
                LEFT JOIN lm ON lm.conversation_id = c.id
                LEFT JOIN conversation_reads cr ON cr.organization_id = c.organization_id AND cr.conversation_id = c.id AND cr.user_id = :userId
                LEFT JOIN pend ON pend.conversation_id = c.id
                LEFT JOIN aip ON aip.conversation_id = c.id
                LEFT JOIN tf ON tf.conversation_id = c.id
                LEFT JOIN la ON la.conversation_id = c.id
                WHERE c.organization_id = :organizationId %s
                """.formatted(intent == null ? "FALSE" : "TRUE", intent == null ? "" : "AND la.intent = :intent");
        var spec = jdbc.sql(sql).param("organizationId", organizationId).param("userId", userId);
        if (intent != null) spec = spec.param("intent", intent);
        Map<String, Object> row = spec.query().singleRow();
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        counts.put("ALL", ((Number) row.get("all_count")).longValue());
        for (ConversationService.QueueKey queue : ConversationService.QueueKey.values()) {
            if (queue != ConversationService.QueueKey.ALL) counts.put(queue.name(), ((Number) row.get(queue.name().toLowerCase())).longValue());
        }
        return counts;
    }

    /**
     * 유형 거르기 없는 첫 쪽 큐별 수(통합 완료 명령 S3, V59). 옛 식과 같은 결과를 열린 상담만 판정해 낸다: 마지막 메시지 번호는 상담마다 유지한 표시에서,
     * 닫힌 상담은 회사별 닫힌 수와, 닫힌 상담의 안 읽음 = 메시지가 있는 닫힌 수 − 이 직원이 마지막 메시지까지 읽은 닫힌 상담 수.
     * 닫힌 상담은 AI 처리 중·사람 응답 필요·결정 대기·실행 실패·해결 확인 큐에 들어가지 않는다(옛 식도 상태·미결 행으로만 셈).
     */
    Map<String, Long> queueCountsFast(long organizationId, long userId) {
        // 열린 상담·닫힌 상담의 미결 행·닫힌 수를 한 문장으로 읽는다. 한 문장은 한 스냅샷을 보므로, 도중에 다른 거래가 상담을 닫아도
        // 같은 상담을 열린 쪽과 닫힌 쪽에서 두 번 세지 않는다(Codex 검토 R3, 기본 READ COMMITTED 그대로).
        Map<String, Object> row = jdbc.sql("""
                WITH pend AS (
                    SELECT conversation_id, (array_agg(required_authority ORDER BY id DESC))[1] AS authority
                    FROM approvals WHERE organization_id = :organizationId AND status = 'PENDING' GROUP BY conversation_id),
                aip AS (SELECT DISTINCT conversation_id FROM ax_analysis_runs WHERE organization_id = :organizationId AND decided_at IS NULL),
                tf AS (SELECT DISTINCT conversation_id FROM task_runs WHERE organization_id = :organizationId AND status = 'FAILED'),
                open_counts AS (
                    SELECT count(*) AS all_count,
                           count(*) FILTER (WHERE COALESCE(mk.last_message_id, 0) > COALESCE(cr.last_read_message_id, 0)) AS unread,
                           count(*) FILTER (WHERE aip.conversation_id IS NOT NULL) AS ai_processing,
                           count(*) FILTER (WHERE c.status = 'IN_PROGRESS' AND (
                               (c.handoff_reason IS NOT NULL AND c.handoff_reason <> 'TOOL_FAILURE') OR
                               COALESCE(mk.last_customer_message_id, 0) > COALESCE(mk.last_public_agent_message_id, 0))) AS human_response_required,
                           count(*) FILTER (WHERE pend.authority = 'AGENT') AS execution_confirmation,
                           count(*) FILTER (WHERE pend.authority = 'MANAGER') AS exception_approval,
                           count(*) FILTER (WHERE tf.conversation_id IS NOT NULL) AS execution_failed,
                           count(*) FILTER (WHERE c.status = 'RESOLVED') AS resolution_confirmation
                    FROM conversations c
                    LEFT JOIN conversation_message_marks mk ON mk.organization_id = c.organization_id AND mk.conversation_id = c.id
                    LEFT JOIN conversation_reads cr ON cr.organization_id = c.organization_id AND cr.conversation_id = c.id AND cr.user_id = :userId
                    LEFT JOIN pend ON pend.conversation_id = c.id
                    LEFT JOIN aip ON aip.conversation_id = c.id
                    LEFT JOIN tf ON tf.conversation_id = c.id
                    WHERE c.organization_id = :organizationId AND c.status <> 'CLOSED'),
                -- 닫힌 상담의 AI 처리 중·결정 대기·실행 실패 행은 옛 식에서도 셌으므로 따로 더한다(대부분 0, 색인으로 좁힘)
                closed_flags AS (
                    SELECT count(DISTINCT a.conversation_id) FILTER (WHERE a.kind = 'AIP') AS ai_processing,
                           count(DISTINCT a.conversation_id) FILTER (WHERE a.kind = 'AGENT') AS execution_confirmation,
                           count(DISTINCT a.conversation_id) FILTER (WHERE a.kind = 'MANAGER') AS exception_approval,
                           count(DISTINCT a.conversation_id) FILTER (WHERE a.kind = 'TF') AS execution_failed
                    FROM (SELECT conversation_id, 'AIP' AS kind FROM aip
                          UNION ALL
                          SELECT conversation_id, authority FROM pend
                          UNION ALL
                          SELECT conversation_id, 'TF' FROM tf) a
                    JOIN conversations c ON c.organization_id = :organizationId AND c.id = a.conversation_id AND c.status = 'CLOSED'),
                closed_totals AS (
                    SELECT COALESCE((SELECT closed_count FROM conversation_closed_counts WHERE organization_id = :organizationId), 0) AS closed,
                           COALESCE((SELECT closed_with_messages FROM conversation_closed_counts WHERE organization_id = :organizationId), 0) AS with_messages,
                           (SELECT count(*) FROM conversation_reads cr
                            JOIN conversation_message_marks mk ON mk.organization_id = cr.organization_id AND mk.conversation_id = cr.conversation_id
                            JOIN conversations c ON c.organization_id = cr.organization_id AND c.id = cr.conversation_id AND c.status = 'CLOSED'
                            WHERE cr.organization_id = :organizationId AND cr.user_id = :userId AND cr.last_read_message_id >= mk.last_message_id) AS read_closed)
                SELECT o.*, f.ai_processing AS closed_ai_processing, f.execution_confirmation AS closed_execution_confirmation,
                       f.exception_approval AS closed_exception_approval, f.execution_failed AS closed_execution_failed,
                       t.closed, t.with_messages, t.read_closed
                FROM open_counts o CROSS JOIN closed_flags f CROSS JOIN closed_totals t
                """).param("organizationId", organizationId).param("userId", userId).query().singleRow();
        long closedCount = ((Number) row.get("closed")).longValue();
        long closedUnread = ((Number) row.get("with_messages")).longValue() - ((Number) row.get("read_closed")).longValue();
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        counts.put("ALL", ((Number) row.get("all_count")).longValue() + closedCount);
        for (ConversationService.QueueKey queue : ConversationService.QueueKey.values()) {
            if (queue == ConversationService.QueueKey.ALL) continue;
            String column = queue.name().toLowerCase();
            long value = switch (queue) {
                case CLOSED -> closedCount;
                case UNREAD -> ((Number) row.get("unread")).longValue() + closedUnread;
                default -> ((Number) row.get(column)).longValue() + (row.containsKey("closed_" + column) ? ((Number) row.get("closed_" + column)).longValue() : 0);
            };
            counts.put(queue.name(), value);
        }
        return counts;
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
