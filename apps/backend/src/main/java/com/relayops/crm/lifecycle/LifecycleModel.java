package com.relayops.crm.lifecycle;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 고객 생애 단계 계산의 입력과 출력(설계서 2부 1장). 계산은 원천 유효 주문·일별 상점 주기·회사 설정만으로 다시 할 수 있어야 한다.
 */
public final class LifecycleModel {
    /** 계산 방식 이름. 규칙을 바꾸면 올린다(설계서 2부 1장 "calc_version"). */
    public static final String CALC_VERSION = "lifecycle-2026-10-26.1";

    private LifecycleModel() {
    }

    /** 상태표 순서(위에서부터 처음 맞는 것 하나). */
    public enum Stage {
        SIGNED_UP_ONLY, RETURNED, CHURNED, NEW, OVERDUE_FIRST, ACTIVE, OVERDUE_REPEAT
    }

    public enum CycleSource { STORE, DEFAULT }

    /** 유효 주문(결제 성공, 취소·전액 환불 제외). 구매일은 회사 시간대의 날짜. 정렬은 (paidAt, orderId). */
    public record ValidOrder(long orderId, Instant paidAt, LocalDate purchaseDate) implements Comparable<ValidOrder> {
        @Override
        public int compareTo(ValidOrder other) {
            int byTime = paidAt.compareTo(other.paidAt);
            return byTime != 0 ? byTime : Long.compare(orderId, other.orderId);
        }
    }

    /** 회사값. 이탈 배수(시작 2), 신규 일수(시작 90), 표본 부족 때 상점 주기(시작 60, 7 이상). */
    public record Settings(int churnMultiplier, int newDays, int defaultStoreCycleDays, long version) {
        public Settings {
            if (churnMultiplier < 1) throw new IllegalArgumentException("churnMultiplier must be >= 1");
            if (newDays < 1) throw new IllegalArgumentException("newDays must be >= 1");
            if (defaultStoreCycleDays < 7) throw new IllegalArgumentException("defaultStoreCycleDays must be >= 7");
        }
    }

    /** 일별 상점 주기 한 행. cycleDate d의 값은 [d − 365, d − 1] 구매일만으로 계산한다. */
    public record StoreCycle(LocalDate cycleDate, int cycleDays, BigDecimal rawMeanDays, CycleSource source,
                             int intervalCount, int customerCount, int revision) {
    }

    @FunctionalInterface
    public interface StoreCycleLookup {
        StoreCycle at(LocalDate date);
    }

    /** 복귀 사건. 진입 때 주기와 끝나는 날(포함)을 고정한다. */
    public record ReturnEvent(long returnOrderId, Instant returnStartedAt, LocalDate returnStartDate, int returnCycleDays,
                              LocalDate returnUntil, StoreCycle storeCycleUsed) {
    }

    /** 판단에 쓴 실제 값. 고객 가치(금액·등급)는 넣지 않는다. */
    public record Facts(int orderCount, LocalDate lastPurchaseDate, Long daysSinceLastPurchase, Integer personalCycleDays,
                        boolean personalCycleFromStore, int storeCycleDays, int churnBoundaryDays, int newDays) {
    }

    public record Result(Stage stage, String reasonCode, LocalDate basisDate, Facts facts, StoreCycle storeCycle,
                         ReturnEvent activeReturn, boolean personalCycleOverChurnBoundary) {
    }
}
