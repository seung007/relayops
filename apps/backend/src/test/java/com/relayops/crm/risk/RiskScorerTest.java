package com.relayops.crm.risk;

import com.relayops.crm.risk.RiskModel.Condition;
import com.relayops.crm.risk.RiskModel.Episode;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.risk.RiskModel.Score;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 설계서 2부 3장 "반드시 설명할 수 있어야 하는 사례"와 기간·구간·37일 결과. 순수 계산이라 DB 없이 돈다. */
class RiskScorerTest {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate D = LocalDate.of(2026, 10, 26);

    static Instant at(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(SEOUL).toInstant();
    }

    static Evidence ev(long conversation, Condition condition, Instant when) {
        return new Evidence(conversation, condition, condition + ":" + conversation + ":" + when, when, false);
    }

    @Test
    void oneConversationWithThreeSignalsIsOnePointWithThreeEvidence() {
        Instant t = at(D.minusDays(3), 10);
        Score score = RiskScorer.score(List.of(ev(1, Condition.CUSTOMER_UNRESOLVED, t), ev(1, Condition.LOW_SATISFACTION, t.plusSeconds(60)),
                ev(1, Condition.FAILED_CLOSE, t.plusSeconds(120))), D, SEOUL);
        assertThat(score.score()).isEqualTo(1);
        assertThat(score.counted()).hasSize(3);
    }

    @Test
    void cancellingOneEvidenceKeepsThePointWhileAnotherRemains() {
        Instant t = at(D.minusDays(3), 10);
        Evidence cancelled = new Evidence(1, Condition.LOW_SATISFACTION, "satisfaction:1", t, true);
        assertThat(RiskScorer.score(List.of(cancelled, ev(1, Condition.FAILED_CLOSE, t)), D, SEOUL).score()).isEqualTo(1);
        assertThat(RiskScorer.score(List.of(cancelled), D, SEOUL).score()).isZero();
    }

    @Test
    void twoConversationsMakeTwoPointsAndASevereVocStaysOnePointButIsRaised() {
        Score score = RiskScorer.score(List.of(ev(1, Condition.FAILED_CLOSE, at(D.minusDays(10), 9)),
                ev(2, Condition.CONFIRMED_HIGH_VOC, at(D.minusDays(2), 9))), D, SEOUL);
        assertThat(score.score()).isEqualTo(2);
        assertThat(score.severeReview()).extracting(Evidence::conversationId).containsExactly(2L);
    }

    @Test
    void theWindowIsNinetyCalendarDaysInTheCompanyZone() {
        Evidence firstDay = ev(1, Condition.LOW_SATISFACTION, D.minusDays(89).atStartOfDay(SEOUL).toInstant());
        Evidence dayBefore = ev(2, Condition.LOW_SATISFACTION, D.minusDays(89).atStartOfDay(SEOUL).toInstant().minusNanos(1000));
        Evidence lastMoment = ev(3, Condition.LOW_SATISFACTION, D.plusDays(1).atStartOfDay(SEOUL).toInstant().minusNanos(1000));
        Evidence tomorrow = ev(4, Condition.LOW_SATISFACTION, D.plusDays(1).atStartOfDay(SEOUL).toInstant());
        assertThat(RiskScorer.score(List.of(firstDay, dayBefore, lastMoment, tomorrow), D, SEOUL).conversations()).containsExactly(1L, 3L);
    }

    @Test
    void anEpisodeStartsAtTwoAndEndsOnTheFirstDayBelowTwo() {
        // 상담 1: D−100, 상담 2: D−80 → D−80에 2점(구간 시작). 상담 1이 90일 창을 벗어나는 날(D−100 + 90 = D−10)에 1점 → 구간 끝.
        List<Evidence> evidence = List.of(ev(1, Condition.FAILED_CLOSE, at(D.minusDays(100), 12)), ev(2, Condition.LOW_SATISFACTION, at(D.minusDays(80), 12)));
        List<Episode> episodes = RiskScorer.episodes(evidence, D.minusDays(200), D, SEOUL);
        assertThat(episodes).containsExactly(new Episode(D.minusDays(80), D.minusDays(10)));
        assertThat(RiskScorer.score(evidence, D.minusDays(11), SEOUL).score()).isEqualTo(2);
        assertThat(RiskScorer.score(evidence, D.minusDays(10), SEOUL).score()).as("90일 지나 점수 감소 = 구간 종료").isEqualTo(1);
    }

    @Test
    void anOpenEpisodeHasNoEnd() {
        List<Evidence> evidence = List.of(ev(1, Condition.FAILED_CLOSE, at(D.minusDays(5), 12)), ev(2, Condition.FAILED_CLOSE, at(D.minusDays(1), 12)));
        assertThat(RiskScorer.episodes(evidence, D.minusDays(30), D, SEOUL)).containsExactly(new Episode(D.minusDays(1), null));
    }

    @Test
    void thirtySevenDayOutcomesAreMutuallyExclusive() {
        Instant entered = at(D.minusDays(60), 10);
        Instant closed = entered.plus(RecoveryOutcome.WINDOW);
        Instant confirmedAt = entered.plusSeconds(86_400 * 3);
        assertThat(RecoveryOutcome.classify(entered, null, List.of(), entered.plusSeconds(3600))).isEqualTo(RecoveryOutcome.Result.OBSERVING);
        assertThat(RecoveryOutcome.classify(entered, confirmedAt, List.of(), closed))
                .isEqualTo(RecoveryOutcome.Result.CONFIRMED_NO_FOLLOWUP_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, confirmedAt, List.of(confirmedAt.plusSeconds(60)), closed))
                .isEqualTo(RecoveryOutcome.Result.CONFIRMED_WITH_FOLLOWUP_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, confirmedAt, List.of(confirmedAt), closed))
                .as("확인과 같은 시각의 부정 사건은 있는 것으로").isEqualTo(RecoveryOutcome.Result.CONFIRMED_WITH_FOLLOWUP_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, confirmedAt, List.of(confirmedAt.minusSeconds(60)), closed))
                .as("확인 전 경험은 후속 불만 아님").isEqualTo(RecoveryOutcome.Result.CONFIRMED_NO_FOLLOWUP_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, null, List.of(entered.plusSeconds(10)), closed))
                .isEqualTo(RecoveryOutcome.Result.UNCONFIRMED_WITH_ADDITIONAL_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, null, List.of(closed), closed))
                .as("창 밖 경험").isEqualTo(RecoveryOutcome.Result.UNCONFIRMED_NO_ADDITIONAL_COMPLAINT);
        assertThat(RecoveryOutcome.classify(entered, closed, List.of(), closed))
                .as("창 밖 확인은 확인 아님").isEqualTo(RecoveryOutcome.Result.UNCONFIRMED_NO_ADDITIONAL_COMPLAINT);
    }
}
