package com.relayops.value;

import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 관측 고객 가치·RFM·세그먼트(구현 단계 4, 설계 v6 D35·D36·D39). 예측 CLV(D37·D38)는 보류.
 * 이 패키지는 처리 경로·승인·법정 기한·자동 전송 코드가 읽지 않는다(D40, AC-VOC-15, 패키지 의존 시험).
 */
@Service
public class CustomerValueService {
    static final String VALUE_VERSION = "value-v1";
    static final String SEGMENT_VERSION = "segment-v1";
    static final Set<String> RECOVERED_REASONS = Set.of("SIZE", "CHANGE_OF_MIND", "OTHER");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public CustomerValueService(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    /** 주문 한 건의 계산 입력. */
    record OrderRow(long orderId, long customer, Instant orderedAt, String status, Instant canceledAt, long payment,
                    Instant refundedAt, Long refundAmount, String returnReason, Instant deliveredAt, long cost, boolean costMissing) {}

    /** 주문 한 건의 계산 결과(D35). */
    record OrderValue(long revenue, long cost, boolean completed, boolean canceled) {}

    static OrderValue orderValue(OrderRow o, Instant asOf) {
        boolean canceled = o.canceledAt() != null ? !o.canceledAt().isAfter(asOf) : "CANCELED".equals(o.status());
        if (canceled) return new OrderValue(0, 0, false, true);
        boolean refunded = o.refundedAt() != null && !o.refundedAt().isAfter(asOf);
        long refund = refunded ? Math.min(o.payment(), o.refundAmount() == null ? o.payment() : o.refundAmount()) : 0;
        long cost = refunded && o.returnReason() != null && RECOVERED_REASONS.contains(o.returnReason()) ? 0 : o.cost();
        boolean completed = o.deliveredAt() != null && !o.deliveredAt().isAfter(asOf) && !refunded;
        return new OrderValue(o.payment() - refund, cost, completed, false);
    }

    /** D36: 점수 = 1 + ⌊5 × (RANK − 1) / n⌋, RANK는 오름차순 동점 최소 순위. 큰 값일수록 높은 점수. */
    static Map<Long, Integer> scores(Map<Long, Long> values) {
        List<Long> sorted = values.values().stream().sorted().toList();
        int n = sorted.size();
        Map<Long, Integer> out = new HashMap<>();
        for (var e : values.entrySet()) {
            int rank = sorted.indexOf(e.getValue()) + 1;
            out.put(e.getKey(), 1 + (5 * (rank - 1)) / n);
        }
        return out;
    }

    public record Snapshot(long customerId, long revenue, long cost, long contribution, long contribution12m, int completedOrders,
                           int costMissingOrders, Integer recencyDays, Integer frequency, Long monetary,
                           Integer rScore, Integer fScore, Integer mScore, List<String> segments) {}

    record Computation(List<Snapshot> snapshots, int costMissing, String fingerprint) {}

    Computation compute(long org, Instant asOf, Instant inputFrom) {
        List<OrderRow> orders = db.query("""
                SELECT o.id,
                       COALESCE((SELECT a.canonical_customer_id FROM customer_aliases a WHERE a.organization_id=o.organization_id
                                 AND a.alias_customer_id=o.customer_id ORDER BY a.id DESC LIMIT 1), o.customer_id) AS customer,
                       o.ordered_at, o.status, o.canceled_at, COALESCE(p.amount, o.amount) AS payment,
                       r.refunded_at, r.refund_amount, r.reason_code, f.delivered_at,
                       COALESCE((SELECT sum(i.unit_cost * i.quantity) FROM order_items i WHERE i.order_id=o.id AND i.organization_id=o.organization_id), 0) AS cost,
                       EXISTS (SELECT 1 FROM order_items i WHERE i.order_id=o.id AND i.organization_id=o.organization_id AND i.unit_cost IS NULL)
                         OR NOT EXISTS (SELECT 1 FROM order_items i WHERE i.order_id=o.id AND i.organization_id=o.organization_id) AS cost_missing
                FROM orders o
                LEFT JOIN payments p ON p.order_id=o.id AND p.organization_id=o.organization_id
                LEFT JOIN order_returns r ON r.order_id=o.id AND r.organization_id=o.organization_id
                LEFT JOIN fulfillments f ON f.order_id=o.id AND f.organization_id=o.organization_id
                WHERE o.organization_id=? AND o.ordered_at <= ? AND (CAST(? AS timestamptz) IS NULL OR o.ordered_at >= CAST(? AS timestamptz))
                ORDER BY o.id
                """, (rs, n) -> new OrderRow(rs.getLong(1), rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getString(4),
                instant(rs.getTimestamp(5)), rs.getLong(6), instant(rs.getTimestamp(7)), (Long) rs.getObject(8), rs.getString(9),
                instant(rs.getTimestamp(10)), rs.getLong(11), rs.getBoolean(12)),
                org, Timestamp.from(asOf), ts(inputFrom), ts(inputFrom));
        Instant yearAgo = asOf.atZone(ZoneOffset.UTC).minusMonths(12).toInstant();
        Map<Long, List<OrderRow>> byCustomer = new TreeMap<>();
        StringBuilder print = new StringBuilder();
        for (OrderRow o : orders) {
            byCustomer.computeIfAbsent(o.customer(), k -> new ArrayList<>()).add(o);
            print.append(o).append('\n');
        }
        int costMissingTotal = 0;
        Map<Long, long[]> base = new LinkedHashMap<>(); // revenue, cost, contribution, contribution12m, completed, costMissing
        Map<Long, Long> recency = new HashMap<>(), frequency = new HashMap<>(), monetary = new HashMap<>();
        Map<Long, List<String>> segments = new HashMap<>();
        Map<Long, Long> contribution12 = new HashMap<>();
        for (var entry : byCustomer.entrySet()) {
            long customer = entry.getKey();
            long revenue = 0, cost = 0, c12 = 0, completed = 0, missing = 0, f = 0, m = 0;
            Instant lastCompleted = null, firstOrder = null;
            List<Instant> completedTimes = new ArrayList<>();
            for (OrderRow o : entry.getValue()) {
                OrderValue v = orderValue(o, asOf);
                revenue += v.revenue();
                cost += v.cost();
                if (o.costMissing() && !v.canceled()) missing++;
                if (firstOrder == null || o.orderedAt().isBefore(firstOrder)) firstOrder = o.orderedAt();
                if (o.orderedAt().isAfter(yearAgo)) c12 += v.revenue() - v.cost();
                if (v.completed()) {
                    completed++;
                    completedTimes.add(o.orderedAt());
                    if (lastCompleted == null || o.orderedAt().isAfter(lastCompleted)) lastCompleted = o.orderedAt();
                    if (o.orderedAt().isAfter(yearAgo)) { f++; m += v.revenue(); }
                }
            }
            costMissingTotal += missing;
            base.put(customer, new long[]{revenue, cost, revenue - cost, c12, completed, missing});
            contribution12.put(customer, c12);
            if (f > 0) {
                recency.put(customer, Duration.between(lastCompleted, asOf).toDays());
                frequency.put(customer, f);
                monetary.put(customer, m);
            }
            List<String> seg = new ArrayList<>();
            if (completed >= 2) {
                Collections.sort(completedTimes);
                List<Long> gaps = new ArrayList<>();
                for (int i = 1; i < completedTimes.size(); i++) gaps.add(Duration.between(completedTimes.get(i - 1), completedTimes.get(i)).toDays());
                Collections.sort(gaps);
                double median = gaps.size() % 2 == 1 ? gaps.get(gaps.size() / 2) : (gaps.get(gaps.size() / 2 - 1) + gaps.get(gaps.size() / 2)) / 2.0;
                if (Duration.between(lastCompleted, asOf).toDays() > Math.max(2 * median, 60)) seg.add("AT_RISK");
            }
            if (firstOrder != null && Duration.between(firstOrder, asOf).toDays() < 90) seg.add("NEW");
            segments.put(customer, seg);
        }
        // HIGH_VALUE: 최근 12개월 공헌이익 상위 20%(동점은 같이 포함). 12개월 주문이 있는 고객 중
        List<Long> active = byCustomer.keySet().stream().filter(c -> byCustomer.get(c).stream().anyMatch(o -> o.orderedAt().isAfter(yearAgo))).toList();
        int top = (int) Math.ceil(active.size() * 0.2);
        if (top > 0) {
            List<Long> desc = active.stream().map(contribution12::get).sorted(Comparator.reverseOrder()).toList();
            long cut = desc.get(top - 1);
            for (Long c : active) if (contribution12.get(c) >= cut && contribution12.get(c) > 0) segments.get(c).add(0, "HIGH_VALUE");
        }
        Map<Long, Long> recencyScoreInput = new HashMap<>();
        recency.forEach((k, v) -> recencyScoreInput.put(k, -v)); // 최근일수록 높은 점수
        Map<Long, Integer> r = scores(recencyScoreInput), fs = scores(frequency), ms = scores(monetary);
        List<Snapshot> snapshots = new ArrayList<>();
        for (var e : base.entrySet()) {
            long c = e.getKey();
            long[] b = e.getValue();
            List<String> seg = segments.get(c).isEmpty() ? List.of("REGULAR") : List.copyOf(segments.get(c));
            snapshots.add(new Snapshot(c, b[0], b[1], b[2], b[3], (int) b[4], (int) b[5],
                    recency.containsKey(c) ? recency.get(c).intValue() : null, frequency.containsKey(c) ? frequency.get(c).intValue() : null,
                    monetary.get(c), r.get(c), fs.get(c), ms.get(c), seg));
        }
        return new Computation(snapshots, costMissingTotal, sha256(VALUE_VERSION + "|" + asOf + "|" + inputFrom + "|" + print));
    }

    public Map<String, Object> run(long org, long actorId, String asOfText, String inputFromText) {
        requireRunner(member(org, actorId));
        Instant asOf = parse(asOfText, true);
        Instant inputFrom = inputFromText == null || inputFromText.isBlank() ? null : parse(inputFromText, false);
        return tx.execute(s -> save(org, actorId, asOf, inputFrom, null));
    }

    /** AC-VOC-22: 같은 기준 시각·입력 시작·버전으로 다시 계산해 비교하고, 원장이 바뀌었으면 inputChanged. */
    public Map<String, Object> recalculate(long org, long actorId, long runId) {
        requireRunner(member(org, actorId));
        List<Map<String, Object>> rows = db.queryForList("SELECT as_of, input_from, input_fingerprint FROM customer_value_runs WHERE organization_id=? AND id=?", org, runId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "고객 가치 실행을 찾을 수 없습니다.");
        Instant asOf = ((Timestamp) rows.get(0).get("as_of")).toInstant();
        Instant inputFrom = rows.get(0).get("input_from") == null ? null : ((Timestamp) rows.get(0).get("input_from")).toInstant();
        return tx.execute(s -> {
            Map<String, Object> view = save(org, actorId, asOf, inputFrom, runId);
            long newRun = (Long) view.get("runId");
            boolean inputChanged = !rows.get(0).get("input_fingerprint").equals(view.get("inputFingerprint"));
            boolean same = snapshotRows(runId).equals(snapshotRows(newRun));
            view.put("recalculatedFrom", runId);
            view.put("inputChanged", inputChanged);
            view.put("sameAsOriginal", same);
            return view;
        });
    }

    private Map<String, Object> save(long org, long actorId, Instant asOf, Instant inputFrom, Long recalculatedFrom) {
        Instant cutoff = Instant.now();
        Computation c = compute(org, asOf, inputFrom);
        Long runId = db.queryForObject("""
                INSERT INTO customer_value_runs(organization_id, as_of, input_from, cutoff, value_version, segment_version, recalculated_from,
                    input_fingerprint, customer_count, cost_missing_orders, requested_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?) RETURNING id""", Long.class, org, Timestamp.from(asOf), ts(inputFrom), Timestamp.from(cutoff),
                VALUE_VERSION, SEGMENT_VERSION, recalculatedFrom, c.fingerprint(), c.snapshots().size(), c.costMissing(), actorId);
        for (Snapshot s : c.snapshots()) {
            db.update("""
                    INSERT INTO customer_value_snapshots(organization_id, run_id, customer_id, revenue, cost, contribution, contribution_12m,
                        completed_orders, cost_missing_orders, recency_days, frequency, monetary, r_score, f_score, m_score)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", org, runId, s.customerId(), s.revenue(), s.cost(), s.contribution(),
                    s.contribution12m(), s.completedOrders(), s.costMissingOrders(), s.recencyDays(), s.frequency(), s.monetary(),
                    s.rScore(), s.fScore(), s.mScore());
            for (String seg : s.segments()) {
                db.update("INSERT INTO segment_memberships(organization_id, run_id, customer_id, segment) VALUES (?,?,?,?)", org, runId, s.customerId(), seg);
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("runId", runId);
        view.put("asOf", asOf.toString());
        view.put("inputFrom", inputFrom == null ? null : inputFrom.toString());
        view.put("valueVersion", VALUE_VERSION);
        view.put("segmentVersion", SEGMENT_VERSION);
        view.put("customerCount", c.snapshots().size());
        view.put("costMissingOrders", c.costMissing());
        view.put("inputFingerprint", c.fingerprint());
        return view;
    }

    private List<String> snapshotRows(long runId) {
        return db.query("""
                SELECT v.customer_id, revenue, cost, contribution, contribution_12m, completed_orders, recency_days, frequency, monetary,
                       r_score, f_score, m_score,
                       (SELECT string_agg(segment, ',' ORDER BY segment) FROM segment_memberships m WHERE m.run_id=v.run_id AND m.customer_id=v.customer_id)
                FROM customer_value_snapshots v WHERE run_id=? ORDER BY customer_id""", (rs, n) -> {
            StringBuilder b = new StringBuilder();
            for (int i = 1; i <= 13; i++) b.append(rs.getObject(i)).append('|');
            return b.toString();
        }, runId);
    }

    public Map<String, Object> latest(long org, long actorId) {
        requireReader(member(org, actorId));
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT id, as_of, input_from, value_version, segment_version, customer_count, cost_missing_orders, created_at
                FROM customer_value_runs WHERE organization_id=? ORDER BY id DESC LIMIT 1""", org);
        Map<String, Object> view = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            view.put("lastRun", null);
            view.put("result", Map.of("state", "NONE"));
            return view;
        }
        Map<String, Object> r = rows.get(0);
        view.put("lastRun", Map.of("runId", r.get("id"), "asOf", ((Timestamp) r.get("as_of")).toInstant().toString(),
                "createdAt", ((Timestamp) r.get("created_at")).toInstant().toString()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("state", "HAS_RESULT");
        result.put("customerCount", r.get("customer_count"));
        result.put("costMissingOrders", r.get("cost_missing_orders"));
        result.put("valueVersion", r.get("value_version"));
        result.put("segmentVersion", r.get("segment_version"));
        Map<String, Object> segs = new LinkedHashMap<>();
        db.query("SELECT segment, count(*) FROM segment_memberships WHERE run_id=? GROUP BY 1 ORDER BY 1", rs -> { segs.put(rs.getString(1), rs.getLong(2)); }, r.get("id"));
        result.put("segments", segs);
        view.put("result", result);
        return view;
    }

    public Map<String, Object> snapshots(long org, long actorId, long runId, Integer page, Integer size) {
        requireReader(member(org, actorId));
        Integer exists = db.queryForObject("SELECT count(*) FROM customer_value_runs WHERE organization_id=? AND id=?", Integer.class, org, runId);
        if (exists == null || exists == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "고객 가치 실행을 찾을 수 없습니다.");
        int p = page == null || page < 0 ? 0 : page, s = size == null || size < 1 || size > 200 ? 50 : size;
        List<Map<String, Object>> items = db.query("""
                SELECT customer_id, revenue, cost, contribution, contribution_12m, completed_orders, cost_missing_orders,
                       recency_days, frequency, monetary, r_score, f_score, m_score,
                       (SELECT array_agg(segment ORDER BY segment) FROM segment_memberships m WHERE m.run_id=v.run_id AND m.customer_id=v.customer_id) AS segments
                FROM customer_value_snapshots v WHERE run_id=? ORDER BY contribution DESC, customer_id LIMIT ? OFFSET ?""", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("customerId", rs.getLong(1));
            m.put("revenue", rs.getLong(2));
            m.put("cost", rs.getLong(3));
            m.put("contribution", rs.getLong(4));
            m.put("contribution12m", rs.getLong(5));
            m.put("completedOrders", rs.getInt(6));
            m.put("costMissingOrders", rs.getInt(7));
            m.put("rfm", Map.of("recencyDays", Objects.toString(rs.getObject(8), ""), "frequency", Objects.toString(rs.getObject(9), ""),
                    "monetary", Objects.toString(rs.getObject(10), ""), "r", Objects.toString(rs.getObject(11), ""),
                    "f", Objects.toString(rs.getObject(12), ""), "m", Objects.toString(rs.getObject(13), "")));
            java.sql.Array arr = rs.getArray(14);
            m.put("segments", arr == null ? List.of() : List.of((String[]) arr.getArray()));
            return m;
        }, runId, s, p * s);
        Integer total = db.queryForObject("SELECT count(*) FROM customer_value_snapshots WHERE run_id=?", Integer.class, runId);
        return Map.of("items", items, "page", p, "size", s, "total", total == null ? 0 : total);
    }

    private Actor member(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    /** 10.4: 고객 가치 실행은 ADMIN·MANAGER. */
    private static void requireRunner(Actor actor) {
        if (!actor.isManager()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "고객 가치 실행은 팀장만 할 수 있습니다.");
    }

    /** 결과 읽기는 대표·운영 관리자·마케팅 담당자만(허용 목록, 결정사항 D31). */
    private static void requireReader(Actor actor) {
        if (!actor.canSeeCustomerValue()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "고객 가치는 대표·운영 관리자·마케팅 담당자만 볼 수 있습니다.");
        }
    }

    private static Instant parse(String value, boolean notFuture) {
        if (value == null || value.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_REQUIRED", "asOf가 필요합니다.");
        try {
            // DB(마이크로초)에 저장한 값과 같게 맞춰야 재계산의 입력 지문이 같다
            Instant t = OffsetDateTime.parse(value).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            if (notFuture && t.isAfter(Instant.now())) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_IN_FUTURE", "asOf는 지금보다 늦을 수 없습니다.");
            return t;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AS_OF", "날짜 형식이 올바르지 않습니다.");
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
