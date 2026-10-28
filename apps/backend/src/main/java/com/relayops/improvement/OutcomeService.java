package com.relayops.improvement;

import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.voc.VocService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 개선 결과 기록(설계 v6 D46·D47, AC-VOC-11). 기록 때 기준 기간과 측정 기간 값을 같은 기록 시점으로 함께 다시 계산해 둘 다 저장한다.
 * 해석은 전후 비교(BEFORE_AFTER_ONLY)뿐이며 원인을 단정하지 않는다.
 */
@Service
public class OutcomeService {
    static final String DERIVATION = "metrics-v1";
    static final String FIXED_NOTE = "전후 비교일 뿐 원인을 단정할 수 없습니다. 탐지 직후의 기준 기간은 평균 회귀로 감소가 커 보일 수 있습니다.";

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public OutcomeService(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    record Value(BigDecimal numerator, BigDecimal denominator, BigDecimal value, BigDecimal unlinkedRatio) {}

    public Map<String, Object> record(long org, long actorId, long actionId, String asOfText, String externalFactors, String limitations) {
        Actor actor = member(org, actorId);
        Map<String, Object> action = action(org, actionId);
        long owner = ((Number) action.get("owner_id")).longValue();
        // 10.4: 결과 기록은 팀장·CS/CX 관리자, 기획자는 담당 과제만
        if (!(actor.isManager() || actor.role() == Actor.Role.CX_MANAGER || (actor.role() == Actor.Role.PLANNER && owner == actorId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "결과 기록 권한이 없습니다.");
        }
        if (externalFactors == null || externalFactors.isBlank() || limitations == null || limitations.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "OUTCOME_FIELDS_REQUIRED", "외부 요인과 한계가 필요합니다.");
        }
        Instant asOf = parse(asOfText);
        if (!"MEASURING".equals(action.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "ACTION_NOT_MEASURING", "측정 중인 과제만 결과를 기록합니다.");
        }
        int period = ((Number) action.get("period_days")).intValue();
        // 설정 행이 없는 회사(합성 회사 등)는 열 기본값 30일
        int maturation = db.queryForList("SELECT outcome_maturation_days FROM organization_settings WHERE organization_id=?", Integer.class, org)
                .stream().findFirst().orElse(30);
        Instant measureFrom = ((Timestamp) action.get("measure_from")).toInstant();
        Instant measureTo = measureFrom.plus(Duration.ofDays(period));
        Instant approved = ((Timestamp) action.get("approved_as_of")).toInstant();
        Instant baseFrom = approved.minus(Duration.ofDays(period));
        Instant recordable = measureTo.plus(Duration.ofDays(maturation));
        if (asOf.isBefore(recordable)) {
            throw new ApiException(HttpStatus.CONFLICT, "OUTCOME_TOO_EARLY", "측정 끝 + 성숙 지연(" + recordable + ") 이후에 기록할 수 있습니다.");
        }
        String metric = (String) action.get("metric_code");
        Map<String, Object> issue = db.queryForMap("""
                SELECT i.id, i.subject_type, i.attribute, i.product_id FROM improvement_actions a JOIN improvement_proposals p ON p.id=a.proposal_id
                JOIN issues i ON i.id=p.issue_id WHERE a.id=?""", actionId);
        return tx.execute(s -> {
            Instant cutoff = Instant.now();
            Value base = compute(org, metric, issue, baseFrom, approved, maturation, cutoff);
            Value result = compute(org, metric, issue, measureFrom, measureTo, maturation, cutoff);
            String why = notMeasurableReason("기준 기간", base);
            if (why == null) why = notMeasurableReason("측정 기간", result);
            if (why != null) throw new ApiException(HttpStatus.CONFLICT, "NOT_MEASURABLE", why);
            Long id = db.queryForObject("""
                    INSERT INTO improvement_outcomes(organization_id, action_id, as_of, cutoff, metric_code, baseline_from, baseline_to, measure_from, measure_to,
                        maturation_days, baseline_numerator, baseline_denominator, baseline_value, result_numerator, result_denominator, result_value,
                        baseline_unlinked_ratio, result_unlinked_ratio, external_factors, limitations, derivation_version, recorded_by)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id""", Long.class,
                    org, actionId, Timestamp.from(asOf), Timestamp.from(cutoff), metric, Timestamp.from(baseFrom), Timestamp.from(approved),
                    Timestamp.from(measureFrom), Timestamp.from(measureTo), maturation, base.numerator(), base.denominator(), base.value(),
                    result.numerator(), result.denominator(), result.value(), base.unlinkedRatio(), result.unlinkedRatio(),
                    externalFactors.trim(), limitations.trim(), DERIVATION, actorId);
            return view(org, id);
        });
    }

    static String notMeasurableReason(String label, Value v) {
        if (v.denominator().signum() == 0) return label + "의 분모가 0입니다.";
        if (v.unlinkedRatio() != null && v.unlinkedRatio().compareTo(new BigDecimal("0.5")) > 0) {
            return label + "의 주문 미연결 비율이 50%를 넘습니다(" + v.unlinkedRatio() + ").";
        }
        return null;
    }

    /** D46 지표 목록 v1(주문 묶음). Issue 키 유효 근거는 링크가 아니라 현재 값(기록 시점 기준)의 키 일치로 센다. */
    Value compute(long org, String metric, Map<String, Object> issue, Instant from, Instant to, int maturation, Instant cutoff) {
        Long product = issue.get("product_id") == null ? null : ((Number) issue.get("product_id")).longValue();
        Timestamp f = Timestamp.from(from), t = Timestamp.from(to), late = Timestamp.from(to.plus(Duration.ofDays(maturation)));
        String keyMatch = "SELECT cv.source_id, s.order_id, s.source_type FROM (" + VocService.currentValuesAt(cutoff) + ") cv JOIN voc_sources s ON s.id=cv.source_id"
                + " WHERE cv.organization_id=? AND NOT cv.dismissed AND cv.subject_type=? AND cv.attribute=?"
                + " AND (CAST(? AS bigint) IS NULL OR cv.product_id=CAST(? AS bigint)) AND cv.created_at <= ?";
        Object[] keyArgs = {org, issue.get("subject_type"), issue.get("attribute"), product, product, Timestamp.from(cutoff)};
        String cohort = "SELECT o.id FROM orders o WHERE o.organization_id=? AND o.ordered_at >= ? AND o.ordered_at < ?"
                + " AND (CAST(? AS bigint) IS NULL OR EXISTS (SELECT 1 FROM order_items i WHERE i.order_id=o.id AND i.product_id=CAST(? AS bigint)))";
        Map<String, Object> unlinked = db.queryForMap("SELECT count(DISTINCT k.source_id) AS total, count(DISTINCT k.source_id) FILTER (WHERE k.order_id IS NULL) AS unlinked"
                + " FROM (" + keyMatch + ") k JOIN voc_sources s2 ON s2.id=k.source_id WHERE s2.occurred_at >= ? AND s2.occurred_at <= ?",
                concat(keyArgs, f, late));
        long total = ((Number) unlinked.get("total")).longValue();
        BigDecimal ratio = total == 0 ? null : BigDecimal.valueOf(((Number) unlinked.get("unlinked")).longValue()).divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP);
        BigDecimal num, den;
        switch (metric) {
            case "ISSUE_SOURCES_PER_1000_ORDERS" -> {
                den = count("SELECT count(*) FROM (" + cohort + ") c", org, f, t, product, product);
                num = count("SELECT count(DISTINCT k.source_id) FROM (" + keyMatch + ") k JOIN voc_sources s2 ON s2.id=k.source_id"
                        + " WHERE s2.occurred_at <= ? AND k.order_id IN (" + cohort + ")", concat(keyArgs, late, org, f, t, product, product));
                return new Value(num, den, den.signum() == 0 ? BigDecimal.ZERO : num.multiply(BigDecimal.valueOf(1000)).divide(den, 4, RoundingMode.HALF_UP), ratio);
            }
            case "PRODUCT_RETURN_RATE" -> {
                if (product == null) return new Value(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, ratio);
                den = count("SELECT count(*) FROM (" + cohort + ") c JOIN fulfillments fu ON fu.order_id=c.id WHERE fu.delivered_at IS NOT NULL AND fu.delivered_at <= ?",
                        org, f, t, product, product, late);
                num = count("SELECT count(*) FROM (" + cohort + ") c JOIN fulfillments fu ON fu.order_id=c.id JOIN order_returns r ON r.order_id=c.id"
                        + " WHERE fu.delivered_at IS NOT NULL AND fu.delivered_at <= ? AND r.requested_at <= ?", org, f, t, product, product, late, late);
                return new Value(num, den, den.signum() == 0 ? BigDecimal.ZERO : num.divide(den, 4, RoundingMode.HALF_UP), ratio);
            }
            case "ISSUE_SUPPORT_CASE_RATE" -> {
                String support = "SELECT s.id FROM voc_sources s WHERE s.organization_id=? AND s.source_type='SUPPORT_REQUEST' AND s.occurred_at >= ? AND s.occurred_at < ?"
                        + " AND EXISTS (SELECT 1 FROM voc_extraction_runs r WHERE r.source_id=s.id AND r.status IN ('SUCCEEDED','PARTIAL'))";
                den = count("SELECT count(*) FROM (" + support + ") x", org, f, t);
                num = count("SELECT count(DISTINCT k.source_id) FROM (" + keyMatch + ") k WHERE k.source_id IN (" + support + ")", concat(keyArgs, org, f, t));
                return new Value(num, den, den.signum() == 0 ? BigDecimal.ZERO : num.divide(den, 4, RoundingMode.HALF_UP), null);
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_METRIC_CODE", "지표 코드가 올바르지 않습니다.");
        }
    }

    private BigDecimal count(String sql, Object... args) {
        Number n = db.queryForObject(sql, Number.class, args);
        return BigDecimal.valueOf(n == null ? 0 : n.longValue());
    }

    private static Object[] concat(Object[] head, Object... tail) {
        Object[] out = Arrays.copyOf(head, head.length + tail.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    public Map<String, Object> latestFor(long org, long actionId) {
        List<Long> ids = db.queryForList("SELECT id FROM improvement_outcomes WHERE organization_id=? AND action_id=? ORDER BY id DESC LIMIT 1", Long.class, org, actionId);
        return ids.isEmpty() ? null : view(org, ids.get(0));
    }

    Map<String, Object> view(long org, long id) {
        Map<String, Object> r = db.queryForMap("SELECT * FROM improvement_outcomes WHERE organization_id=? AND id=?", org, id);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("outcomeId", r.get("id"));
        v.put("actionId", r.get("action_id"));
        v.put("asOf", ((Timestamp) r.get("as_of")).toInstant().toString());
        v.put("cutoff", ((Timestamp) r.get("cutoff")).toInstant().toString());
        v.put("metricCode", r.get("metric_code"));
        v.put("baseline", Map.of("from", ((Timestamp) r.get("baseline_from")).toInstant().toString(), "to", ((Timestamp) r.get("baseline_to")).toInstant().toString(),
                "numerator", r.get("baseline_numerator"), "denominator", r.get("baseline_denominator"), "value", r.get("baseline_value"),
                "unlinkedRatio", Objects.requireNonNullElse(r.get("baseline_unlinked_ratio"), "")));
        v.put("result", Map.of("from", ((Timestamp) r.get("measure_from")).toInstant().toString(), "to", ((Timestamp) r.get("measure_to")).toInstant().toString(),
                "numerator", r.get("result_numerator"), "denominator", r.get("result_denominator"), "value", r.get("result_value"),
                "unlinkedRatio", Objects.requireNonNullElse(r.get("result_unlinked_ratio"), "")));
        v.put("maturationDays", r.get("maturation_days"));
        v.put("externalFactors", r.get("external_factors"));
        v.put("limitations", r.get("limitations"));
        v.put("interpretation", r.get("interpretation"));
        v.put("fixedNote", FIXED_NOTE);
        v.put("syntheticData", syntheticOrganization(org));
        return v;
    }

    /** 설정 행이 없는 F0 시험 회사도 합성 데이터로 본다(합성 결과를 운영 결과처럼 보이지 않게). */
    public boolean syntheticOrganization(long org) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT COALESCE((SELECT synthetic_world FROM organization_settings WHERE organization_id = o.id), FALSE)
                    OR o.name IN ('F0 시험 회사 A', 'F0 시험 회사 B') FROM organizations o WHERE o.id = ?""", Boolean.class, org));
    }

    private Map<String, Object> action(long org, long actionId) {
        List<Map<String, Object>> rows = db.queryForList("SELECT * FROM improvement_actions WHERE organization_id=? AND id=?", org, actionId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "과제를 찾을 수 없습니다.");
        return rows.get(0);
    }

    private Actor member(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    private static Instant parse(String value) {
        if (value == null || value.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_REQUIRED", "asOf가 필요합니다.");
        try {
            Instant t = OffsetDateTime.parse(value).toInstant();
            if (t.isAfter(Instant.now())) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_IN_FUTURE", "asOf는 지금보다 늦을 수 없습니다.");
            return t;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AS_OF", "asOf 형식이 올바르지 않습니다.");
        }
    }
}
