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

    public CustomerStateService(JdbcTemplate db) {
        this.db = db;
        this.clock = Clock.systemUTC();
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

    public State state(long organizationId, long customerId, LocalDate basisDate) {
        Instant now = clock.instant();
        CompanySettings company = settings(organizationId);
        long watermark = db.queryForObject("SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?", Long.class, organizationId);

        List<ValidOrder> orders = new ArrayList<>();
        List<SourceOrder> sources = new ArrayList<>();
        int[] future = {0};
        db.query("SELECT o.id, o.ordered_at, o.ordered_at_estimated " + VALID_ORDERS + " AND o.customer_id = ? ORDER BY o.ordered_at, o.id",
                rs -> {
                    Instant paidAt = rs.getTimestamp("ordered_at").toInstant();
                    if (paidAt.isAfter(now)) {
                        future[0]++;
                        return;
                    }
                    LocalDate date = paidAt.atZone(company.zone()).toLocalDate();
                    orders.add(new ValidOrder(rs.getLong("id"), paidAt, date));
                    if (!date.isAfter(basisDate)) sources.add(new SourceOrder(rs.getLong("id"), date, rs.getBoolean("ordered_at_estimated")));
                }, organizationId, customerId);

        StoreCycles cycles = new StoreCycles(organizationId, company, now, watermark);
        Result result = LifecycleCalculator.classify(orders, basisDate, company.settings(), cycles::at);
        boolean contactOnly = result.stage() == LifecycleModel.Stage.SIGNED_UP_ONLY && onlyContactRecords(organizationId, customerId);
        return new State(customerId, result, contactOnly, sources, future[0], watermark, now);
    }

    /**
     * 정정 실행: 그 날짜의 상점 주기를 지금 원천으로 다시 계산해 새 revision 행으로 넣고 활성 행을 바꾼다(옛 행은 남김, 부록 B-8 "과거 날짜 정정 실행").
     * 같은 날짜·같은 revision이 이미 있으면(재개) 그대로 둔다. 호출하는 쪽 트랜잭션 안에서 부른다.
     */
    public void correctStoreCycle(long organizationId, LocalDate date, int revision, long jobRunId) {
        Instant now = clock.instant();
        CompanySettings company = settings(organizationId);
        long watermark = db.queryForObject("SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?", Long.class, organizationId);
        Map<Long, TreeSet<LocalDate>> dates = new HashMap<>();
        db.query("SELECT o.customer_id, o.ordered_at " + VALID_ORDERS + " AND o.ordered_at <= ?", rs -> {
            dates.computeIfAbsent(rs.getLong("customer_id"), id -> new TreeSet<>()).add(rs.getTimestamp("ordered_at").toInstant().atZone(company.zone()).toLocalDate());
        }, organizationId, Timestamp.from(now));
        StoreCycle computed = StoreCycleCalculator.calculate(date, List.copyOf(dates.values().stream()
                .map(set -> (List<LocalDate>) new ArrayList<>(set)).toList()), company.settings().defaultStoreCycleDays());
        int inserted = db.update("""
                INSERT INTO crm_store_cycle_daily(organization_id, cycle_date, revision, cycle_days, raw_mean_days, source, interval_count, customer_count,
                    window_start, window_end, as_of_at, input_watermark, settings_version_id, calc_version, job_run_id, is_active)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE) ON CONFLICT (organization_id, cycle_date, revision) DO NOTHING""",
                organizationId, date, revision, computed.cycleDays(), computed.rawMeanDays(), computed.source().name(), computed.intervalCount(),
                computed.customerCount(), date.minusDays(StoreCycleCalculator.WINDOW_DAYS), date.minusDays(1), Timestamp.from(now), watermark,
                company.settings().version(), LifecycleModel.CALC_VERSION, jobRunId);
        if (inserted == 1) {
            db.update("UPDATE crm_store_cycle_daily SET is_active = FALSE WHERE organization_id = ? AND cycle_date = ? AND is_active", organizationId, date);
            db.update("UPDATE crm_store_cycle_daily SET is_active = TRUE WHERE organization_id = ? AND cycle_date = ? AND revision = ?",
                    organizationId, date, revision);
        }
    }

    private boolean onlyContactRecords(long organizationId, long customerId) {
        List<String> kinds = db.queryForList("""
                SELECT r.record_kind FROM source_customer_records r
                JOIN LATERAL (SELECT l.customer_id FROM identity_links l
                              WHERE l.organization_id = r.organization_id AND l.record_id = r.id ORDER BY l.id DESC LIMIT 1) current_link ON TRUE
                WHERE r.organization_id = ? AND current_link.customer_id = ?""", String.class, organizationId, customerId);
        return !kinds.isEmpty() && kinds.stream().allMatch("CONTACT"::equals);
    }

    /** 일별 상점 주기: 활성 행이 있으면 그 행, 없으면 원천으로 계산해 revision 0으로 저장(동시에 넣으면 먼저 들어간 행을 씀). */
    private final class StoreCycles {
        private final long organizationId;
        private final CompanySettings company;
        private final Instant now;
        private final long watermark;
        private final Map<LocalDate, StoreCycle> loaded = new HashMap<>();
        private Map<Long, TreeSet<LocalDate>> purchaseDates;

        StoreCycles(long organizationId, CompanySettings company, Instant now, long watermark) {
            this.organizationId = organizationId;
            this.company = company;
            this.now = now;
            this.watermark = watermark;
        }

        StoreCycle at(LocalDate date) {
            return loaded.computeIfAbsent(date, d -> active(d).orElseGet(() -> {
                StoreCycle computed = StoreCycleCalculator.calculate(d, List.copyOf(purchaseDates().values().stream()
                        .map(set -> (List<LocalDate>) new ArrayList<>(set)).toList()), company.settings().defaultStoreCycleDays());
                db.update("""
                        INSERT INTO crm_store_cycle_daily(organization_id, cycle_date, revision, cycle_days, raw_mean_days, source,
                            interval_count, customer_count, window_start, window_end, as_of_at, input_watermark, settings_version_id, calc_version)
                        VALUES (?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""",
                        organizationId, d, computed.cycleDays(), computed.rawMeanDays(), computed.source().name(), computed.intervalCount(),
                        computed.customerCount(), d.minusDays(StoreCycleCalculator.WINDOW_DAYS), d.minusDays(1), Timestamp.from(now), watermark,
                        company.settings().version(), LifecycleModel.CALC_VERSION);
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
            if (purchaseDates == null) {
                purchaseDates = new HashMap<>();
                db.query("SELECT o.customer_id, o.ordered_at " + VALID_ORDERS + " AND o.ordered_at <= ?", rs -> {
                    LocalDate date = rs.getTimestamp("ordered_at").toInstant().atZone(company.zone()).toLocalDate();
                    purchaseDates.computeIfAbsent(rs.getLong("customer_id"), id -> new TreeSet<>()).add(date);
                }, organizationId, Timestamp.from(now));
            }
            return purchaseDates;
        }
    }
}
