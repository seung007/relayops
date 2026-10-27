package com.relayops.crm.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 문구 A/B 계산과 판정(설계서 2부 5장 "문구·혜택 A/B", 시험표 AB1·AB3·AB4·AB5·AB7·AB8·AB11). 시험 이름 앞머리는 시험표 묶음 이름. */
class AbStatisticsTest {
    static AbStatistics.Counts counts(int customers, int conversions) {
        return new AbStatistics.Counts(customers, conversions);
    }

    @Test
    void ab7_winProbabilityAndIntervalsMatchScipyWithin1e6() throws Exception {
        JsonNode cases;
        try (InputStream in = getClass().getResourceAsStream("/ab/win-probability-reference.json")) {
            cases = new ObjectMapper().readTree(in).get("cases");
        }
        assertThat(cases.size()).isGreaterThanOrEqualTo(9);
        for (JsonNode c : cases) {
            int xa = c.get("conversionsA").asInt(), na = c.get("customersA").asInt(), xb = c.get("conversionsB").asInt(), nb = c.get("customersB").asInt();
            double p = AbStatistics.winProbability(1 + xa, 1 + na - xa, 1 + xb, 1 + nb - xb);
            assertThat(p).as("P(B>A) %s", c).isCloseTo(c.get("winProbabilityB").asDouble(), within(1e-6));
            double[] ia = AbStatistics.interval(1 + xa, 1 + na - xa);
            double[] ib = AbStatistics.interval(1 + xb, 1 + nb - xb);
            assertThat(ia[0]).isCloseTo(c.get("intervalA").get(0).asDouble(), within(1e-6));
            assertThat(ia[1]).isCloseTo(c.get("intervalA").get(1).asDouble(), within(1e-6));
            assertThat(ib[0]).isCloseTo(c.get("intervalB").get(0).asDouble(), within(1e-6));
            assertThat(ib[1]).isCloseTo(c.get("intervalB").get(1).asDouble(), within(1e-6));
        }
        assertThat(AbStatistics.winProbability(61, 541, 91, 511)).as("같은 입력 같은 결과").isEqualTo(AbStatistics.winProbability(61, 541, 91, 511));
    }

    @Test
    void ab1_aClearWinnerAbove500CustomersEachIsAppliedAsSignificant() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(600, 60), counts(600, 90), false, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.WINNER_SIGNIFICANT);
        assertThat(j.winner()).isEqualTo("B");
        assertThat(j.winProbabilityB()).isGreaterThan(0.9);
        assertThat(j.overlap()).as("겹침 약 5%").isCloseTo(0.05, within(0.01));
        AbStatistics.Judgement reversed = AbStatistics.judge(counts(600, 90), counts(600, 60), false, "A");
        assertThat(reversed.winner()).as("A가 앞서도 같은 규칙").isEqualTo("A");
        assertThat(reversed.kind()).isEqualTo(AbStatistics.Kind.WINNER_SIGNIFICANT);
    }

    @Test
    void ab8_fewerThanTenConversionsInTotalKeepsTheExperimentRunning() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(600, 4), counts(600, 5), false, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.CONTINUE);
        assertThat(j.reason()).isEqualTo("TOTAL_CONVERSIONS_BELOW_10");
    }

    @Test
    void ab11_exactly500ClosedCustomersIsNotAbove500() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(500, 40), counts(500, 90), false, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.CONTINUE);
        assertThat(j.reason()).isEqualTo("CUSTOMERS_NOT_ABOVE_500");
        assertThat(AbStatistics.judge(counts(501, 40), counts(501, 90), false, "A").kind()).isEqualTo(AbStatistics.Kind.WINNER_SIGNIFICANT);
    }

    @Test
    void ab3_atTheDeadlineTheHigherObservedRateIsChosen() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(400, 30), counts(400, 36), true, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.DEADLINE_OBSERVED);
        assertThat(j.winner()).isEqualTo("B");
        assertThat(AbStatistics.judge(counts(400, 30), counts(400, 36), false, "A").kind()).as("기한 전이면 계속").isEqualTo(AbStatistics.Kind.CONTINUE);
    }

    @Test
    void ab4_tiedObservedRatesKeepTheDefault() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(300, 30), counts(200, 20), true, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.KEEP_DEFAULT);
        assertThat(j.winner()).isEqualTo("A");
    }

    @Test
    void ab5_aVariantWithoutCustomersKeepsTheDefault() {
        AbStatistics.Judgement j = AbStatistics.judge(counts(0, 0), counts(40, 9), true, "A");
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.KEEP_DEFAULT);
        assertThat(j.winner()).isEqualTo("A");
        assertThat(AbStatistics.judge(counts(0, 0), counts(40, 9), false, "A").kind()).isEqualTo(AbStatistics.Kind.CONTINUE);
    }

    @Test
    void theOverlapNeedsToBeBelowTenPercent() {
        // 전환 10명 이상·각 500 초과·승리 확률 90% 초과지만 구간이 많이 겹침(200/1000 vs 230/1000 → 승리 확률 약 0.949, 겹침 약 40%)
        AbStatistics.Judgement j = AbStatistics.judge(counts(1000, 200), counts(1000, 230), false, "A");
        assertThat(j.winProbabilityB()).isGreaterThan(0.9);
        assertThat(j.kind()).isEqualTo(AbStatistics.Kind.CONTINUE);
        assertThat(j.reason()).isEqualTo("OVERLAP_NOT_BELOW_10");
    }
}
