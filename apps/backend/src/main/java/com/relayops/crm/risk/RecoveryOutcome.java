package com.relayops.crm.risk;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 회복 진입의 37일 관측 결과(설계서 2부 3장 "37일 관측 결과"). 창은 [entered_at, entered_at + 37일) 고정.
 * 확인 뒤 새 불리한 경험은 경험 발생 시각으로 비교하고, 확인과 같은 시각이면 있는 것으로 본다(순서를 입증할 수 없음).
 */
public final class RecoveryOutcome {
    public static final Duration WINDOW = Duration.ofDays(37);

    public enum Result {
        OBSERVING, CONFIRMED_NO_FOLLOWUP_COMPLAINT, CONFIRMED_WITH_FOLLOWUP_COMPLAINT,
        UNCONFIRMED_WITH_ADDITIONAL_COMPLAINT, UNCONFIRMED_NO_ADDITIONAL_COMPLAINT
    }

    private RecoveryOutcome() {
    }

    /**
     * @param firstFullConfirmationAt 진입 뒤 현재 근거 전체를 확인한 최초 유효 고객 응답 시각(없으면 null). 창 밖 확인은 확인으로 보지 않는다.
     * @param adverseExperiencedAt    새 불리한 경험들의 경험 발생 시각
     */
    public static Result classify(Instant enteredAt, Instant firstFullConfirmationAt, List<Instant> adverseExperiencedAt, Instant now) {
        Instant end = enteredAt.plus(WINDOW);
        if (now.isBefore(end)) return Result.OBSERVING;
        boolean confirmed = firstFullConfirmationAt != null && !firstFullConfirmationAt.isBefore(enteredAt) && firstFullConfirmationAt.isBefore(end);
        Instant after = confirmed ? firstFullConfirmationAt : enteredAt;
        boolean adverse = adverseExperiencedAt.stream().anyMatch(t -> !t.isBefore(after) && t.isBefore(end));
        if (confirmed) return adverse ? Result.CONFIRMED_WITH_FOLLOWUP_COMPLAINT : Result.CONFIRMED_NO_FOLLOWUP_COMPLAINT;
        return adverse ? Result.UNCONFIRMED_WITH_ADDITIONAL_COMPLAINT : Result.UNCONFIRMED_NO_ADDITIONAL_COMPLAINT;
    }
}
