package com.relayops.conversation;

import java.time.Instant;

public record ConversationSummary(
        long id,
        long customerId,
        String customerName,
        String subject,
        ConversationStatus status,
        String priority,
        Long assignedUserId,
        String assigneeName,
        String nextActor,
        Instant nextResponseDueAt,
        boolean responseOverdue,
        String handoffReason,
        String intent,
        boolean unread,
        boolean responseRequired,
        boolean aiProcessing,
        boolean approvalPending,
        String approvalAuthority,
        Instant approvalRequestedAt,
        java.time.LocalDate refundDueOn,
        boolean refundOverdue,
        boolean executionFailed,
        Instant createdAt,
        Instant updatedAt
) {
}
