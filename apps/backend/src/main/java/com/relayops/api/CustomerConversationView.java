package com.relayops.api;

import com.relayops.conversation.ConversationService;
import com.relayops.conversation.ConversationStatus;
import com.relayops.conversation.Message;
import com.relayops.conversation.ResolutionOutcome;

import java.time.Instant;
import java.util.List;

/**
 * 고객 API 응답. 원장 레코드를 그대로 내보내면 이관 사유 코드·자동화 모드·담당자 같은 내부 값이 따라 나가므로
 * 고객에게 보여도 되는 필드만 옮긴다 (DOMAIN 5-1, CONTRACTS 3.2, FR-112).
 */
public record CustomerConversationView(Conversation conversation, List<CustomerMessage> messages) {

    public record Conversation(long id, Long relatedConversationId, String subject, ConversationStatus status,
                               ResolutionOutcome resolutionOutcome, Instant createdAt, Instant updatedAt) {}

    /** 상담사 신원(senderId)과 분석 실행·자동화 목적은 싣지 않는다. AI 작성 여부는 generatedBy로 구분한다. */
    public record CustomerMessage(long id, String senderType, String generatedBy, String body,
                                  Instant editedAt, Instant deletedAt, Instant createdAt) {}

    static CustomerConversationView of(ConversationService.ConversationDetail detail) {
        var c = detail.conversation();
        return new CustomerConversationView(
                new Conversation(c.id(), c.relatedConversationId(), c.subject(), c.status(), c.resolutionOutcome(),
                        c.createdAt(), c.updatedAt()),
                detail.messages().stream().map(CustomerConversationView::message).toList());
    }

    private static CustomerMessage message(Message m) {
        return new CustomerMessage(m.id(), m.senderType(), m.generatedBy(), m.body(),
                m.editedAt(), m.deletedAt(), m.createdAt());
    }
}
