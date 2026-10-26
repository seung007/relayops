package com.relayops.crm.risk;

import com.relayops.crm.risk.RiskModel.Condition;
import com.relayops.crm.risk.RiskModel.Episode;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.risk.RiskModel.Score;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 관계 위험 점수(설계서 2부 3장). 기준일 d에 경험 시각이 [d−89일 00:00, d+1일 00:00) 안이고 취소되지 않은 근거가 하나 이상인
 * 서로 다른 상담 수. 상담 한 건은 근거가 여럿이어도 1점. 사람이 확인한 HIGH 이상 의견(조건 마)은 점수와 별도로 즉시 검토 목록에 올린다.
 */
public final class RiskScorer {
    private RiskScorer() {
    }

    public static Score score(List<Evidence> evidence, LocalDate basisDate, ZoneId zone) {
        Instant from = basisDate.minusDays(RiskModel.WINDOW_DAYS - 1L).atStartOfDay(zone).toInstant();
        Instant until = basisDate.plusDays(1).atStartOfDay(zone).toInstant();
        List<Evidence> counted = evidence.stream()
                .filter(e -> !e.cancelled())
                .filter(e -> !e.experiencedAt().isBefore(from) && e.experiencedAt().isBefore(until))
                .sorted(Comparator.comparing(Evidence::experiencedAt).thenComparing(Evidence::conversationId).thenComparing(Evidence::sourceRef))
                .toList();
        Set<Long> conversations = new LinkedHashSet<>();
        counted.forEach(e -> conversations.add(e.conversationId()));
        List<Evidence> severe = counted.stream().filter(e -> e.condition() == Condition.CONFIRMED_HIGH_VOC).toList();
        return new Score(basisDate, conversations.size(), List.copyOf(conversations), counted, severe);
    }

    /** from~to(포함) 일별 점수로 위험 구간을 만든다. 2 이상이 된 날 시작, 2 미만이 된 첫날 끝(끝난 날은 구간 밖). */
    public static List<Episode> episodes(List<Evidence> evidence, LocalDate from, LocalDate to, ZoneId zone) {
        List<Episode> episodes = new ArrayList<>();
        LocalDate start = null;
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            boolean risky = score(evidence, day, zone).score() >= RiskModel.EPISODE_THRESHOLD;
            if (risky && start == null) start = day;
            if (!risky && start != null) {
                episodes.add(new Episode(start, day));
                start = null;
            }
        }
        if (start != null) episodes.add(new Episode(start, null));
        return episodes;
    }
}
