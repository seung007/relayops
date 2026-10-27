package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 흐름 진입 결과 판정 판(설계서 부록 B-10 "관측 정의"). 귀속 기간 `[진입, 측정 종료)`이 닫힌 진입마다 목표 구매·다른 상품 구매·문의·수신 거부를
 * 각각 기록한다. 원장 사실(취소·환불·늦게 온 주문)이 바뀌면 새 판을 더하고 이전 판은 남긴다. 미래 환불을 예측해 빼지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class FlowOutcomes {
    /** 이보다 오래전에 닫힌 진입은 다시 판정하지 않는다(보고 기간 상한과 같음). */
    static final Duration REJUDGE_HORIZON = Duration.ofDays(400);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate db;

    public FlowOutcomes(JdbcTemplate db) {
        this.db = db;
    }

    record Facts(List<Long> targetOrders, List<Long> otherOrders, List<Long> inquiries, List<Long> unsubscribes, long revenue) {
        boolean target() {
            return !targetOrders.isEmpty();
        }
    }

    private static final String VALID = """
            SELECT o.id AS order_id, oi.product_id, oi.id AS line_id, oi.quantity * oi.unit_price AS amount
            FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
            LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
            LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
            WHERE o.organization_id = ? AND o.customer_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL
              AND oi.status = 'ACTIVE' AND o.ordered_at >= ? AND o.ordered_at < ?""";

    Facts facts(long organizationId, Map<String, Object> e) {
        long customer = ((Number) e.get("customer_id")).longValue();
        long product = ((Number) e.get("product_id")).longValue();
        long baseLine = ((Number) e.get("base_line_id")).longValue();
        Timestamp from = (Timestamp) e.get("enrolled_at");
        Timestamp until = (Timestamp) e.get("measure_end_at");
        List<Long> target = db.queryForList("SELECT DISTINCT order_id FROM (" + VALID + ") v WHERE product_id = ? AND line_id <> ? ORDER BY order_id",
                Long.class, organizationId, customer, from, until, product, baseLine);
        List<Long> other = db.queryForList("""
                SELECT DISTINCT order_id FROM (""" + VALID + """
                ) v GROUP BY order_id HAVING bool_and(product_id IS DISTINCT FROM ?) ORDER BY order_id""",
                Long.class, organizationId, customer, from, until, product);
        Long revenue = db.queryForObject("SELECT COALESCE(sum(amount), 0) FROM (" + VALID + ") v WHERE product_id = ? AND line_id <> ?",
                Long.class, organizationId, customer, from, until, product, baseLine);
        List<Long> inquiries = db.queryForList("""
                SELECT id FROM conversations WHERE organization_id = ? AND customer_id = ? AND created_at >= ? AND created_at < ? ORDER BY id""",
                Long.class, organizationId, customer, from, until);
        List<Long> unsubscribes = db.queryForList("""
                SELECT id FROM crm_consent_events WHERE organization_id = ? AND customer_id = ? AND channel = 'EMAIL' AND purpose = 'ADVERTISING'
                  AND status = 'REVOKED' AND source_occurred_at >= ? AND source_occurred_at < ? ORDER BY id""",
                Long.class, organizationId, customer, from, until);
        return new Facts(target, other, inquiries, unsubscribes, revenue == null ? 0 : revenue);
    }

    /** 닫힌 진입을 판정한다. 판이 없으면 1판, 사실이 바뀌었으면 다음 판. 만든 판 수를 돌려준다. */
    public int judgeClosed(long organizationId, Instant now) {
        long watermark = db.queryForObject("SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?", Long.class, organizationId);
        int written = 0;
        for (Map<String, Object> e : db.queryForList("""
                SELECT id, customer_id, product_id, base_line_id, enrolled_at, measure_end_at FROM crm_flow_enrollments
                WHERE organization_id = ? AND measure_end_at <= ? AND measure_end_at > ? ORDER BY id""",
                organizationId, Timestamp.from(now), Timestamp.from(now.minus(REJUDGE_HORIZON)))) {
            long id = ((Number) e.get("id")).longValue();
            Facts facts = facts(organizationId, e);
            List<Map<String, Object>> latest = db.queryForList("""
                    SELECT revision, target_order_ids::text AS t, other_order_ids::text AS o, inquiry_ids::text AS i, unsubscribe_ids::text AS u,
                           observed_revenue_won FROM crm_enrollment_outcome_revisions WHERE organization_id = ? AND enrollment_id = ?
                    ORDER BY revision DESC LIMIT 1""", organizationId, id);
            int revision = 1;
            if (!latest.isEmpty()) {
                Map<String, Object> last = latest.get(0);
                boolean same = json(facts.targetOrders()).equals(compact((String) last.get("t"))) && json(facts.otherOrders()).equals(compact((String) last.get("o")))
                        && json(facts.inquiries()).equals(compact((String) last.get("i"))) && json(facts.unsubscribes()).equals(compact((String) last.get("u")))
                        && Objects.equals(facts.revenue(), ((Number) last.get("observed_revenue_won")).longValue());
                if (same) continue;
                revision = ((Number) last.get("revision")).intValue() + 1;
            }
            db.update("""
                    INSERT INTO crm_enrollment_outcome_revisions(organization_id, enrollment_id, revision, computed_at, input_watermark, target_purchase,
                        other_purchase, inquiry, unsubscribe, target_order_ids, other_order_ids, inquiry_ids, unsubscribe_ids, observed_revenue_won, reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?) ON CONFLICT (organization_id, enrollment_id, revision) DO NOTHING""",
                    organizationId, id, revision, Timestamp.from(now), watermark, facts.target(), !facts.otherOrders().isEmpty(), !facts.inquiries().isEmpty(),
                    !facts.unsubscribes().isEmpty(), json(facts.targetOrders()), json(facts.otherOrders()), json(facts.inquiries()), json(facts.unsubscribes()),
                    facts.revenue(), revision == 1 ? "INITIAL" : "SOURCE_CHANGED");
            written++;
        }
        return written;
    }

    private static String compact(String jsonb) {
        try {
            return JSON.writeValueAsString(JSON.readTree(jsonb));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
