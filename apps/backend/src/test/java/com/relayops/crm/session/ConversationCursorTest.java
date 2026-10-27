package com.relayops.crm.session;

import com.relayops.conversation.ConversationRepository.PageKey;
import com.relayops.conversation.ConversationService.InquiryType;
import com.relayops.conversation.ConversationService.QueueKey;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 다음 쪽 표시의 왕복·거절(R1). 시각은 마이크로초까지 그대로 돌아와야 같은 행에서 이어진다. */
class ConversationCursorTest {
    static final PageKey KEY = new PageKey(1, 0, Instant.parse("2026-10-27T01:02:03.123456Z"), 2, 0,
            Instant.EPOCH, Instant.parse("2026-10-26T23:59:59.000001Z"), 42);

    @Test
    void roundTripsEveryValueForTheSameQueueAndType() {
        assertThat(ConversationCursor.decode(ConversationCursor.encode(QueueKey.EXCEPTION_APPROVAL, InquiryType.POLICY, KEY),
                QueueKey.EXCEPTION_APPROVAL, InquiryType.POLICY)).isEqualTo(KEY);
        assertThat(ConversationCursor.decode(ConversationCursor.encode(QueueKey.ALL, null, KEY), QueueKey.ALL, null)).isEqualTo(KEY);
    }

    @Test
    void rejectsOtherQueueOtherTypeAndMalformedValues() {
        String cursor = ConversationCursor.encode(QueueKey.ALL, null, KEY);
        assertThatThrownBy(() -> ConversationCursor.decode(cursor, QueueKey.CLOSED, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConversationCursor.decode(cursor, QueueKey.ALL, InquiryType.SHIPPING)).isInstanceOf(IllegalArgumentException.class);
        for (String body : new String[]{"v2|ALL||0|0|0|0|0|0|0|1", "v1|ALL||2|0|0|0|0|0|0|1", "v1|ALL||0|0|0|0|0|0|0|0",
                "v1|ALL||0|0|99999999999999999999|0|0|0|0|1", "v1|ALL||0|0|0|0|0|0|0|1|9", "v1|ALL||0|0|0|0|0|0|0|1'--"}) {
            String bad = Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> ConversationCursor.decode(bad, QueueKey.ALL, null)).as(body).isInstanceOf(IllegalArgumentException.class);
        }
        for (String bad : new String[]{"", "a b", "x".repeat(ConversationCursor.MAX_LENGTH + 1), "+/=="}) {
            assertThatThrownBy(() -> ConversationCursor.decode(bad, QueueKey.ALL, null)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
