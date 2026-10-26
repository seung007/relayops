package com.relayops.crm.risk;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** 관계 위험 점수의 입력과 출력(설계서 2부 3장). 점수는 모델 확률이 아니라 불리한 경험이 확인된 서로 다른 상담 수다. */
public final class RiskModel {
    public static final int WINDOW_DAYS = 90;
    public static final int EPISODE_THRESHOLD = 2;

    private RiskModel() {
    }

    /** 2부 3장 근거 조건 가~마. */
    public enum Condition {
        CUSTOMER_UNRESOLVED, SAME_ISSUE_REINQUIRY, FAILED_CLOSE, LOW_SATISFACTION, CONFIRMED_HIGH_VOC
    }

    /** 원천 사건별 유효 revision을 고른 뒤의 근거 하나. 취소된 근거는 cancelled. */
    public record Evidence(long conversationId, Condition condition, String sourceRef, Instant experiencedAt, boolean cancelled) {
    }

    public record Score(LocalDate basisDate, int score, List<Long> conversations, List<Evidence> counted, List<Evidence> severeReview) {
    }

    /** 위험 구간 [start, end). 끝나지 않았으면 end = null. */
    public record Episode(LocalDate start, LocalDate end) {
    }
}
