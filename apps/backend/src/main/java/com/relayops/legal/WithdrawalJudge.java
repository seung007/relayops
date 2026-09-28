package com.relayops.legal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 청약철회 법정 기한 판정 (LEGAL-DEADLINES.md v2.1, CONTRACTS 6절).
 *
 * <p>날짜 계산은 결정론적이므로 Java가 한다. AI는 이 결과를 문장으로 옮길 뿐 다시 계산하지 않는다.
 * 사실 관계 판단(훼손 책임, 가치 감소, 광고 불일치, 중대 피해)은 하지 않고 사람 검토로 넘긴다(9절).
 */
public final class WithdrawalJudge {
    public static final BigDecimal LATE_INTEREST_ANNUAL_RATE = new BigDecimal("0.15"); // 시행령 제21조의3
    private static final int STATUTORY_PERIOD_DAYS = 7;                              // 제17조 ①
    private static final int REFUND_BUSINESS_DAYS = 3;                               // 제18조 ②

    public enum Basis { WRITTEN_NOTICE_RECEIVED, GOODS_DELIVERED, ADDRESS_KNOWN, OBSTRUCTION_ENDED }

    public enum ExclusionReason {
        DAMAGED_BY_CUSTOMER,  // L-08 제17조 ②1호
        VALUE_DIMINISHED,     // L-09 ②2호
        RESALE_IMPOSSIBLE,    // L-10 ②3호
        SEAL_BROKEN,          // L-11 ②4호
        SERVICE_STARTED,      // L-12 ②5호
        DECREE_SPECIFIED      // L-13 ②6호, 시행령 제21조
    }

    public enum ReturnShippingBearer { CUSTOMER, SELLER }

    public enum RefundBasis { GOODS_RETURNED, WITHDRAWAL_DECLARED }

    public enum Supply { GOODS, SERVICE_OR_DIGITAL, NOT_SUPPLIED }

    // 제17조 ② 단서: 표시·시험 사용 상품 제공(⑥)을 하지 않으면 2호~5호를 적용할 수 없다
    private static final Set<ExclusionReason> NEED_NOTICE = EnumSet.of(
            ExclusionReason.VALUE_DIMINISHED, ExclusionReason.RESALE_IMPOSSIBLE,
            ExclusionReason.SEAL_BROKEN, ExclusionReason.SERVICE_STARTED);

    /**
     * @param withdrawalSentOn 철회 의사를 보낸 날. 서면은 발송한 날 효력이 생긴다(L-07)
     * @param agreedPeriodDays 당사자가 약정한 철회 기간. 7일보다 길 때만 쓴다(L-06)
     * @param goodsSuppliedOn  공급받은 날 또는 공급 시작일. 서면보다 늦으면 기산점이 된다(L-02)
     * @param adMismatchKnownOn 표시·광고와 다름을 안 날 또는 알 수 있었던 날(L-05)
     * @param adMismatchConfirmed 사람이 광고 불일치를 인정함. 인정 전에는 사람 검토로 둔다
     * @param serviceDivisible 가분적인 용역·디지털콘텐츠. 미개시분은 철회할 수 있다(L-12)
     */
    public record Request(
            LocalDate today,
            LocalDate withdrawalSentOn,
            LocalDate writtenNoticeReceivedOn,
            LocalDate goodsSuppliedOn,
            LocalDate addressKnownOn,
            LocalDate obstructionEndedOn,
            Integer agreedPeriodDays,
            boolean adMismatchClaimed,
            LocalDate adMismatchKnownOn,
            boolean adMismatchConfirmed,
            boolean exclusionNoticeGiven,
            boolean customOrderConsentObtained,
            Set<ExclusionReason> claimedExclusions,
            boolean serviceDivisible,
            boolean partialUseClaimed,
            Supply supply,
            LocalDate goodsReturnedOn,
            LocalDate refundedOn
    ) {
        public Request {
            claimedExclusions = claimedExclusions == null ? Set.of() : Set.copyOf(claimedExclusions);
        }
    }

    public record AdMismatchDeadlines(LocalDate fromSupply, LocalDate fromKnowledge, LocalDate effective) {}

    /** CONTRACTS 6절 필드에 판정 근거 규칙과 L-12 미개시분 여부를 더한 결과 */
    public record Judgment(
            Basis basis,
            LocalDate basisDate,
            LocalDate withdrawalDeadline,
            boolean withdrawalExpired,
            Integer daysRemaining,
            Integer agreedLongerPeriodDays,
            boolean adMismatchClaimed,
            AdMismatchDeadlines adMismatchDeadlines,
            boolean exclusionNoticeGiven,
            boolean customOrderConsentObtained,
            List<ExclusionReason> exclusionReasons,
            boolean exclusionApplicable,
            boolean unstartedPortionWithdrawable,
            ReturnShippingBearer returnShippingBearer,
            boolean partialUseClaimed,
            RefundBasis refundBasis,
            LocalDate refundBasisDate,
            LocalDate refundDueAt,
            boolean refundOverdue,
            BigDecimal lateInterestAnnualRate,
            boolean requiresHumanJudgment,
            List<String> humanJudgmentReasons
    ) {}

    private final Predicate<LocalDate> businessDay;

    /** @param businessDay 조직 영업일 달력. 토·일과 설정된 공휴일은 영업일이 아니다(7절) */
    public WithdrawalJudge(Predicate<LocalDate> businessDay) {
        this.businessDay = businessDay;
    }

    public Judgment judge(Request r) {
        List<String> human = new ArrayList<>();

        // 기산점 (L-01~L-04)
        Basis basis = null;
        LocalDate basisDate = null;
        if (r.obstructionEndedOn() != null) {
            basis = Basis.OBSTRUCTION_ENDED;
            basisDate = r.obstructionEndedOn();
        } else if (r.writtenNoticeReceivedOn() != null) {
            boolean suppliedLater = r.goodsSuppliedOn() != null && r.goodsSuppliedOn().isAfter(r.writtenNoticeReceivedOn());
            basis = suppliedLater ? Basis.GOODS_DELIVERED : Basis.WRITTEN_NOTICE_RECEIVED;
            basisDate = suppliedLater ? r.goodsSuppliedOn() : r.writtenNoticeReceivedOn();
        } else if (r.addressKnownOn() != null) {
            basis = Basis.ADDRESS_KNOWN;
            basisDate = r.addressKnownOn();
        } else {
            human.add("BASIS_UNKNOWN"); // 기산점을 원장에서 확인하지 못하면 추정하지 않는다
        }

        // 기한 (L-06 약정 기간, L-07 발송주의)
        Integer agreedLonger = r.agreedPeriodDays() != null && r.agreedPeriodDays() > STATUTORY_PERIOD_DAYS
                ? r.agreedPeriodDays() : null;
        int period = agreedLonger == null ? STATUTORY_PERIOD_DAYS : agreedLonger;
        LocalDate deadline = basisDate == null ? null : basisDate.plusDays(period);
        LocalDate effectiveOn = r.withdrawalSentOn() == null ? r.today() : r.withdrawalSentOn();
        boolean expired = deadline != null && effectiveOn.isAfter(deadline);
        Integer daysRemaining = deadline == null ? null
                : (int) Math.max(0, ChronoUnit.DAYS.between(r.today(), deadline));

        // 광고 불일치 (L-05, L-21): 공급 3개월과 안 날 30일 중 먼저 오는 날
        AdMismatchDeadlines adDeadlines = null;
        if (r.adMismatchClaimed()) {
            LocalDate fromSupply = r.goodsSuppliedOn() == null ? null : r.goodsSuppliedOn().plusMonths(3);
            LocalDate fromKnowledge = r.adMismatchKnownOn() == null ? null : r.adMismatchKnownOn().plusDays(30);
            LocalDate effective = fromSupply == null ? fromKnowledge
                    : fromKnowledge == null ? fromSupply
                    : (fromSupply.isBefore(fromKnowledge) ? fromSupply : fromKnowledge);
            adDeadlines = new AdMismatchDeadlines(fromSupply, fromKnowledge, effective);
            if (r.adMismatchConfirmed()) {
                deadline = effective;
                expired = effective != null && effectiveOn.isAfter(effective);
                daysRemaining = effective == null ? null
                        : (int) Math.max(0, ChronoUnit.DAYS.between(r.today(), effective));
            } else {
                human.add("AD_MISMATCH_CLAIMED"); // 광고와 실제가 다른지는 사람이 판단한다
            }
        }

        // 배제 사유 (L-08~L-14)
        List<ExclusionReason> applicable = new ArrayList<>();
        for (ExclusionReason reason : ExclusionReason.values()) {
            if (!r.claimedExclusions().contains(reason)) continue;
            if (NEED_NOTICE.contains(reason) && !r.exclusionNoticeGiven()) continue;                   // L-14
            if (reason == ExclusionReason.DECREE_SPECIFIED && !r.customOrderConsentObtained()) continue; // L-13
            applicable.add(reason);
        }
        boolean unstartedWithdrawable = applicable.contains(ExclusionReason.SERVICE_STARTED) && r.serviceDivisible();
        boolean exclusionApplicable = !applicable.isEmpty();
        if (exclusionApplicable) human.add("EXCLUSION_CLAIM_REVIEW"); // 해당 여부는 사람 검토 (6절 흐름)
        if (applicable.contains(ExclusionReason.DECREE_SPECIFIED)) human.add("CUSTOM_ORDER_SERIOUS_HARM"); // L-13
        if (r.partialUseClaimed()) human.add("PARTIAL_USE_CLAIMED"); // L-22

        // 반품비 (L-20, L-21)
        ReturnShippingBearer bearer = r.adMismatchClaimed() && r.adMismatchConfirmed()
                ? ReturnShippingBearer.SELLER : ReturnShippingBearer.CUSTOMER;

        // 환급 기산점 (L-15~L-17)과 3영업일
        Supply supply = r.supply() == null ? Supply.GOODS : r.supply();
        RefundBasis refundBasis = supply == Supply.GOODS ? RefundBasis.GOODS_RETURNED : RefundBasis.WITHDRAWAL_DECLARED;
        LocalDate refundBasisDate = supply == Supply.GOODS ? r.goodsReturnedOn() : r.withdrawalSentOn();
        LocalDate refundDueAt = refundBasisDate == null ? null : addBusinessDays(refundBasisDate, REFUND_BUSINESS_DAYS);
        LocalDate settledOn = r.refundedOn() == null ? r.today() : r.refundedOn();
        boolean refundOverdue = refundDueAt != null && settledOn.isAfter(refundDueAt);

        return new Judgment(basis, basisDate, deadline, expired, daysRemaining, agreedLonger,
                r.adMismatchClaimed(), adDeadlines, r.exclusionNoticeGiven(), r.customOrderConsentObtained(),
                List.copyOf(applicable), exclusionApplicable, unstartedWithdrawable, bearer, r.partialUseClaimed(),
                refundBasis, refundBasisDate, refundDueAt, refundOverdue, LATE_INTEREST_ANNUAL_RATE,
                !human.isEmpty(), List.copyOf(human));
    }

    /** 기준일 다음 날부터 세어 {@code days}번째 영업일 (L-15~L-17) */
    public LocalDate addBusinessDays(LocalDate start, int days) {
        LocalDate cursor = start;
        int counted = 0;
        while (counted < days) {
            cursor = cursor.plusDays(1);
            if (businessDay.test(cursor)) counted++;
        }
        return cursor;
    }

    /**
     * L-18 지연배상금: 환급 기한 다음 날부터 환급한 날까지 연 15%. 원 미만은 현재 버린다. 문서에 규정 없음, MVP 2에서 결정(LEGAL 12절).
     */
    public static long lateInterest(long refundAmount, LocalDate refundDueAt, LocalDate refundedOn) {
        long delayDays = Math.max(0, ChronoUnit.DAYS.between(refundDueAt, refundedOn));
        return BigDecimal.valueOf(refundAmount).multiply(LATE_INTEREST_ANNUAL_RATE)
                .multiply(BigDecimal.valueOf(delayDays))
                .divide(BigDecimal.valueOf(365), 0, RoundingMode.DOWN).longValueExact();
    }

    /**
     * L-22 일부 사용 비용 (시행령 제24조): 소모성 부품의 공급 비용, 또는 다수의 동일한 가분물 중 소비된 부분의 공급 비용만 청구할 수 있다.
     * 둘 다 아니면 0이다.
     */
    public static long partialUseClaimable(boolean consumablePartResaleImpaired, long consumablePartSupplyCost,
                                           boolean divisibleIdenticalUnits, int consumedUnits, long unitSupplyCost) {
        if (consumablePartResaleImpaired) return consumablePartSupplyCost;
        if (divisibleIdenticalUnits) return Math.multiplyExact((long) consumedUnits, unitSupplyCost);
        return 0;
    }
}
