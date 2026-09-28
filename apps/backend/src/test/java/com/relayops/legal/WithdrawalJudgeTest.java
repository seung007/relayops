package com.relayops.legal;

import com.relayops.legal.WithdrawalJudge.Basis;
import com.relayops.legal.WithdrawalJudge.ExclusionReason;
import com.relayops.legal.WithdrawalJudge.Judgment;
import com.relayops.legal.WithdrawalJudge.RefundBasis;
import com.relayops.legal.WithdrawalJudge.ReturnShippingBearer;
import com.relayops.legal.WithdrawalJudge.Supply;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** LEGAL-DEADLINES.md 10절 인수 조건 AC-LEGAL-01~24. 날짜는 2026년 9월(9/1 화요일) 기준이다. */
class WithdrawalJudgeTest {
    private static final Set<LocalDate> HOLIDAYS = Set.of(day(24), day(25)); // 시험용 공휴일(추석 연휴 가정)
    private final WithdrawalJudge judge = new WithdrawalJudge(date ->
            date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY && !HOLIDAYS.contains(date));

    @Test void ac01_withinSevenDaysOfWrittenNotice() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(6)).build());
        assertThat(j.basis()).isEqualTo(Basis.WRITTEN_NOTICE_RECEIVED);
        assertThat(j.withdrawalDeadline()).isEqualTo(day(8));
        assertThat(j.withdrawalExpired()).isFalse();
        assertThat(j.returnShippingBearer()).isEqualTo(ReturnShippingBearer.CUSTOMER);
        assertThat(j.requiresHumanJudgment()).isFalse();
    }

    @Test void ac02_ninthDayIsExpired() {
        assertThat(judge.judge(req().notice(day(1)).sent(day(10)).build()).withdrawalExpired()).isTrue();
    }

    @Test void ac03_laterSupplyMovesTheBasis() {
        Judgment j = judge.judge(req().notice(day(1)).supplied(day(5)).sent(day(11)).build());
        assertThat(j.basis()).isEqualTo(Basis.GOODS_DELIVERED);
        assertThat(j.withdrawalDeadline()).isEqualTo(day(12));
        assertThat(j.withdrawalExpired()).isFalse();
    }

    @Test void ac04_addressKnownWhenNoWrittenNotice() {
        Judgment j = judge.judge(req().addressKnown(day(3)).sent(day(6)).build());
        assertThat(j.basis()).isEqualTo(Basis.ADDRESS_KNOWN);
        assertThat(j.withdrawalExpired()).isFalse();
    }

    @Test void ac05_obstructionEndRestartsThePeriod() {
        Judgment j = judge.judge(req().notice(day(1)).obstructionEnded(day(20)).sent(day(22)).build());
        assertThat(j.basis()).isEqualTo(Basis.OBSTRUCTION_ENDED);
        assertThat(j.withdrawalExpired()).isFalse();
    }

    @Test void ac06_adMismatchAfterSevenDaysGoesToHuman() {
        Judgment j = judge.judge(req().notice(day(1)).supplied(day(1)).sent(day(10)).adMismatch(day(9), false).build());
        assertThat(j.withdrawalExpired()).isTrue(); // 단순 변심 기준으로는 지났다
        assertThat(j.adMismatchDeadlines().effective()).isEqualTo(LocalDate.of(2026, 10, 9)); // 3개월과 30일 중 먼저
        assertThat(j.humanJudgmentReasons()).contains("AD_MISMATCH_CLAIMED");
    }

    @Test void ac07_confirmedAdMismatchShiftsReturnCostToSeller() {
        Judgment j = judge.judge(req().notice(day(1)).supplied(day(1)).sent(day(10)).adMismatch(day(9), true).build());
        assertThat(j.returnShippingBearer()).isEqualTo(ReturnShippingBearer.SELLER);
        assertThat(j.withdrawalExpired()).isFalse();
        assertThat(j.humanJudgmentReasons()).doesNotContain("AD_MISMATCH_CLAIMED");
    }

    @Test void ac08_writtenWithdrawalCountsFromSendingDay() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(8)).today(day(9)).build()); // 도달은 9일
        assertThat(j.withdrawalExpired()).isFalse();
    }

    @Test void ac09_noNoticeMeansUsedGoodsCannotBeRefused() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).claim(ExclusionReason.VALUE_DIMINISHED).build());
        assertThat(j.exclusionApplicable()).isFalse();
        assertThat(j.requiresHumanJudgment()).isFalse(); // 철회 수용
    }

    @Test void ac10_noticeGivenSendsUsedGoodsToHuman() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).notice(true).claim(ExclusionReason.VALUE_DIMINISHED).build());
        assertThat(j.exclusionApplicable()).isTrue();
        assertThat(j.exclusionReasons()).containsExactly(ExclusionReason.VALUE_DIMINISHED);
        assertThat(j.requiresHumanJudgment()).isTrue();
    }

    @Test void ac11_startedDigitalContentIsNotAutoAccepted() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).supply(Supply.SERVICE_OR_DIGITAL)
                .notice(true).claim(ExclusionReason.SERVICE_STARTED).build());
        assertThat(j.exclusionApplicable()).isTrue();
        assertThat(j.requiresHumanJudgment()).isTrue();
    }

    @Test void ac12_unstartedPortionOfDivisibleContentIsWithdrawable() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).supply(Supply.SERVICE_OR_DIGITAL)
                .notice(true).claim(ExclusionReason.SERVICE_STARTED).divisible().build());
        assertThat(j.unstartedPortionWithdrawable()).isTrue();
    }

    @Test void ac13_goodsRefundClockStartsOnReturnNotWithdrawal() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(1)).today(day(10)).build());
        assertThat(j.refundBasis()).isEqualTo(RefundBasis.GOODS_RETURNED);
        assertThat(j.refundBasisDate()).isNull();
        assertThat(j.refundOverdue()).isFalse();
    }

    @Test void ac14_goodsReturnedPlusThreeBusinessDaysIsOverdue() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(1)).returned(day(1)).today(day(7)).build());
        assertThat(j.refundDueAt()).isEqualTo(day(4));
        assertThat(j.refundOverdue()).isTrue();
    }

    @Test void ac15_serviceRefundCountsFromWithdrawal() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(1)).supply(Supply.SERVICE_OR_DIGITAL).today(day(7)).build());
        assertThat(j.refundBasis()).isEqualTo(RefundBasis.WITHDRAWAL_DECLARED);
        assertThat(j.refundBasisDate()).isEqualTo(day(1));
        assertThat(j.refundOverdue()).isTrue();
    }

    @Test void ac16_notSuppliedRefundCountsFromWithdrawal() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(1)).supply(Supply.NOT_SUPPLIED).today(day(7)).build());
        assertThat(j.refundBasis()).isEqualTo(RefundBasis.WITHDRAWAL_DECLARED);
        assertThat(j.refundOverdue()).isTrue();
    }

    @Test void ac17_fiveDayDelayAccruesFifteenPercentAnnualInterest() {
        // 100,000원 × 0.15 × 5 / 365 = 205.47… → 원 미만 버림
        assertThat(WithdrawalJudge.lateInterest(100_000, day(4), day(9))).isEqualTo(205);
        assertThat(WithdrawalJudge.LATE_INTEREST_ANNUAL_RATE).isEqualByComparingTo("0.15");
    }

    @Test void ac18_weekendIsSkipped() {
        assertThat(judge.addBusinessDays(day(4), 3)).isEqualTo(day(9)); // 금 → 월·화·수
    }

    @Test void ac19_configuredHolidaysAreSkipped() {
        assertThat(judge.addBusinessDays(day(23), 3)).isEqualTo(day(30)); // 24·25 공휴일, 26·27 주말
    }

    @Test void ac20_longerAgreedPeriodApplies() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(11)).agreed(14).build());
        assertThat(j.agreedLongerPeriodDays()).isEqualTo(14);
        assertThat(j.withdrawalExpired()).isFalse();
    }

    @Test void ac21_customOrderWithoutWrittenConsentCannotBeRefused() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).notice(true).claim(ExclusionReason.DECREE_SPECIFIED).build());
        assertThat(j.exclusionApplicable()).isFalse();
        assertThat(j.requiresHumanJudgment()).isFalse();
    }

    @Test void ac22_customOrderWithConsentGoesToHuman() {
        Judgment j = judge.judge(req().notice(day(1)).sent(day(3)).consent().claim(ExclusionReason.DECREE_SPECIFIED).build());
        assertThat(j.exclusionApplicable()).isTrue();
        assertThat(j.humanJudgmentReasons()).contains("CUSTOM_ORDER_SERIOUS_HARM");
    }

    @Test void ac23_partialUseOfNonConsumableCannotBeCharged() {
        assertThat(WithdrawalJudge.partialUseClaimable(false, 20_000, false, 0, 0)).isZero();
    }

    @Test void ac24_onlyConsumedDivisibleUnitsCanBeCharged() {
        assertThat(WithdrawalJudge.partialUseClaimable(false, 0, true, 3, 5_000)).isEqualTo(15_000);
    }

    @Test void unknownBasisIsNotGuessed() {
        Judgment j = judge.judge(req().sent(day(3)).build());
        assertThat(j.basis()).isNull();
        assertThat(j.withdrawalExpired()).isFalse();
        assertThat(j.humanJudgmentReasons()).contains("BASIS_UNKNOWN");
    }

    private static LocalDate day(int dayOfMonth) {
        return LocalDate.of(2026, 9, dayOfMonth);
    }

    private static Builder req() {
        return new Builder();
    }

    private static final class Builder {
        LocalDate today, sent, notice, supplied, address, obstruction, adKnown, returned, refunded;
        Integer agreed;
        boolean ad, adConfirmed, exclusionNotice, consent, divisible, partialUse;
        Set<ExclusionReason> claims = Set.of();
        Supply supply = Supply.GOODS;

        Builder notice(LocalDate value) { notice = value; return this; }
        Builder notice(boolean given) { exclusionNotice = given; return this; }
        Builder sent(LocalDate value) { sent = value; return this; }
        Builder today(LocalDate value) { today = value; return this; }
        Builder supplied(LocalDate value) { supplied = value; return this; }
        Builder addressKnown(LocalDate value) { address = value; return this; }
        Builder obstructionEnded(LocalDate value) { obstruction = value; return this; }
        Builder agreed(int days) { agreed = days; return this; }
        Builder adMismatch(LocalDate known, boolean confirmed) { ad = true; adKnown = known; adConfirmed = confirmed; return this; }
        Builder claim(ExclusionReason reason) { claims = Set.of(reason); return this; }
        Builder consent() { consent = true; return this; }
        Builder divisible() { divisible = true; return this; }
        Builder supply(Supply value) { supply = value; return this; }
        Builder returned(LocalDate value) { returned = value; return this; }

        WithdrawalJudge.Request build() {
            return new WithdrawalJudge.Request(today == null ? sent : today, sent, notice, supplied, address, obstruction,
                    agreed, ad, adKnown, adConfirmed, exclusionNotice, consent, claims, divisible, partialUse, supply,
                    returned, refunded);
        }
    }
}
