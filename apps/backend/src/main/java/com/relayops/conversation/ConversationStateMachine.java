package com.relayops.conversation;

import java.util.EnumSet;
import java.util.Map;

public final class ConversationStateMachine {
    private static final Map<ConversationStatus, EnumSet<ConversationStatus>> ALLOWED = Map.of(
            ConversationStatus.IN_PROGRESS, EnumSet.of(ConversationStatus.SNOOZED, ConversationStatus.RESOLVED),
            // SNOOZED → CLOSED는 고객 정보 대기 만료(ABANDONED_NO_RESPONSE)에만 쓴다 (FR-121)
            ConversationStatus.SNOOZED, EnumSet.of(ConversationStatus.IN_PROGRESS, ConversationStatus.RESOLVED,
                    ConversationStatus.CLOSED),
            ConversationStatus.RESOLVED, EnumSet.of(ConversationStatus.IN_PROGRESS, ConversationStatus.CLOSED),
            ConversationStatus.CLOSED, EnumSet.noneOf(ConversationStatus.class)
    );

    private ConversationStateMachine() {
    }

    public static boolean canTransition(ConversationStatus from, ConversationStatus to) {
        return from != to && ALLOWED.get(from).contains(to);
    }
}
