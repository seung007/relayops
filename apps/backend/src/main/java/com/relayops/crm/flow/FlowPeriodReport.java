package com.relayops.crm.flow;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 흐름 기간 보고(설계서 부록 B-10 "배정과 분모"·"관측 정의"·"표시와 통계"). 기준 기간은 회사 시간대의 진입 날짜, 측정 기간은 진입마다의 귀속 기간.
 * 분모는 기준 기간 안 고객의 첫 진입(배정 뒤 철회·실패·중단도 유지). 구매·다른 상품 구매·문의·수신 거부는 각각 센다. 결과는 최신 판정 판을 쓰고
 * 정정된 진입은 판 이력을 함께 보인다. 관측 매출은 흐름 때문이라고 단정하지 않는다. 5명 미만 군은 상세 칸을 숨긴다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class FlowPeriodReport {
    static final int MAX_DAYS = 366;
    static final int HIDE_BELOW = 5;

    private final JdbcTemplate db;
    private final CustomerStateService states;

    public FlowPeriodReport(JdbcTemplate db, CustomerStateService states) {
        this.db = db;
        this.states = states;
    }

    public Map<String, Object> report(long organizationId, LocalDate from, LocalDate to, Instant now) {
        ZoneId zone = states.settings(organizationId).zone();
        Instant start = from.atStartOfDay(zone).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(zone).toInstant();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("flowKey", ConsumableFlowService.FLOW);
        out.put("dataKind", "FAKE");
        out.put("timeZone", zone.getId());
        out.put("basisPeriod", Map.of("from", from.toString(), "to", to.toString(), "startAt", start.toString(), "endAt", end.toString(),
                "meaning", "이 기간에 흐름에 들어온 고객(회사 시간대 날짜)"));
        out.put("measurementWindow", "진입마다 [진입 시각, 마지막 예정 발송 + 5일)");
        out.put("denominator", "기간 안 고객별 첫 진입(배정 뒤 철회·발송 실패·중단도 분모에 남김)");
        out.put("asOfAt", now.toString());
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (String group : new String[]{"TREATMENT", "CONTROL"}) {
            Map<String, Object> row = db.queryForMap("""
                    WITH first_entry AS (
                        SELECT DISTINCT ON (customer_id) * FROM crm_flow_enrollments
                        WHERE organization_id = ? AND flow_key = ? AND enrolled_at >= ? AND enrolled_at < ? ORDER BY customer_id, enrolled_at, id),
                    g AS (SELECT * FROM first_entry WHERE experiment_group = ?),
                    latest AS (
                        SELECT DISTINCT ON (r.enrollment_id) r.* FROM crm_enrollment_outcome_revisions r JOIN g ON g.id = r.enrollment_id
                        WHERE r.organization_id = ? ORDER BY r.enrollment_id, r.revision DESC)
                    SELECT count(*) AS assigned,
                           count(*) FILTER (WHERE g.measure_end_at <= ?) AS closed,
                           count(*) FILTER (WHERE g.measure_end_at > ?) AS observing,
                           count(*) FILTER (WHERE g.measure_end_at <= ? AND l.id IS NULL) AS pending_judgement,
                           count(l.id) AS judged,
                           count(*) FILTER (WHERE l.target_purchase) AS target_purchase,
                           count(*) FILTER (WHERE l.other_purchase) AS other_purchase,
                           count(*) FILTER (WHERE l.inquiry) AS inquiry,
                           count(*) FILTER (WHERE l.unsubscribe) AS unsubscribe,
                           COALESCE(sum(l.observed_revenue_won), 0) AS observed_revenue_won,
                           count(*) FILTER (WHERE l.revision > 1) AS corrected,
                           count(*) FILTER (WHERE g.status = 'STOPPED' AND g.stop_reason = 'CONSENT') AS consent_stopped
                    FROM g LEFT JOIN latest l ON l.enrollment_id = g.id""",
                    organizationId, ConsumableFlowService.FLOW, Timestamp.from(start), Timestamp.from(end), group, organizationId,
                    Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
            Map<String, Object> view = new LinkedHashMap<>();
            row.forEach((k, v) -> view.put(camel(k), v instanceof Number n ? n.longValue() : v));
            long judged = (Long) view.get("judged");
            if (judged > 0 && judged < HIDE_BELOW) {
                for (String k : List.of("targetPurchase", "otherPurchase", "inquiry", "unsubscribe", "observedRevenueWon", "corrected")) view.put(k, null);
                view.put("hidden", true);
            } else {
                view.put("hidden", false);
            }
            view.put("targetRate", judged == 0 || view.get("targetPurchase") == null ? null : ((Long) view.get("targetPurchase")).doubleValue() / judged);
            groups.put(group, view);
        }
        out.put("groups", groups);
        long nT = (Long) groups.get("TREATMENT").get("judged");
        long nC = (Long) groups.get("CONTROL").get("judged");
        if (nT < FlowResults.MIN_CLOSED_PER_GROUP || nC < FlowResults.MIN_CLOSED_PER_GROUP) {
            out.put("comparison", Map.of("status", "INSUFFICIENT_SAMPLE", "minimumPerGroup", FlowResults.MIN_CLOSED_PER_GROUP));
        } else {
            double[] ci = NewcombeInterval.difference(((Long) groups.get("TREATMENT").get("targetPurchase")).intValue(), (int) nT,
                    ((Long) groups.get("CONTROL").get("targetPurchase")).intValue(), (int) nC);
            out.put("comparison", Map.of("status", ci[1] > 0 ? "INCREASE_OBSERVED" : ci[2] < 0 ? "DECREASE_OBSERVED" : "NO_CLEAR_DIFFERENCE",
                    "differencePoints", ci[0] * 100, "ci95LowPoints", ci[1] * 100, "ci95HighPoints", ci[2] * 100, "method", "Newcombe hybrid score (Wilson)"));
        }
        out.put("corrections", corrections(organizationId, start, end));
        out.put("notes", List.of("관측 매출은 귀속 기간 안 목표 상품 결제액에서 환불된 주문을 뺀 값이며 흐름 때문에 생긴 매출이라고 단정하지 않음",
                "구매·다른 상품 구매·문의·수신 거부는 서로 겹칠 수 있음", "판정 대기는 귀속 기간이 닫혔지만 하루 실행의 판정이 아직 없는 진입"));
        return out;
    }

    private List<Map<String, Object>> corrections(long organizationId, Instant start, Instant end) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : db.queryForList("""
                SELECT e.id, e.experiment_group FROM crm_flow_enrollments e
                WHERE e.organization_id = ? AND e.flow_key = ? AND e.enrolled_at >= ? AND e.enrolled_at < ?
                  AND EXISTS (SELECT 1 FROM crm_enrollment_outcome_revisions r WHERE r.organization_id = e.organization_id AND r.enrollment_id = e.id AND r.revision > 1)
                ORDER BY e.id LIMIT 50""", organizationId, ConsumableFlowService.FLOW, Timestamp.from(start), Timestamp.from(end))) {
            long id = ((Number) e.get("id")).longValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("enrollmentId", Long.toString(id));
            row.put("group", e.get("experiment_group"));
            row.put("revisions", db.query("""
                    SELECT revision, reason, computed_at, input_watermark, target_purchase, other_purchase, inquiry, unsubscribe, observed_revenue_won
                    FROM crm_enrollment_outcome_revisions WHERE organization_id = ? AND enrollment_id = ? ORDER BY revision""", (rs, n) -> {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("revision", rs.getInt("revision"));
                r.put("reason", rs.getString("reason"));
                r.put("computedAt", rs.getTimestamp("computed_at").toInstant().toString());
                r.put("inputWatermark", rs.getLong("input_watermark"));
                r.put("targetPurchase", rs.getBoolean("target_purchase"));
                r.put("otherPurchase", rs.getBoolean("other_purchase"));
                r.put("inquiry", rs.getBoolean("inquiry"));
                r.put("unsubscribe", rs.getBoolean("unsubscribe"));
                r.put("observedRevenueWon", rs.getLong("observed_revenue_won"));
                return r;
            }, organizationId, id));
            out.add(row);
        }
        return out;
    }

    private static String camel(String snake) {
        StringBuilder b = new StringBuilder();
        boolean up = false;
        for (char ch : snake.toCharArray()) {
            if (ch == '_') {
                up = true;
            } else {
                b.append(up ? Character.toUpperCase(ch) : ch);
                up = false;
            }
        }
        return b.toString();
    }
}
