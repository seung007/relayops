package com.relayops.crm.lifecycle;

import com.relayops.crm.lifecycle.LifecycleModel.CycleSource;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycle;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;

/**
 * 상점 평균 주기(설계서 2부 1장). d 행은 구매일이 [d − 365, d − 1]인 주문만 쓰고, 같은 고객의 서로 다른 구매일 중
 * 연속한 두 날짜가 모두 기간 안일 때의 차이를 모은 산술평균을 올림, 하한 7일. 간격 수 &lt; 30이면 회사 기본값(출처 DEFAULT).
 */
public final class StoreCycleCalculator {
    public static final int WINDOW_DAYS = 365;
    public static final int MIN_INTERVALS = 30;
    public static final int MIN_CYCLE_DAYS = 7;

    private StoreCycleCalculator() {
    }

    /** @param purchaseDatesByCustomer 고객마다 서로 다른 유효 구매일을 오름차순으로 */
    public static StoreCycle calculate(LocalDate cycleDate, Collection<List<LocalDate>> purchaseDatesByCustomer, int defaultCycleDays) {
        LocalDate windowStart = cycleDate.minusDays(WINDOW_DAYS);
        LocalDate windowEnd = cycleDate.minusDays(1);
        long sum = 0;
        int intervals = 0;
        int customers = 0;
        for (List<LocalDate> dates : purchaseDatesByCustomer) {
            int before = intervals;
            LocalDate previous = null;
            for (LocalDate date : dates) {
                boolean inWindow = !date.isBefore(windowStart) && !date.isAfter(windowEnd);
                if (!inWindow) {
                    previous = null;
                    if (date.isAfter(windowEnd)) break;
                    continue;
                }
                if (previous != null) {
                    sum += ChronoUnit.DAYS.between(previous, date);
                    intervals++;
                }
                previous = date;
            }
            if (intervals > before) customers++;
        }
        if (intervals < MIN_INTERVALS) {
            BigDecimal raw = intervals == 0 ? null : BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(intervals), 6, RoundingMode.HALF_UP);
            return new StoreCycle(cycleDate, defaultCycleDays, raw, CycleSource.DEFAULT, intervals, customers, 0);
        }
        BigDecimal raw = BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(intervals), 6, RoundingMode.HALF_UP);
        int days = Math.max(MIN_CYCLE_DAYS, BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(intervals), 0, RoundingMode.CEILING).intValueExact());
        return new StoreCycle(cycleDate, days, raw, CycleSource.STORE, intervals, customers, 0);
    }
}
