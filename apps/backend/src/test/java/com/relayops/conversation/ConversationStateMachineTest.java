package com.relayops.conversation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationStateMachineTest {
    @Test
    void allowsOnlyDocumentedTransitions() {
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.IN_PROGRESS, ConversationStatus.SNOOZED)).isTrue();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.IN_PROGRESS, ConversationStatus.RESOLVED)).isTrue();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.SNOOZED, ConversationStatus.IN_PROGRESS)).isTrue();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.SNOOZED, ConversationStatus.RESOLVED)).isTrue();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.RESOLVED, ConversationStatus.IN_PROGRESS)).isTrue();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.RESOLVED, ConversationStatus.CLOSED)).isTrue();

        assertThat(ConversationStateMachine.canTransition(ConversationStatus.IN_PROGRESS, ConversationStatus.CLOSED)).isFalse();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.CLOSED, ConversationStatus.IN_PROGRESS)).isFalse();
        assertThat(ConversationStateMachine.canTransition(ConversationStatus.RESOLVED, ConversationStatus.SNOOZED)).isFalse();
    }
}
