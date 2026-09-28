package com.relayops.conversation;

import java.time.Instant;

public record Message(
        long id,
        String senderType,
        Long senderId,
        String generatedBy,
        boolean internal,
        String automationPurpose,
        Long analysisRunId,
        String body,
        Instant editedAt,
        Instant deletedAt,
        Instant createdAt
) {
}
