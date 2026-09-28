package com.relayops.conversation;

import java.time.Instant;

public record Conversation(
        long id,
        long organizationId,
        long customerId,
        Long relatedConversationId,
        Long assignedUserId,
        String subject,
        ConversationStatus status,
        String priority,
        String automationMode,
        boolean autoReplyBlocked,
        String handoffReason,
        String waitReason,
        Instant snoozeUntil,
        String nextActor,
        Instant nextResponseDueAt,
        Instant assignedAt,
        ResolutionOutcome resolutionOutcome,
        int version,
        Instant createdAt,
        Instant updatedAt
) {
}
