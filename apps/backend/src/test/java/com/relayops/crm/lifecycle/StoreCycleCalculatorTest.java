package com.relayops.crm.lifecycle;

import com.relayops.crm.lifecycle.LifecycleModel.CycleSource;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycle;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 상점 평균 주기(설계서 2부 1장): 기간 [d − 365, d − 1], 간격 전체의 산술평균 올림·하한 7, 간격 30개 미만이면 DEFAULT. */
class StoreCycleCalculatorTest {
    static final LocalDate D = LocalDate.of(2026, 10, 26);

    static List<List<LocalDate>> customersWithGap(int customers, int gapDays, int intervalsEach) {
        List<List<LocalDate>> all = new ArrayList<>();
        for (int c = 0; c < customers; c++) {
            List<LocalDate> dates = new ArrayList<>();
            for (int i = intervalsEach; i >= 0; i--) dates.add(D.minusDays(1L + (long) i * gapDays));
            all.add(dates);
        }
        return all;
    }

    @Test
    void state9_twentyNineIntervalsFallBackToTheDefault() {
        StoreCycle cycle = StoreCycleCalculator.calculate(D, customersWithGap(29, 10, 1), 60);
        assertThat(cycle.source()).isEqualTo(CycleSource.DEFAULT);
        assertThat(cycle.cycleDays()).isEqualTo(60);
        assertThat(cycle.intervalCount()).isEqualTo(29);
        assertThat(cycle.customerCount()).isEqualTo(29);
    }

    @Test
    void thirtyIntervalsUseTheCeiledArithmeticMean() {
        List<List<LocalDate>> customers = new ArrayList<>(customersWithGap(15, 10, 1));
        customers.addAll(customersWithGap(15, 21, 1));
        StoreCycle cycle = StoreCycleCalculator.calculate(D, customers, 60);
        assertThat(cycle.source()).isEqualTo(CycleSource.STORE);
        assertThat(cycle.intervalCount()).isEqualTo(30);
        assertThat(cycle.rawMeanDays()).isEqualByComparingTo("15.5");
        assertThat(cycle.cycleDays()).isEqualTo(16);
    }

    @Test
    void customersWithMoreOrdersContributeMoreIntervals() {
        List<List<LocalDate>> customers = new ArrayList<>(customersWithGap(1, 5, 29));
        customers.addAll(customersWithGap(1, 100, 1));
        StoreCycle cycle = StoreCycleCalculator.calculate(D, customers, 60);
        assertThat(cycle.intervalCount()).isEqualTo(30);
        assertThat(cycle.customerCount()).isEqualTo(2);
        assertThat(cycle.cycleDays()).isEqualTo(9); // (29×5 + 100) / 30 = 8.17 → 9
    }

    @Test
    void theFloorIsSevenDays() {
        StoreCycle cycle = StoreCycleCalculator.calculate(D, customersWithGap(30, 2, 1), 60);
        assertThat(cycle.cycleDays()).isEqualTo(7);
    }

    @Test
    void onlyPairsWhollyInsideTheWindowCountAndTheBasisDayIsExcluded() {
        List<LocalDate> straddle = List.of(D.minusDays(400), D.minusDays(300), D.minusDays(200), D, D.plusDays(5));
        StoreCycle cycle = StoreCycleCalculator.calculate(D, List.of(straddle), 60);
        assertThat(cycle.intervalCount()).as("[d−365, d−1] 안의 연속 쌍은 −300→−200 하나").isEqualTo(1);
    }
}
