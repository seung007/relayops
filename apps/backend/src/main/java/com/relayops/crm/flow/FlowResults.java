package com.relayops.crm.flow;

import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 소모품 흐름 결과(부록 B-8 "소모품 재구매 흐름 첫 구현" 측정 행). 분모는 배정된 고객 전부(발송 실패·철회·중단 포함), 창은 [진입 시각, 측정 종료).
 * 창이 닫힌 진입만 비율에 넣고 열린 것은 관측 중으로 센다. 두 군 차이는 Newcombe(Wilson) 95% 구간.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class FlowResults {
    static final int MIN_CLOSED_PER_GROUP = 30;
    static final double Z = 1.959964;

    private final JdbcTemplate db;

    public FlowResults(JdbcTemplate db) {
        this.db = db;
    }

    record Wilson(double low, double high) {}

    static Wilson wilson(int successes, int n) {
        if (n == 0) return new Wilson(0, 1);
        double p = (double) successes / n;
        double z2 = Z * Z;
        double center = (p + z2 / (2 * n)) / (1 + z2 / n);
        double half = Z * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / (1 + z2 / n);
        return new Wilson(Math.max(0, center - half), Math.min(1, center + half));
    }

    /** Newcombe 방법 10: 두 비율 차이 p1 − p2의 95% 구간. */
    static double[] newcombe(int x1, int n1, int x2, int n2) {
        double p1 = (double) x1 / n1;
        double p2 = (double) x2 / n2;
        Wilson w1 = wilson(x1, n1);
        Wilson w2 = wilson(x2, n2);
        double diff = p1 - p2;
        double low = diff - Math.sqrt(Math.pow(p1 - w1.low(), 2) + Math.pow(w2.high() - p2, 2));
        double high = diff + Math.sqrt(Math.pow(w1.high() - p1, 2) + Math.pow(p2 - w2.low(), 2));
        return new double[]{diff, low, high};
    }

    public Map<String, Object> results(long organizationId, Instant now) {
        Map<String, Map<String, Integer>> groups = new LinkedHashMap<>();
        for (String group : new String[]{"TREATMENT", "CONTROL"}) {
            groups.put(group, db.queryForObject("""
                    WITH e AS (
                        SELECT e.*, (e.measure_end_at <= ?) AS closed FROM crm_flow_enrollments e
                        WHERE e.organization_id = ? AND e.flow_key = ? AND e.experiment_group = ?),
                    valid AS (
                        SELECT o.customer_id, oi.product_id, oi.id AS line_id, o.ordered_at
                        FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
                        LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                        LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                        WHERE o.organization_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL
                          AND oi.status = 'ACTIVE' AND oi.product_id IS NOT NULL)
                    SELECT count(*) AS assigned,
                           count(*) FILTER (WHERE closed) AS closed,
                           count(*) FILTER (WHERE NOT closed) AS observing,
                           count(*) FILTER (WHERE closed AND EXISTS (SELECT 1 FROM valid v WHERE v.customer_id = e.customer_id AND v.product_id = e.product_id
                                 AND v.line_id <> e.base_line_id AND v.ordered_at >= e.enrolled_at AND v.ordered_at < e.measure_end_at)) AS target,
                           count(*) FILTER (WHERE closed AND EXISTS (SELECT 1 FROM valid v WHERE v.customer_id = e.customer_id AND v.product_id <> e.product_id
                                 AND v.ordered_at >= e.enrolled_at AND v.ordered_at < e.measure_end_at)) AS other_purchase,
                           count(*) FILTER (WHERE status = 'STOPPED' AND stop_reason = 'CONSENT') AS consent_stopped
                    FROM e""", (rs, n) -> {
                Map<String, Integer> row = new LinkedHashMap<>();
                for (String column : new String[]{"assigned", "closed", "observing", "target", "other_purchase", "consent_stopped"}) {
                    row.put(column, rs.getInt(column));
                }
                return row;
            }, Timestamp.from(now), organizationId, ConsumableFlowService.FLOW, group, organizationId));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("flowKey", ConsumableFlowService.FLOW);
        out.put("dataKind", "FAKE");
        out.put("metric", "같은 상품 유효 재구매 고객 / 창이 닫힌 배정 고객");
        Map<String, Object> byGroup = new LinkedHashMap<>();
        groups.forEach((group, row) -> {
            Map<String, Object> view = new LinkedHashMap<>(row);
            view.put("targetRate", row.get("closed") == 0 ? null : (double) row.get("target") / row.get("closed"));
            byGroup.put(group, view);
        });
        out.put("groups", byGroup);
        int nT = groups.get("TREATMENT").get("closed");
        int nC = groups.get("CONTROL").get("closed");
        if (nT < MIN_CLOSED_PER_GROUP || nC < MIN_CLOSED_PER_GROUP) {
            out.put("comparison", Map.of("status", "INSUFFICIENT_SAMPLE", "minimumClosedPerGroup", MIN_CLOSED_PER_GROUP));
        } else {
            double[] ci = newcombe(groups.get("TREATMENT").get("target"), nT, groups.get("CONTROL").get("target"), nC);
            out.put("comparison", Map.of("status", ci[1] > 0 || ci[2] < 0 ? "DIFFERENCE" : "NO_CLEAR_DIFFERENCE",
                    "difference", ci[0], "ci95Low", ci[1], "ci95High", ci[2], "method", "Newcombe hybrid score (Wilson)"));
        }
        // 단계별 문의 비율: 그 단계 메시지에 연결된 상담이 있는 고객 / 그 단계 메시지가 접수(ACCEPTED)된 고객. 문의는 불만과 같지 않다.
        out.put("inquiryRates", db.query("""
                SELECT m.step, count(DISTINCT m.customer_id) FILTER (WHERE m.status = 'ACCEPTED') AS accepted,
                       count(DISTINCT l.conversation_id) AS linked_conversations,
                       count(DISTINCT m.customer_id) FILTER (WHERE m.status = 'ACCEPTED' AND l.id IS NOT NULL) AS inquired
                FROM crm_message_attempts m JOIN crm_flow_enrollments e ON e.id = m.enrollment_id AND e.organization_id = m.organization_id
                LEFT JOIN crm_conversation_message_links l ON l.message_attempt_id = m.id AND l.organization_id = m.organization_id
                WHERE m.organization_id = ? AND e.flow_key = ? GROUP BY m.step ORDER BY m.step""", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("step", rs.getInt("step"));
            row.put("acceptedCustomers", rs.getInt("accepted"));
            row.put("inquiredCustomers", rs.getInt("inquired"));
            row.put("linkedConversations", rs.getInt("linked_conversations"));
            row.put("inquiryRate", rs.getInt("accepted") == 0 ? null : (double) rs.getInt("inquired") / rs.getInt("accepted"));
            return row;
        }, organizationId, ConsumableFlowService.FLOW));
        out.put("asOfAt", now.toString());
        return out;
    }
}
