package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 상품 주기 조정 제안(설계서 2부 5장 "일수 조정: 상품 주기와 상점 평균을 분리"). 제안일 전 90일 안의 같은 상품 유효 구매일 간격으로 목표 일수를 만들고,
 * 지금 주기와 20% 이상 다를 때만 한 번에 20% 안으로 제안한다. 마케팅 담당자가 승인해야 새 주기 판이 되고, 새 진입부터 쓴다.
 * 90일·30명·20%는 운영 시작 가설이다. 데이터가 모자라거나 원천 이력·동기화를 확인할 수 없으면 제안하지 않고 회사 입력값을 유지한다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CycleProposals {
    static final String CALC_VERSION = "CYCLE_PROPOSAL_V1";
    static final int WINDOW_DAYS = 90;
    static final int MIN_CUSTOMERS = 30;
    static final double MIN_CHANGE = 0.20;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;

    public CycleProposals(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states) {
        this.db = db;
        this.transaction = transaction;
        this.states = states;
    }

    /** 고객별 간격 중앙값들의 중앙값을 올린 목표 일수(7~365). */
    static int target(List<List<Integer>> intervalsByCustomer) {
        List<Double> medians = new ArrayList<>();
        for (List<Integer> intervals : intervalsByCustomer) medians.add(median(intervals.stream().map(Integer::doubleValue).toList()));
        return (int) Math.min(365, Math.max(7, Math.ceil(median(medians) - 1e-9)));
    }

    static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /** 바꿀 만큼 다르면(|T−C|/C ≥ 20%) 한 번에 20% 안으로 제한한 제안 일수, 아니면 빈 값. */
    static Optional<Integer> proposal(int target, int current) {
        if (Math.abs(target - current) < MIN_CHANGE * current) return Optional.empty();
        int low = Math.max(7, (int) Math.ceil(0.8 * current));
        int high = Math.min(365, (int) Math.floor(1.2 * current));
        return Optional.of(Math.min(high, Math.max(low, target)));
    }

    public record Outcome(Long proposalId, String status, Map<String, Object> evidence) {}

    /** 상품 하나를 계산한다. 제안이 필요하면 PROPOSED 행을 만들고(이미 열린 제안이 있으면 그대로), 아니면 이유만 돌려준다. */
    public Outcome compute(long organizationId, long productId, Instant now) {
        return transaction.execute(status -> {
            ZoneId zone = states.settings(organizationId).zone();
            LocalDate basis = LocalDate.ofInstant(now, zone);
            Instant from = basis.minusDays(WINDOW_DAYS).atStartOfDay(zone).toInstant();
            Instant until = basis.atStartOfDay(zone).toInstant();
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("calcVersion", CALC_VERSION);
            evidence.put("basisDate", basis.toString());
            evidence.put("windowFrom", from.toString());
            evidence.put("windowUntil", until.toString());
            evidence.put("timeZone", zone.getId());
            List<Map<String, Object>> cycle = db.queryForList("""
                    SELECT version, enabled, cycle_days FROM crm_product_cycles WHERE organization_id = ? AND product_id = ? ORDER BY version DESC LIMIT 1""",
                    organizationId, productId);
            if (cycle.isEmpty()) return new Outcome(null, "NO_CURRENT_CYCLE", evidence);
            int version = ((Number) cycle.get(0).get("version")).intValue();
            int current = ((Number) cycle.get(0).get("cycle_days")).intValue();
            evidence.put("currentVersion", version);
            evidence.put("currentDays", current);

            // 원천 이력이 90일을 덮는지, 제안일 시작 뒤에 끝난 주문 수집이 있는지(동기화 확인)
            Timestamp earliest = db.queryForObject("SELECT min(ordered_at) FROM orders WHERE organization_id = ?", Timestamp.class, organizationId);
            Timestamp synced = db.queryForObject("""
                    SELECT max(received_at) FROM cdp_ingestion_runs WHERE organization_id = ? AND source_system = 'COMMERCE' AND status = 'COMPLETED'""",
                    Timestamp.class, organizationId);
            evidence.put("historyFrom", earliest == null ? null : earliest.toInstant().toString());
            evidence.put("lastCommerceSyncAt", synced == null ? null : synced.toInstant().toString());
            if (earliest == null || earliest.toInstant().isAfter(from)) return new Outcome(null, "HISTORY_SHORTER_THAN_90_DAYS", evidence);
            if (synced == null || synced.toInstant().isBefore(until)) return new Outcome(null, "SOURCE_SYNC_NOT_CONFIRMED", evidence);

            Map<Long, TreeSet<LocalDate>> dates = new TreeMap<>();
            db.query("""
                    SELECT o.customer_id, o.ordered_at FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
                    LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                    LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                    WHERE o.organization_id = ? AND oi.product_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL
                      AND oi.status = 'ACTIVE' AND o.ordered_at >= ? AND o.ordered_at < ?""", rs -> {
                dates.computeIfAbsent(rs.getLong("customer_id"), k -> new TreeSet<>())
                        .add(LocalDate.ofInstant(rs.getTimestamp("ordered_at").toInstant(), zone));
            }, organizationId, productId, Timestamp.from(from), Timestamp.from(until));
            Integer excluded = db.queryForObject("""
                    SELECT count(*) FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
                    LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                    LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                    WHERE o.organization_id = ? AND oi.product_id = ? AND o.ordered_at >= ? AND o.ordered_at < ?
                      AND NOT (o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL AND oi.status = 'ACTIVE')""",
                    Integer.class, organizationId, productId, Timestamp.from(from), Timestamp.from(until));

            List<List<Integer>> intervals = new ArrayList<>();
            int intervalCount = 0;
            int promoted = 0;
            for (Map.Entry<Long, TreeSet<LocalDate>> entry : dates.entrySet()) {
                List<Integer> mine = new ArrayList<>();
                LocalDate previous = null;
                for (LocalDate day : entry.getValue()) {
                    if (previous != null) {
                        mine.add((int) ChronoUnit.DAYS.between(previous, day));
                        if (promotedOn(organizationId, entry.getKey(), productId, day, zone)) promoted++;
                    }
                    previous = day;
                }
                if (!mine.isEmpty()) {
                    intervals.add(mine);
                    intervalCount += mine.size();
                }
            }
            evidence.put("customersWithInterval", intervals.size());
            evidence.put("intervals", intervalCount);
            evidence.put("excludedCanceledOrRefundedLines", excluded);
            evidence.put("intervalsEndingInFlowWindow", promoted);
            if (intervals.size() < MIN_CUSTOMERS) return new Outcome(null, "FEWER_THAN_30_CUSTOMERS", evidence);
            int target = target(intervals);
            evidence.put("targetDays", target);
            Optional<Integer> proposed = proposal(target, current);
            if (proposed.isEmpty()) return new Outcome(null, "CHANGE_BELOW_20_PERCENT", evidence);
            evidence.put("proposedDays", proposed.get());

            List<Long> open = db.queryForList("""
                    SELECT id FROM crm_product_cycle_proposals WHERE organization_id = ? AND product_id = ? AND status = 'PROPOSED' FOR UPDATE""",
                    Long.class, organizationId, productId);
            if (!open.isEmpty()) {
                long id = open.get(0);
                Integer base = db.queryForObject("SELECT base_version FROM crm_product_cycle_proposals WHERE id = ?", Integer.class, id);
                if (base != null && base == version) return new Outcome(id, "ALREADY_PROPOSED", evidence);
                db.update("""
                        UPDATE crm_product_cycle_proposals SET status = 'STALE', decided_at = ?, decision_reason = 'CYCLE_CHANGED_SINCE_PROPOSAL',
                            row_version = row_version + 1 WHERE id = ?""", Timestamp.from(now), id);
            }
            try {
                long id = db.queryForObject("""
                        INSERT INTO crm_product_cycle_proposals(organization_id, product_id, basis_date, calc_version, base_version, current_days, target_days,
                            proposed_days, evidence, proposed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?) RETURNING id""", Long.class,
                        organizationId, productId, basis, CALC_VERSION, version, current, target, proposed.get(), json(evidence), Timestamp.from(now));
                return new Outcome(id, "PROPOSED", evidence);
            } catch (DuplicateKeyException e) {
                return new Outcome(null, "ALREADY_DECIDED_TODAY", evidence);
            }
        });
    }

    /** 그 구매일이 같은 상품 흐름 진입의 귀속 기간 안이었는지(프로모션 구성 표시용). */
    private boolean promotedOn(long organizationId, long customerId, long productId, LocalDate day, ZoneId zone) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM crm_flow_enrollments WHERE organization_id = ? AND customer_id = ? AND product_id = ?
                                 AND enrolled_at < ? AND measure_end_at > ?)""", Boolean.class, organizationId, customerId, productId,
                Timestamp.from(day.plusDays(1).atStartOfDay(zone).toInstant()), Timestamp.from(day.atStartOfDay(zone).toInstant())));
    }

    /** 하루 흐름 실행 끝에 주기가 켜진 상품마다 계산(제안이 필요할 때만 행이 생김). */
    public void computeAll(long organizationId, Instant now) {
        for (Long product : db.queryForList("""
                SELECT DISTINCT ON (product_id) product_id FROM crm_product_cycles WHERE organization_id = ?
                ORDER BY product_id, version DESC""", Long.class, organizationId)) {
            Boolean enabled = db.queryForObject("""
                    SELECT enabled FROM crm_product_cycles WHERE organization_id = ? AND product_id = ? ORDER BY version DESC LIMIT 1""",
                    Boolean.class, organizationId, product);
            if (Boolean.TRUE.equals(enabled)) compute(organizationId, product, now);
        }
    }

    public record Decided(String failure, Integer version) {}

    /** 마케팅 담당자 결정. 승인은 제안 때의 주기 판이 아직 현재일 때만 새 판을 만든다. */
    public Decided decide(long organizationId, long proposalId, boolean approve, String reason, long userId, Instant now) {
        return transaction.execute(status -> {
            List<Map<String, Object>> rows = db.queryForList("""
                    SELECT product_id, base_version, proposed_days, status FROM crm_product_cycle_proposals WHERE organization_id = ? AND id = ? FOR UPDATE""",
                    organizationId, proposalId);
            if (rows.isEmpty()) return new Decided("NOT_FOUND", null);
            Map<String, Object> row = rows.get(0);
            if (!"PROPOSED".equals(row.get("status"))) return new Decided("ALREADY_DECIDED", null);
            long product = ((Number) row.get("product_id")).longValue();
            int base = ((Number) row.get("base_version")).intValue();
            Map<String, Object> cycle = db.queryForMap("""
                    SELECT version, enabled FROM crm_product_cycles WHERE organization_id = ? AND product_id = ? ORDER BY version DESC LIMIT 1 FOR UPDATE""",
                    organizationId, product);
            int current = ((Number) cycle.get("version")).intValue();
            if (current != base) {
                db.update("""
                        UPDATE crm_product_cycle_proposals SET status = 'STALE', decided_at = ?, decision_reason = 'CYCLE_CHANGED_SINCE_PROPOSAL',
                            row_version = row_version + 1 WHERE id = ?""", Timestamp.from(now), proposalId);
                return new Decided("STALE_PROPOSAL", null);
            }
            if (!approve) {
                db.update("""
                        UPDATE crm_product_cycle_proposals SET status = 'REJECTED', decided_by = ?, decided_at = ?, decision_reason = ?, row_version = row_version + 1
                        WHERE id = ?""", userId, Timestamp.from(now), reason, proposalId);
                return new Decided(null, null);
            }
            int next = current + 1;
            int days = ((Number) row.get("proposed_days")).intValue();
            db.update("""
                    INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, ?, ?, ?, ?, ?)""",
                    organizationId, product, next, cycle.get("enabled"), days, "주기 조정 제안 " + proposalId + " 승인: " + reason, userId);
            db.update("""
                    UPDATE crm_product_cycle_proposals SET status = 'APPROVED', decided_by = ?, decided_at = ?, decision_reason = ?, approved_version = ?,
                        row_version = row_version + 1 WHERE id = ?""", userId, Timestamp.from(now), reason, next, proposalId);
            return new Decided(null, next);
        });
    }

    public List<Map<String, Object>> list(long organizationId, String status) {
        return db.query("""
                SELECT c.id, c.product_id, pr.name AS product_name, c.basis_date, c.calc_version, c.base_version, c.current_days, c.target_days, c.proposed_days,
                       c.evidence::text AS evidence, c.status, c.proposed_at, c.decided_at, c.decision_reason, c.approved_version
                FROM crm_product_cycle_proposals c JOIN products pr ON pr.id = c.product_id AND pr.organization_id = c.organization_id
                WHERE c.organization_id = ? AND (?::text IS NULL OR c.status = ?::text) ORDER BY c.id DESC LIMIT 100""", (rs, n) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", Long.toString(rs.getLong("id")));
            v.put("productId", Long.toString(rs.getLong("product_id")));
            v.put("productName", rs.getString("product_name"));
            v.put("basisDate", rs.getDate("basis_date").toLocalDate().toString());
            v.put("calcVersion", rs.getString("calc_version"));
            v.put("baseVersion", rs.getInt("base_version"));
            v.put("currentDays", rs.getInt("current_days"));
            v.put("targetDays", rs.getInt("target_days"));
            v.put("proposedDays", rs.getInt("proposed_days"));
            try {
                v.put("evidence", JSON.readValue(rs.getString("evidence"), Map.class));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            v.put("status", rs.getString("status"));
            v.put("proposedAt", rs.getTimestamp("proposed_at").toInstant().toString());
            v.put("decidedAt", rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant().toString());
            v.put("decisionReason", rs.getString("decision_reason"));
            v.put("approvedVersion", rs.getObject("approved_version"));
            return v;
        }, organizationId, status, status);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
