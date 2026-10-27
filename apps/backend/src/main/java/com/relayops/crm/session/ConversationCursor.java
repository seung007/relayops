package com.relayops.crm.session;

import com.relayops.conversation.ConversationRepository.PageKey;
import com.relayops.conversation.ConversationService;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * 상담 목록 다음 쪽 표시(R1). 마지막 행의 순서 열쇠 값만 담고 회사·사용자는 담지 않는다(회사 범위는 늘 세션에서 정함).
 * 만든 큐·문의 유형과 다른 요청에 쓰면 거절한다. 형식: base64url("v1|큐|유형|o|an|at|p|dn|d|u|id"), 시각은 epoch 마이크로초.
 */
final class ConversationCursor {
    static final int MAX_LENGTH = 256;
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9_-]{1," + MAX_LENGTH + "}");
    private static final Pattern BODY = Pattern.compile(
            "v1\\|[A-Z_]{1,40}\\|[A-Z_]{0,40}\\|[01]\\|[01]\\|-?\\d{1,19}\\|[0-2]\\|[01]\\|-?\\d{1,19}\\|-?\\d{1,19}\\|\\d{1,19}");

    private ConversationCursor() {
    }

    static String encode(ConversationService.QueueKey queue, ConversationService.InquiryType type, PageKey key) {
        String body = String.join("|", "v1", queue.name(), type == null ? "" : type.name(),
                Integer.toString(key.overdueLast()), Integer.toString(key.noApproval()), Long.toString(micros(key.approvalAt())),
                Integer.toString(key.priority()), Integer.toString(key.noDue()), Long.toString(micros(key.dueAt())),
                Long.toString(micros(key.updatedAt())), Long.toString(key.id()));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8));
    }

    /** @throws IllegalArgumentException 형식이 틀리거나 다른 큐·유형에서 만든 표시 */
    static PageKey decode(String cursor, ConversationService.QueueKey queue, ConversationService.InquiryType type) {
        if (cursor == null || !TEXT.matcher(cursor).matches()) throw new IllegalArgumentException("cursor");
        String body = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        if (!BODY.matcher(body).matches()) throw new IllegalArgumentException("cursor");
        String[] f = body.split("\\|", -1);
        if (!f[1].equals(queue.name()) || !f[2].equals(type == null ? "" : type.name())) throw new IllegalArgumentException("cursor");
        long id = Long.parseLong(f[10]);
        if (id <= 0) throw new IllegalArgumentException("cursor");
        return new PageKey(Integer.parseInt(f[3]), Integer.parseInt(f[4]), instant(f[5]), Integer.parseInt(f[6]),
                Integer.parseInt(f[7]), instant(f[8]), instant(f[9]), id);
    }

    private static long micros(Instant at) {
        return Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1_000);
    }

    private static final Instant EARLIEST = Instant.parse("1900-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59Z");

    private static Instant instant(String micros) {
        long value = Long.parseLong(micros);
        if (value < micros(EARLIEST) || value > micros(LATEST)) throw new IllegalArgumentException("cursor");
        return Instant.EPOCH.plus(value, ChronoUnit.MICROS);
    }
}
