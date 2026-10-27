package com.relayops.crm.state;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.lifecycle.LifecycleCalculator;
import com.relayops.crm.lifecycle.LifecycleModel;
import com.relayops.crm.lifecycle.LifecycleModel.CycleSource;
import com.relayops.crm.lifecycle.LifecycleModel.Result;
import com.relayops.crm.lifecycle.LifecycleModel.Settings;
import com.relayops.crm.lifecycle.LifecycleModel.StoreCycle;
import com.relayops.crm.lifecycle.LifecycleModel.ValidOrder;
import com.relayops.crm.lifecycle.StoreCycleCalculator;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 고객 한 명의 생애 단계를 원천 유효 주문·일별 상점 주기·회사값으로 계산한다(설계서 2부 1장, 부록 B-8 "고객 상태 조회 첫 구현").
 * 상점 주기 활성 행이 없으면 원천으로 계산해 revision 0으로 저장하고, 있으면 저장된 행을 쓴다(정정은 상태 실행 단계).
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CustomerStateService {
    /** 지금 스키마의 유효 주문: 결제 성공, 취소·결제 환불·반품 환불 제외(부분 환불 칸은 아직 없음). */
    static final String VALID_ORDERS = """
            FROM orders o
            LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
            LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
            WHERE o.organization_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL""";

    private final JdbcTemplate db;
    private final Clock clock;
    /**
     * 실행 입력이 고정된(사건 경계가 있는) 계산에서 회사 전체 구매일을 회사마다 한 벌만 둔다. 같은 입력(경계·기준 시각·설정 판·시간대)이면
     * 결과가 같으므로 고객마다 다시 읽지 않는다(S6 D1 실측: 고객마다 다시 읽어 2천 명에 434초). 입력이 다르면 새로 읽어 바꾼다.
     * 실행(정기 상태 실행의 시도, 정정 날짜 하나)이 끝나면 {@link #releaseSharedPurchaseDates}로 해제한다.
     */
    private final Map<Long, SharedDates> sharedDates = new ConcurrentHashMap<>();

    private record SharedDates(String key, Map<Long, TreeSet<LocalDate>> dates) {}

    public CustomerStateService(JdbcTemplate db, com.relayops.crm.jobs.BusinessClock clock) {
        this.db = db;
        this.clock = clock.clock();
    }

    public record CompanySettings(Settings settings, ZoneId zone) {}

    public record SourceOrder(long orderId, LocalDate purchaseDate, boolean estimated) {}

    public record State(long customerId, Result result, boolean contactOnly, List<SourceOrder> sourceOrders, int quarantinedFutureOrders,
                        long inputWatermark, Instant calculatedAt) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 실행이 상태 값과 같은 행(customer_state_values.explanation)에 남기는 판단 근거. 조회 응답의 allowedFacts·sourceOrders와 같은 칸이고
     * 고객 가치(금액·등급)는 넣지 않는다(부록 B-8 "고객 상태 조회의 발행 결과 읽기").
     */
    public static String explanation(State state) {
        Result result = state.result();
        LifecycleModel.Facts facts = result.facts();
        LifecycleModel.ReturnEvent returning = result.activeReturn();
        Map<String, Object> allowed = new LinkedHashMap<>();
        allowed.put("orderCount", facts.orderCount());
        allowed.put("lastPurchaseDate", text(facts.lastPurchaseDate()));
        allowed.put("daysSinceLastPurchase", facts.daysSinceLastPurchase());
        allowed.put("personalCycleDays", facts.personalCycleDays());
        allowed.put("personalCycleFromStore", facts.personalCycleFromStore());
        allowed.put("storeCycleDays", facts.storeCycleDays());
        allowed.put("churnBoundaryDays", facts.churnBoundaryDays());
        allowed.put("newDays", facts.newDays());
        allowed.put("personalCycleOverChurnBoundary", result.personalCycleOverChurnBoundary());
        allowed.put("returnStartDate", returning == null ? null : text(returning.returnStartDate()));
        allowed.put("returnUntil", returning == null ? null : text(returning.returnUntil()));
        allowed.put("returnCycleDays", returning == null ? null : returning.returnCycleDays());
        List<Map<String, Object>> sources = new ArrayList<>();
        for (SourceOrder order : state.sourceOrders()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("orderId", Long.toString(order.orderId()));
            row.put("purchaseDate", text(order.purchaseDate()));
            row.put("estimated", order.estimated());
            sources.add(row);
        }
        Map<String, Object> explanation = new LinkedHashMap<>();
        explanation.put("calcVersion", LifecycleModel.CALC_VERSION);
        explanation.put("storeCycleRevision", result.storeCycle().revision());
        explanation.put("quarantinedFutureOrderCount", state.quarantinedFutureOrders());
        explanation.put("allowedFacts", allowed);
        explanation.put("sourceOrders", sources);
        try {
            return JSON.writeValueAsString(explanation);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 발행 직전 검사: 이 run에 근거(explanation)가 빠진 값 행이 하나라도 있으면 발행하지 않고 실패시킨다. 그래서 발행된 결과에서 근거가 없는 행은
     * V42 이전에 만든 행뿐이고, 조회는 그것을 "근거 미보존"(NOT_RETAINED)으로 보인다(부록 B-8 "고객 상태 조회의 발행 결과 읽기").
     */
    static void requireEvidence(JdbcTemplate db, long organizationId, long stateRunId) {
        Integer missing = db.queryForObject("SELECT count(*) FROM customer_state_values WHERE organization_id = ? AND state_run_id = ? AND explanation IS NULL",
                Integer.class, organizationId, stateRunId);
        if (missing != null && missing > 0) throw new IllegalStateException("state run " + stateRunId + " has " + missing + " rows without evidence");
    }

    private static String text(LocalDate date) {
        return date == null ? null : date.toString();
    }

    public CompanySettings settings(long organizationId) {
        return db.query("""
                SELECT version, organization_timezone, lifecycle_churn_multiplier, lifecycle_new_days, lifecycle_default_store_cycle_days
                FROM organization_settings WHERE organization_id = ?""", (rs, n) -> new CompanySettings(
                new Settings(rs.getInt("lifecycle_churn_multiplier"), rs.getInt("lifecycle_new_days"),
                        rs.getInt("lifecycle_default_store_cycle_days"), rs.getLong("version")),
                ZoneId.of(rs.getString("organization_timezone"))), organizationId).stream().findFirst()
                // 설정 행이 없는 회사는 시작값(설정 판 0)으로 계산한다.
                .orElse(new CompanySettings(new Settings(2, 90, 60, 0), ZoneId.of("Asia/Seoul")));
    }

    public LocalDate today(ZoneId zone) {
        return LocalDate.now(clock.withZone(zone));
    }

    public boolean customerExists(long organizationId, long customerId) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM customers WHERE id = ? AND organization_id = ?)",
                Boolean.class, customerId, organizationId));
    }

    /** 상담 담당자가 이 고객을 볼 근거(설계서 3부 1장): 지금 담당자로 지정된 상담, 또는 자기에게 배정된 끝나지 않은 작업. */
    public boolean agentHasBasis(long organizationId, long customerId, long userId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM conversations WHERE organization_id = ? AND customer_id = ? AND assigned_user_id = ?)
                    OR EXISTS (SELECT 1 FROM crm_tasks WHERE organization_id = ? AND customer_id = ? AND assignee_user_id = ? AND status = 'IN_PROGRESS')""",
                Boolean.class, organizationId, customerId, userId, organizationId, customerId, userId));
    }

    /**
     * 상태 계산 입력(부록 B-8 "상태 계산·상점 주기·복귀·정정의 사건 경계"). inputEventSeq가 있으면 그 번호 이하 원천 사건으로 주문을 읽고,
     * 없으면(V45 이전 실행 행·실행 밖 계산) 지금 원장을 읽는다. 기준 시각 뒤 구매는 격리하고, 설정은 company(실행 행의 복사본)로 계산한다.
     */
    public record StateInput(Instant asOf, Long inputEventSeq, long orderIdWatermark, CompanySettings company) {
        public String kind() {
            return inputEventSeq == null ? "ORDER_ID" : "EVENT_SEQ";
        }
    }

    /** 지금 원장·지금 설정으로 계산하는 입력(실행 밖). */
    public StateInput liveInput(long organizationId) {
        return new StateInput(clock.instant(), null, maxOrderId(organizationId), settings(organizationId));
    }

    long maxOrderId(long organizationId) {
        return db.queryForObject("SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?", Long.class, organizationId);
    }

    public long committedInputSeq(long organizationId) {
        return db.queryForObject("SELECT COALESCE(max(committed_input_seq), 0) FROM crm_tenant_cursors WHERE organization_id = ?", Long.class, organizationId);
    }

    /** 실행 행에 고정하는 설정 복사본. */
    public static String settingsSnapshot(CompanySettings company) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("version", company.settings().version());
        snapshot.put("churnMultiplier", company.settings().churnMultiplier());
        snapshot.put("newDays", company.settings().newDays());
        snapshot.put("defaultStoreCycleDays", company.settings().defaultStoreCycleDays());
        snapshot.put("timezone", company.zone().getId());
        try {
            return JSON.writeValueAsString(snapshot);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static CompanySettings fromSnapshot(String snapshot) {
        try {
            var node = JSON.readTree(snapshot);
            return new CompanySettings(new Settings(node.get("churnMultiplier").asInt(), node.get("newDays").asInt(), node.get("defaultStoreCycleDays").asInt(),
                    node.get("version").asLong()), ZoneId.of(node.get("timezone").asText()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public State state(long organizationId, long customerId, LocalDate basisDate) {
        return state(organizationId, customerId, basisDate, liveInput(organizationId));
    }

    /**
     * 상태 실행 행에 고정한 입력(기준 시각·사건 경계·주문 ID 참고값·설정 복사본). 설정 복사본이 없는 옛 행(V45 이전)은 지금 설정,
     * 사건 경계가 없는 옛 행은 지금 원장으로 이어 간다(숫자를 다시 해석하지 않음).
     */
    public StateInput runInput(long organizationId, long stateRunId) {
        return db.queryForObject("""
                SELECT as_of_at, input_event_seq, input_watermark, settings_snapshot::text AS snapshot FROM customer_state_runs
                WHERE organization_id = ? AND id = ?""", (rs, n) -> new StateInput(rs.getTimestamp("as_of_at").toInstant(),
                (Long) rs.getObject("input_event_seq", Long.class), rs.getLong("input_watermark"),
                rs.getString("snapshot") == null ? settings(organizationId) : fromSnapshot(rs.getString("snapshot"))), organizationId, stateRunId);
    }

    public State state(long organizationId, long customerId, LocalDate basisDate, StateInput input) {
        Instant asOf = input.asOf();
        CompanySettings company = input.company();
        List<ValidOrder> orders = new ArrayList<>();
        List<SourceOrder> sources = new ArrayList<>();
        int[] future = {0};
        RowCallbackHandler collect = rs -> {
            Instant paidAt = rs.getTimestamp("ordered_at").toInstant();
            if (paidAt.isAfter(asOf)) {
                future[0]++;
                return;
            }
            LocalDate date = paidAt.atZone(company.zone()).toLocalDate();
            orders.add(new ValidOrder(rs.getLong("id"), paidAt, date));
            if (!date.isAfter(basisDate)) sources.add(new SourceOrder(rs.getLong("id"), date, rs.getBoolean("ordered_at_estimated")));
        };
        if (input.inputEventSeq() == null) {
            db.query("SELECT o.id, o.ordered_at, o.ordered_at_estimated " + VALID_ORDERS + " AND o.customer_id = ? ORDER BY o.ordered_at, o.id", collect,
                    organizationId, customerId);
        } else {
            db.query(EVENT_VALID_ORDERS + " WHERE o.customer_id = ? ORDER BY ordered_at, id", collect,
                    organizationId, input.inputEventSeq(), customerId, customerId, organizationId, input.inputEventSeq(), customerId);
        }

        StoreCycles cycles = new StoreCycles(organizationId, input);
        Result result = LifecycleCalculator.classify(orders, basisDate, company.settings(), cycles::at);
        boolean contactOnly = result.stage() == LifecycleModel.Stage.SIGNED_UP_ONLY && onlyContactRecords(organizationId, customerId);
        return new State(customerId, result, contactOnly, sources, future[0], input.orderIdWatermark(), asOf);
    }

    /**
     * 사건 번호 경계 이하 원천 사건을 주문 단위로 투영한 유효 주문(VALID_ORDERS와 같은 정의: 결제 상태, 결제 환불 없음, 반품 환불 없음).
     * 품목·상품 연결은 보지 않는다. 자리표시자: 회사, 경계, (고객 또는 NULL), (같은 값), 회사, 경계 — 뒤에 WHERE 조건을 붙인다.
     * 주문·결제·반품 사건을 (주문, 종류, 원천 ID)마다 최신 하나로 줄인 뒤 주문별로 묶어 한 번에 판정한다. 결제·반품을 따로 NOT EXISTS로 거르면
     * 회사 전체 계산에서 플래너가 주문 수를 1로 잘못 추정해 중첩 반복을 골라 고객 2만 명에 356초가 걸렸다(S6 D1, 이 형태로 1.5초, 결과 집합 동일).
     * 구매 시각 추정 여부는 V45부터 사건에 있고, 그 전 사건은 주문 행의 값(가져오기 때 정해지는 속성)을 읽는다.
     */
    static final String EVENT_VALID_ORDERS = """
            WITH mine AS (
                SELECT DISTINCT order_id FROM crm_source_events
                WHERE organization_id = ? AND source_type = 'ORDER' AND input_seq <= ? AND (CAST(? AS BIGINT) IS NULL OR customer_id = CAST(? AS BIGINT))),
            latest AS (
                SELECT DISTINCT ON (order_id, source_type, source_id) order_id, source_type, customer_id, payload FROM crm_source_events
                WHERE organization_id = ? AND source_type IN ('ORDER', 'PAYMENT', 'RETURN') AND input_seq <= ? AND order_id IN (SELECT order_id FROM mine)
                ORDER BY order_id, source_type, source_id, input_seq DESC),
            per_order AS (
                SELECT order_id,
                       (array_agg(customer_id) FILTER (WHERE source_type = 'ORDER'))[1] AS customer_id,
                       (array_agg(payload) FILTER (WHERE source_type = 'ORDER'))[1] AS ord,
                       COALESCE(bool_or(source_type = 'PAYMENT' AND payload->>'deleted' IS NULL AND payload->>'status' <> 'PAID'), FALSE) AS payment_refunded,
                       COALESCE(bool_or(source_type = 'RETURN' AND payload->>'deleted' IS NULL AND payload->>'refundedAt' IS NOT NULL), FALSE) AS return_refunded
                FROM latest GROUP BY order_id),
            o AS (
                SELECT p.order_id AS id, p.customer_id, (p.ord->>'orderedAt')::timestamptz AS ordered_at,
                       COALESCE((p.ord->>'orderedAtEstimated')::boolean, (SELECT x.ordered_at_estimated FROM orders x WHERE x.id = p.order_id), FALSE)
                           AS ordered_at_estimated
                FROM per_order p
                WHERE p.ord->>'status' = 'PAID' AND p.ord->>'deleted' IS NULL AND NOT p.payment_refunded AND NOT p.return_refunded)
            SELECT id, customer_id, ordered_at, ordered_at_estimated FROM o""";

    /**
     * 정정 실행: 그 날짜의 상점 주기를 정정 입력(묶음의 사건 경계·그날의 기준 시각·설정)으로 다시 계산해 새 revision 행으로 넣고 활성 행을 바꾼다
     * (옛 행은 남김, 부록 B-8 "과거 날짜 정정 실행"). 같은 날짜·같은 revision이 이미 있으면(재개) 그대로 둔다. 호출하는 쪽 트랜잭션 안에서 부른다.
     */
    public void correctStoreCycle(long organizationId, LocalDate date, int revision, long jobRunId, StateInput input) {
        CompanySettings company = input.company();
        StoreCycle computed = StoreCycleCalculator.calculate(date, List.copyOf(purchaseDates(organizationId, input).values().stream()
                .map(set -> (List<LocalDate>) new ArrayList<>(set)).toList()), company.settings().defaultStoreCycleDays());
        int inserted = db.update("""
                INSERT INTO crm_store_cycle_daily(organization_id, cycle_date, revision, cycle_days, raw_mean_days, source, interval_count, customer_count,
                    window_start, window_end, as_of_at, input_watermark, settings_version_id, calc_version, job_run_id, is_active, input_event_seq)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?) ON CONFLICT (organization_id, cycle_date, revision) DO NOTHING""",
                organizationId, date, revision, computed.cycleDays(), computed.rawMeanDays(), computed.source().name(), computed.intervalCount(),
                computed.customerCount(), date.minusDays(StoreCycleCalculator.WINDOW_DAYS), date.minusDays(1), Timestamp.from(input.asOf()),
                input.orderIdWatermark(), company.settings().version(), LifecycleModel.CALC_VERSION, jobRunId, input.inputEventSeq());
        if (inserted == 1) {
            db.update("UPDATE crm_store_cycle_daily SET is_active = FALSE WHERE organization_id = ? AND cycle_date = ? AND is_active", organizationId, date);
            db.update("UPDATE crm_store_cycle_daily SET is_active = TRUE WHERE organization_id = ? AND cycle_date = ? AND revision = ?",
                    organizationId, date, revision);
        }
    }

    /** 실행이 끝나면 그 회사의 공유 구매일을 놓는다. 같은 회사의 다른 실행이 아직 쓰고 있으면 그 실행은 다음 고객에서 다시 읽는다(결과는 같음). */
    public void releaseSharedPurchaseDates(long organizationId) {
        sharedDates.remove(organizationId);
    }

    /** 지금 공유 구매일을 들고 있는 회사 수(시험·관측용). */
    public int sharedPurchaseDateCompanies() {
        return sharedDates.size();
    }

    /** 회사 전체 고객의 유효 구매일(같은 입력 경계·기준 시각). */
    private Map<Long, TreeSet<LocalDate>> purchaseDates(long organizationId, StateInput input) {
        Map<Long, TreeSet<LocalDate>> dates = new HashMap<>();
        RowCallbackHandler collect = rs -> {
            LocalDate date = rs.getTimestamp("ordered_at").toInstant().atZone(input.company().zone()).toLocalDate();
            dates.computeIfAbsent(rs.getLong("customer_id"), id -> new TreeSet<>()).add(date);
        };
        if (input.inputEventSeq() == null) {
            db.query("SELECT o.customer_id, o.ordered_at " + VALID_ORDERS + " AND o.ordered_at <= ?", collect, organizationId, Timestamp.from(input.asOf()));
        } else {
            db.query(EVENT_VALID_ORDERS + " WHERE ordered_at <= ?", collect, organizationId, input.inputEventSeq(), null, null, organizationId,
                    input.inputEventSeq(), Timestamp.from(input.asOf()));
        }
        return dates;
    }

    private boolean onlyContactRecords(long organizationId, long customerId) {
        List<String> kinds = db.queryForList("""
                SELECT r.record_kind FROM source_customer_records r
                JOIN LATERAL (SELECT l.customer_id FROM identity_links l
                              WHERE l.organization_id = r.organization_id AND l.record_id = r.id ORDER BY l.id DESC LIMIT 1) current_link ON TRUE
                WHERE r.organization_id = ? AND current_link.customer_id = ?""", String.class, organizationId, customerId);
        return !kinds.isEmpty() && kinds.stream().allMatch("CONTACT"::equals);
    }

    /** 일별 상점 주기: 활성 행이 있으면 그 행, 없으면 같은 입력으로 계산해 revision 0으로 저장(동시에 넣으면 먼저 들어간 행을 씀). */
    private final class StoreCycles {
        private final long organizationId;
        private final StateInput input;
        private final Map<LocalDate, StoreCycle> loaded = new HashMap<>();
        private Map<Long, TreeSet<LocalDate>> purchaseDates;

        StoreCycles(long organizationId, StateInput input) {
            this.organizationId = organizationId;
            this.input = input;
        }

        StoreCycle at(LocalDate date) {
            return loaded.computeIfAbsent(date, d -> active(d).orElseGet(() -> {
                StoreCycle computed = StoreCycleCalculator.calculate(d, List.copyOf(purchaseDates().values().stream()
                        .map(set -> (List<LocalDate>) new ArrayList<>(set)).toList()), input.company().settings().defaultStoreCycleDays());
                db.update("""
                        INSERT INTO crm_store_cycle_daily(organization_id, cycle_date, revision, cycle_days, raw_mean_days, source,
                            interval_count, customer_count, window_start, window_end, as_of_at, input_watermark, settings_version_id, calc_version, input_event_seq)
                        VALUES (?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""",
                        organizationId, d, computed.cycleDays(), computed.rawMeanDays(), computed.source().name(), computed.intervalCount(),
                        computed.customerCount(), d.minusDays(StoreCycleCalculator.WINDOW_DAYS), d.minusDays(1), Timestamp.from(input.asOf()),
                        input.orderIdWatermark(), input.company().settings().version(), LifecycleModel.CALC_VERSION, input.inputEventSeq());
                return active(d).orElseThrow();
            }));
        }

        private Optional<StoreCycle> active(LocalDate date) {
            return db.query("""
                    SELECT cycle_date, cycle_days, raw_mean_days, source, interval_count, customer_count, revision
                    FROM crm_store_cycle_daily WHERE organization_id = ? AND cycle_date = ? AND is_active""", (rs, n) -> new StoreCycle(
                    rs.getObject("cycle_date", LocalDate.class), rs.getInt("cycle_days"), (BigDecimal) rs.getObject("raw_mean_days"),
                    CycleSource.valueOf(rs.getString("source")), rs.getInt("interval_count"), rs.getInt("customer_count"), rs.getInt("revision")),
                    organizationId, date).stream().findFirst();
        }

        private Map<Long, TreeSet<LocalDate>> purchaseDates() {
            if (purchaseDates != null) return purchaseDates;
            if (input.inputEventSeq() == null) {
                purchaseDates = CustomerStateService.this.purchaseDates(organizationId, input);
                return purchaseDates;
            }
            String key = input.inputEventSeq() + "|" + input.asOf() + "|" + input.company().settings().version() + "|" + input.company().zone().getId();
            SharedDates shared = sharedDates.get(organizationId);
            if (shared == null || !shared.key().equals(key)) {
                shared = new SharedDates(key, Map.copyOf(CustomerStateService.this.purchaseDates(organizationId, input)));
                sharedDates.put(organizationId, shared);
            }
            purchaseDates = shared.dates();
            return purchaseDates;
        }
    }
}
