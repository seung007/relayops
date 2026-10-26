package com.relayops.crm.lifecycle;

import com.relayops.crm.lifecycle.LifecycleModel.Facts;
import com.relayops.crm.lifecycle.LifecycleModel.Result;
import com.relayops.crm.lifecycle.LifecycleModel.ReturnEvent;
import com.relayops.crm.lifecycle.LifecycleModel.Settings;
import com.relayops.crm.lifecycle.LifecycleModel.Stage;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycle;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycleLookup;
import com.relayops.crm.lifecycle.LifecycleModel.ValidOrder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 고객 생애 단계(설계서 2부 1장 상태표). 저장된 어제 상태 없이 유효 주문·일별 상점 주기·회사 설정만으로 계산한다.
 * 복귀는 주문을 (paidAt, orderId) 순서로 읽어, 각 주문 앞의 주문만으로 그 구매일의 상태를 구해 이탈이면 복귀 사건을 만든다.
 */
public final class LifecycleCalculator {
    private LifecycleCalculator() {
    }

    /** 기준일 d의 상태. d보다 뒤 구매일의 주문은 d의 입력이 아니므로 쓰지 않는다(미래 주문 격리는 호출하는 쪽이 한다). */
    public static Result classify(List<ValidOrder> orders, LocalDate basisDate, Settings settings, StoreCycleLookup cycles) {
        List<ValidOrder> sorted = orders.stream().filter(o -> !o.purchaseDate().isAfter(basisDate)).sorted().toList();
        List<ReturnEvent> returns = returnEvents(sorted, settings, cycles);
        return classifyWith(sorted, basisDate, settings, cycles.at(basisDate), returns);
    }

    /** 주문마다 그 앞 주문만으로 구매일의 상태를 계산해 이탈이면 복귀 사건을 만든다. */
    public static List<ReturnEvent> returnEvents(List<ValidOrder> sortedOrders, Settings settings, StoreCycleLookup cycles) {
        List<ReturnEvent> events = new ArrayList<>();
        for (int i = 1; i < sortedOrders.size(); i++) {
            ValidOrder order = sortedOrders.get(i);
            List<ValidOrder> prior = sortedOrders.subList(0, i);
            StoreCycle cycle = cycles.at(order.purchaseDate());
            Result before = classifyWith(prior, order.purchaseDate(), settings, cycle, events);
            if (before.stage() == Stage.CHURNED) {
                int cycleDays = before.facts().personalCycleDays();
                events.add(new ReturnEvent(order.orderId(), order.paidAt(), order.purchaseDate(), cycleDays,
                        order.purchaseDate().plusDays(cycleDays), cycle));
            }
        }
        return events;
    }

    static Result classifyWith(List<ValidOrder> sorted, LocalDate d, Settings settings, StoreCycle cycle, List<ReturnEvent> returns) {
        int s = cycle.cycleDays();
        int boundary = s * settings.churnMultiplier();
        int n = sorted.size();
        if (n == 0) {
            return new Result(Stage.SIGNED_UP_ONLY, "NO_VALID_ORDER", d,
                    new Facts(0, null, null, null, false, s, boundary, settings.newDays()), cycle, null, false);
        }
        List<LocalDate> dates = sorted.stream().map(ValidOrder::purchaseDate).distinct().sorted().toList();
        LocalDate last = dates.get(dates.size() - 1);
        long e = ChronoUnit.DAYS.between(last, d);
        boolean fromStore = dates.size() == 1;
        int c = fromStore ? s : personalCycle(dates);
        Facts facts = new Facts(n, last, e, c, fromStore, s, boundary, settings.newDays());
        boolean overBoundary = n >= 2 && !fromStore && c > boundary;

        ValidOrder lastOrder = sorted.get(n - 1);
        for (int i = returns.size() - 1; i >= 0; i--) {
            ReturnEvent event = returns.get(i);
            if (event.returnOrderId() != lastOrder.orderId()) continue;
            if (!d.isBefore(event.returnStartDate()) && !d.isAfter(event.returnUntil())) {
                return new Result(Stage.RETURNED, "RETURN_WINDOW", d, facts, cycle, event, overBoundary);
            }
        }
        if (e > boundary) return new Result(Stage.CHURNED, "DAYS_SINCE_OVER_CHURN_BOUNDARY", d, facts, cycle, null, overBoundary);
        if (n == 1) {
            return e <= Math.max(settings.newDays(), s)
                    ? new Result(Stage.NEW, "SINGLE_ORDER_WITHIN_NEW_DAYS", d, facts, cycle, null, false)
                    : new Result(Stage.OVERDUE_FIRST, "SINGLE_ORDER_PAST_NEW_DAYS", d, facts, cycle, null, false);
        }
        return e <= c
                ? new Result(Stage.ACTIVE, "WITHIN_PERSONAL_CYCLE", d, facts, cycle, null, overBoundary)
                : new Result(Stage.OVERDUE_REPEAT, "PAST_PERSONAL_CYCLE", d, facts, cycle, null, overBoundary);
    }

    /** 서로 다른 구매일 사이 연속 간격의 중앙값, 올림, 하한 7일. */
    static int personalCycle(List<LocalDate> distinctSortedDates) {
        List<Long> gaps = new ArrayList<>();
        for (int i = 1; i < distinctSortedDates.size(); i++) {
            gaps.add(ChronoUnit.DAYS.between(distinctSortedDates.get(i - 1), distinctSortedDates.get(i)));
        }
        gaps.sort(Long::compare);
        int m = gaps.size();
        BigDecimal median = m % 2 == 1
                ? BigDecimal.valueOf(gaps.get(m / 2))
                : BigDecimal.valueOf(gaps.get(m / 2 - 1) + gaps.get(m / 2)).divide(BigDecimal.valueOf(2), 1, RoundingMode.UNNECESSARY);
        return Math.max(StoreCycleCalculator.MIN_CYCLE_DAYS, median.setScale(0, RoundingMode.CEILING).intValueExact());
    }
}
