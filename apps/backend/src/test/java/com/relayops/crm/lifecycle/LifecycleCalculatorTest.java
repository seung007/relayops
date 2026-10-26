package com.relayops.crm.lifecycle;

import com.relayops.crm.lifecycle.LifecycleModel.CycleSource;
import com.relayops.crm.lifecycle.LifecycleModel.Result;
import com.relayops.crm.lifecycle.LifecycleModel.Settings;
import com.relayops.crm.lifecycle.LifecycleModel.Stage;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycle;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycleLookup;
import com.relayops.crm.lifecycle.LifecycleModel.ValidOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** 설계서 2부 1장 "경계 사례" 표와 복귀 판정. 순수 계산이라 DB 없이 돈다. */
class LifecycleCalculatorTest {
    static final LocalDate D = LocalDate.of(2026, 10, 26);
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final Settings SETTINGS = new Settings(2, 90, 60, 1);

    static StoreCycleLookup fixed(int s) {
        return date -> new StoreCycle(date, s, null, CycleSource.STORE, 30, 10, 0);
    }

    /** 기준일에서 며칠 전에 산 주문들. 같은 날이면 주문 번호 순. */
    static List<ValidOrder> ordersDaysAgo(long... daysAgo) {
        List<ValidOrder> orders = new ArrayList<>();
        for (int i = 0; i < daysAgo.length; i++) {
            LocalDate date = D.minusDays(daysAgo[i]);
            orders.add(new ValidOrder(i + 1, date.atTime(12, 0).plusMinutes(i).atZone(SEOUL).toInstant(), date));
        }
        return orders;
    }

    static Stage stage(int s, long... daysAgo) {
        return LifecycleCalculator.classify(ordersDaysAgo(daysAgo), D, SETTINGS, fixed(s)).stage();
    }

    @Test
    void state4_noOrderIsSignedUpOnly() {
        Result result = LifecycleCalculator.classify(List.of(), D, SETTINGS, fixed(30));
        assertThat(result.stage()).isEqualTo(Stage.SIGNED_UP_ONLY);
        assertThat(result.facts().orderCount()).isZero();
    }

    @Test
    void state1_longStoreCycleKeepsAHundredDayFirstBuyerNew() {
        assertThat(stage(120, 100)).isEqualTo(Stage.NEW);
    }

    @ParameterizedTest(name = "상태11~13 s={0}, e={1} → {2}")
    @CsvSource({
            "30,60,NEW", "30,61,CHURNED", "30,80,CHURNED",
            "60,90,NEW", "60,91,OVERDUE_FIRST", "60,120,OVERDUE_FIRST", "60,121,CHURNED",
            "120,120,NEW", "120,121,OVERDUE_FIRST", "120,240,OVERDUE_FIRST", "120,241,CHURNED"})
    void singleBuyerBoundaries(int s, long e, Stage expected) {
        assertThat(stage(s, e)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "상태2 c=s=30, e={0} → {1}")
    @CsvSource({"0,ACTIVE", "30,ACTIVE", "31,OVERDUE_REPEAT", "60,OVERDUE_REPEAT", "61,CHURNED"})
    void state2_repeatBuyerBoundaries(long e, Stage expected) {
        // 간격 30일 두 번 → c = 30
        assertThat(stage(30, e + 60, e + 30, e)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "상태14 c=30, s=40, e={0} → {1}")
    @CsvSource({"31,OVERDUE_REPEAT", "80,OVERDUE_REPEAT", "81,CHURNED"})
    void state14_repeatBuyerWithLongerStoreCycle(long e, Stage expected) {
        assertThat(stage(40, e + 30, e)).isEqualTo(expected);
    }

    @Test
    void state5_personalCycleLongerThanBoundaryCanJumpToChurned() {
        Result short40 = LifecycleCalculator.classify(ordersDaysAgo(700, 400), D, SETTINGS, fixed(40));
        assertThat(short40.stage()).isEqualTo(Stage.CHURNED);
        assertThat(short40.personalCycleOverChurnBoundary()).isTrue();
        assertThat(stage(300, 700, 400)).isEqualTo(Stage.OVERDUE_REPEAT);
    }

    @Test
    void state3_twoOrdersOnTheSameDayUseTheStoreCycle() {
        Result result = LifecycleCalculator.classify(ordersDaysAgo(20, 20), D, SETTINGS, fixed(30));
        assertThat(result.stage()).isEqualTo(Stage.ACTIVE);
        assertThat(result.facts().orderCount()).isEqualTo(2);
        assertThat(result.facts().personalCycleDays()).isEqualTo(30);
        assertThat(result.facts().personalCycleFromStore()).isTrue();
    }

    @Test
    void personalCycleIsTheCeiledMedianWithASevenDayFloor() {
        assertThat(LifecycleCalculator.personalCycle(List.of(D, D.plusDays(3), D.plusDays(6)))).isEqualTo(7);
        assertThat(LifecycleCalculator.personalCycle(List.of(D, D.plusDays(10), D.plusDays(21)))).isEqualTo(11);
        assertThat(LifecycleCalculator.personalCycle(List.of(D, D.plusDays(10), D.plusDays(40), D.plusDays(41)))).isEqualTo(10);
    }

    @Test
    void ordersAfterTheBasisDateAreNotInput() {
        List<ValidOrder> orders = new ArrayList<>(ordersDaysAgo(10));
        orders.add(new ValidOrder(99, D.plusDays(1).atStartOfDay(SEOUL).toInstant(), D.plusDays(1)));
        assertThat(LifecycleCalculator.classify(orders, D, SETTINGS, fixed(30)).facts().orderCount()).isEqualTo(1);
    }

    @Test
    void aPurchaseAfterChurnStartsAFixedReturnWindow() {
        // s = 30(H = 60). 첫 구매 100일 전 → 30일 전 다시 구매(그때 e = 70 > 60 → 이탈 → 복귀). 1회 고객이라 복귀 주기 = 그날 s = 30.
        Result result = LifecycleCalculator.classify(ordersDaysAgo(100, 30), D, SETTINGS, fixed(30));
        assertThat(result.activeReturn()).isNotNull();
        assertThat(result.activeReturn().returnCycleDays()).isEqualTo(30);
        assertThat(result.activeReturn().returnUntil()).isEqualTo(D);
        assertThat(result.stage()).as("종료일 포함").isEqualTo(Stage.RETURNED);

        Result dayAfter = LifecycleCalculator.classify(ordersDaysAgo(101, 31), D, SETTINGS, fixed(30));
        assertThat(dayAfter.activeReturn()).as("복귀 기간 끝난 다음 날").isNull();
        assertThat(dayAfter.stage()).as("일반 규칙: n = 2, c = 70, e = 31 → 활성").isEqualTo(Stage.ACTIVE);
    }

    @Test
    void anotherOrderAfterTheReturnOrderEndsTheReturn() {
        Result result = LifecycleCalculator.classify(ordersDaysAgo(100, 30, 30), D, SETTINGS, fixed(30));
        assertThat(result.stage()).as("같은 날이어도 순서가 뒤면 복귀 종료").isEqualTo(Stage.ACTIVE);
    }

    @Test
    void theReturnUsesTheStoreCycleRowOfThatPurchaseDate() {
        // 30일 전 구매일의 상점 주기는 20(H = 40), 그 뒤로는 100. 그날 기준으로 이탈이었으니 복귀가 생긴다.
        Map<LocalDate, Integer> byDate = new TreeMap<>();
        byDate.put(D.minusDays(30), 20);
        StoreCycleLookup lookup = date -> new StoreCycle(date, byDate.getOrDefault(date, 100), null, CycleSource.STORE, 40, 10, 0);
        List<ValidOrder> orders = ordersDaysAgo(80, 30);
        List<LifecycleModel.ReturnEvent> events = LifecycleCalculator.returnEvents(orders, SETTINGS, lookup);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).storeCycleUsed().cycleDays()).isEqualTo(20);
        assertThat(events.get(0).returnUntil()).as("시작일 + 그날 s(1회 고객)").isEqualTo(D.minusDays(10));
        Result result = LifecycleCalculator.classify(orders, D, SETTINGS, lookup);
        assertThat(result.activeReturn()).as("기간이 끝난 복귀").isNull();
        assertThat(result.stage()).isEqualTo(Stage.ACTIVE);
    }

    @Test
    void everyCustomerFallsIntoExactlyOneStage() {
        for (int s : new int[]{7, 30, 60, 120}) {
            for (int e = 0; e <= 400; e += 7) {
                for (long[] history : new long[][]{{}, {e}, {e, e}, {e + 15, e}, {e + 500, e + 200, e}}) {
                    Result result = LifecycleCalculator.classify(ordersDaysAgo(history), D, SETTINGS, fixed(s));
                    assertThat(result.stage()).isNotNull();
                    assertThat(result.reasonCode()).isNotBlank();
                }
            }
        }
    }
}
