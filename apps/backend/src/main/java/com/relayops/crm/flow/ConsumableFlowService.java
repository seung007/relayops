package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.recovery.RecoveryMessages;
import com.relayops.crm.risk.CustomerRiskService;
import com.relayops.crm.risk.RiskModel;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.crm.state.CustomerStateService;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 소모품 재구매 흐름 CONSUMABLE_REORDER_V1(부록 B-6, B-8 "소모품 재구매 흐름 첫 구현"). 평가 시각을 인자로 받아 같은 입력이면 같은 결과를 낸다.
 * 진입·배정·일정은 진입 때 고정하고, 단계 발송은 FAKE 채널만 쓴다. 같은 고객 평가는 고객 게이트 잠금으로 직렬화한다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class ConsumableFlowService {
    public static final String FLOW = "CONSUMABLE_REORDER_V1";
    static final Duration STEP_VALIDITY = Duration.ofHours(48);
    static final Duration AD_CAP_WINDOW = Duration.ofHours(168);
    static final int AD_CAP = 2;
    private static final int CUSTOMER_GATE_LOCK = 0x5241_0101;
    private static final List<String> TERMINAL = List.of("ACCEPTED", "SKIPPED", "EXPIRED");

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final CustomerRiskService risks;
    private final RecoveryMessages consents;

    public ConsumableFlowService(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, CustomerRiskService risks,
                                 RecoveryMessages consents) {
        this.db = db;
        this.transaction = transaction;
        this.states = states;
        this.risks = risks;
        this.consents = consents;
    }

    record Line(long lineId, long orderId, long productId, Instant orderedAt) {}

    record Flow(boolean enabled, Instant activatedAt, int controlPercent, boolean emergencyPaused) {}

    public record Evaluation(String flowStatus, List<Long> enrolled, int missed, List<String> skippedReasons, List<Map<String, Object>> enrollments) {}

    /**
     * 새 진입을 고르는 입력 경계(부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정). 하루 실행은 실행 행의 기준일·as_of_at·input_watermark(JOB_RUN),
     * 고객 한 명 평가는 평가 시작 때 읽은 지금 시각·주문 ID 최댓값(EVALUATION). 진행 중 진입의 중단·발송 판단에는 쓰지 않는다.
     */
    public record Selection(String source, Long jobRunId, LocalDate basisDate, Instant asOf, long orderIdWatermark) {}

    static Instant step1(LocalDate basePurchase, int cycleDays, ZoneId zone) {
        return basePurchase.plusDays(cycleDays - 3L).atTime(LocalTime.of(10, 0)).atZone(zone).toInstant();
    }

    static Instant step2(Instant step1, ZoneId zone) {
        return step1.atZone(zone).plusDays(3).toInstant();
    }

    static int bucket(long organizationId, long customerId, long productId, long lineId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((organizationId + ":" + FLOW + ":" + customerId + ":" + productId + ":" + lineId)
                    .getBytes(StandardCharsets.UTF_8));
            return (int) Long.remainderUnsigned(ByteBuffer.wrap(digest, 0, 8).getLong(), 100);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    Optional<Flow> flow(long organizationId) {
        return db.query("SELECT enabled, activated_at, control_percent, emergency_paused FROM crm_flows WHERE organization_id = ? AND flow_key = ?",
                (rs, n) -> new Flow(rs.getBoolean("enabled"), rs.getTimestamp("activated_at") == null ? null : rs.getTimestamp("activated_at").toInstant(),
                        rs.getInt("control_percent"), rs.getBoolean("emergency_paused")), organizationId, FLOW).stream().findFirst();
    }

    /** 유효 구매 품목(결제 성공, 취소·결제 환불·반품 환불 제외, 품목 ACTIVE, 상품 연결). (ordered_at, order_id, line_id) 순. */
    List<Line> validLines(long organizationId, long customerId, Instant until) {
        return validLines(organizationId, customerId, until, Long.MAX_VALUE);
    }

    /**
     * 주문 경계 안의 유효 품목. 취소·결제 환불·반품 환불은 원장의 지금 값이라 경계 시점으로 되돌리지 않는다(이미 알려진 취소·환불은 빠짐).
     */
    List<Line> validLines(long organizationId, long customerId, Instant until, long orderIdWatermark) {
        return db.query("""
                SELECT oi.id AS line_id, o.id AS order_id, oi.product_id, o.ordered_at
                FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
                LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                WHERE o.organization_id = ? AND o.customer_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID'
                  AND r.refunded_at IS NULL AND oi.status = 'ACTIVE' AND oi.product_id IS NOT NULL AND o.ordered_at <= ? AND o.id <= ?
                ORDER BY o.ordered_at, o.id, oi.id""", (rs, n) -> new Line(rs.getLong("line_id"), rs.getLong("order_id"), rs.getLong("product_id"),
                rs.getTimestamp("ordered_at").toInstant()), organizationId, customerId, Timestamp.from(until), orderIdWatermark);
    }

    record Cycle(int version, boolean enabled, int days) {}

    Optional<Cycle> cycle(long organizationId, long productId) {
        return db.query("""
                SELECT version, enabled, cycle_days FROM crm_product_cycles WHERE organization_id = ? AND product_id = ? ORDER BY version DESC LIMIT 1""",
                (rs, n) -> new Cycle(rs.getInt("version"), rs.getBoolean("enabled"), rs.getInt("cycle_days")), organizationId, productId)
                .stream().findFirst();
    }

    /** 회복 처리 중: 회복 자동 단계가 끝나지 않았거나(대기·준비이며 메시지가 끝나지 않음) 진행 중인 회복 확인 작업이 있음(2부 2장). */
    boolean recovering(long organizationId, long customerId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM crm_recovery_entries WHERE organization_id = ? AND customer_id = ?
                                 AND (auto_step_status = 'WAITING'
                                      OR (auto_step_status = 'READY' AND message_status IN ('WAITING_READY', 'CHANNEL_NOT_ENABLED', 'SCHEDULED', 'FAILED'))))
                    OR EXISTS (SELECT 1 FROM crm_tasks WHERE organization_id = ? AND customer_id = ? AND kind = 'RECOVERY_CHECK'
                                 AND status IN ('OPEN', 'IN_PROGRESS'))""", Boolean.class, organizationId, customerId, organizationId, customerId));
    }

    boolean caution(long organizationId, long customerId) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT automation_excluded FROM customers WHERE organization_id = ? AND id = ?", Boolean.class,
                organizationId, customerId));
    }

    public Evaluation evaluate(long organizationId, long customerId, Instant now) {
        return evaluate(organizationId, customerId, now, null);
    }

    /**
     * selection: 하루 실행이면 실행 행의 입력 경계, null이면 고객 한 명 평가로 보고 평가 시작 때 지금 시각·주문 ID 최댓값을 한 번 읽어 고정한다.
     * now는 진행 중 진입의 중단·발송 판단과 진입 행의 기록 시각에 쓰는 실제 지금 시각.
     */
    public Evaluation evaluate(long organizationId, long customerId, Instant now, Selection selection) {
        return transaction.execute(status -> {
            db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
            ZoneId zone = states.settings(organizationId).zone();
            Optional<Flow> flow = flow(organizationId);
            List<Long> enrolled = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            int missed = 0;
            Selection input = selection != null ? selection : new Selection("EVALUATION", null, LocalDate.ofInstant(now, zone), now, maxOrderId(organizationId));
            List<Line> selectable = validLines(organizationId, customerId, input.asOf(), input.orderIdWatermark());
            List<Line> lines = validLines(organizationId, customerId, now);

            if (flow.isPresent() && flow.get().enabled()) {
                Map<Long, Line> latestByProduct = new LinkedHashMap<>();
                for (Line line : selectable) latestByProduct.put(line.productId(), line);
                record Candidate(Line base, Cycle cycle, Instant step1) {}
                List<Candidate> due = new ArrayList<>();
                for (Line base : latestByProduct.values()) {
                    Optional<Cycle> cycle = cycle(organizationId, base.productId());
                    if (cycle.isEmpty() || !cycle.get().enabled()) continue;
                    LocalDate baseDate = LocalDate.ofInstant(base.orderedAt(), zone);
                    Instant step1 = step1(baseDate, cycle.get().days(), zone);
                    if (step1.isBefore(flow.get().activatedAt()) || input.asOf().isBefore(step1) || exists(organizationId, customerId, base)) continue;
                    if (!input.asOf().isBefore(step1.plus(STEP_VALIDITY))) {
                        missed++;
                        continue;
                    }
                    due.add(new Candidate(base, cycle.get(), step1));
                }
                due.sort(Comparator.comparing(Candidate::step1).thenComparing(c -> c.base().productId()));
                boolean hasActive = Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM crm_flow_enrollments WHERE organization_id = ? AND customer_id = ? AND status IN ('ACTIVE', 'PAUSED'))""",
                        Boolean.class, organizationId, customerId));
                if (!due.isEmpty()) {
                    if (hasActive) skipped.add("CUSTOMER_HAS_ACTIVE_PROMOTION");
                    else if (!"GRANTED".equals(consents.consent(organizationId, customerId))) skipped.add("CONSENT_NOT_GRANTED");
                    else if (caution(organizationId, customerId)) skipped.add("CAUTION_FLAG");
                    else if (recovering(organizationId, customerId)) skipped.add("RECOVERY_IN_PROGRESS");
                    else {
                        Candidate chosen = due.get(0);
                        LocalDate baseDate = LocalDate.ofInstant(chosen.base().orderedAt(), zone);
                        Instant step2 = step2(chosen.step1(), zone);
                        int bucket = bucket(organizationId, customerId, chosen.base().productId(), chosen.base().lineId());
                        String group = bucket < flow.get().controlPercent() ? "CONTROL" : "TREATMENT";
                        // 선정 근거(부록 B-8 "흐름 진입 선정 근거 기록"): 그때 쓴 입력과 통과한 조건. 진입 때 한 번 쓰고 고치지 않는다.
                        Map<String, Object> chosenView = new LinkedHashMap<>();
                        chosenView.put("productId", chosen.base().productId());
                        chosenView.put("orderId", chosen.base().orderId());
                        chosenView.put("lineId", chosen.base().lineId());
                        chosenView.put("purchaseDate", baseDate.toString());
                        chosenView.put("productCycleVersion", chosen.cycle().version());
                        chosenView.put("cycleDays", chosen.cycle().days());
                        chosenView.put("step1At", chosen.step1().toString());
                        chosenView.put("bucket", bucket);
                        List<Map<String, Object>> dueView = new ArrayList<>();
                        for (Candidate candidate : due) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("productId", candidate.base().productId());
                            row.put("lineId", candidate.base().lineId());
                            row.put("productCycleVersion", candidate.cycle().version());
                            row.put("step1At", candidate.step1().toString());
                            dueView.add(row);
                        }
                        Map<String, Object> snapshot = inputSnapshot(organizationId, input, zone, selectable.size(), flow.get());
                        snapshot.put("chosen", chosenView);
                        snapshot.put("dueCandidates", dueView);
                        List<String> reasons = new ArrayList<>(List.of("STEP1_DUE_WITHIN_48H", "NO_ACTIVE_PROMOTION", "CONSENT_GRANTED", "NO_CAUTION_FLAG",
                                "NOT_IN_RECOVERY", "EARLIEST_DUE_PRODUCT"));
                        if (due.size() > 1) reasons.add("OTHER_PRODUCTS_WAIT_FOR_CUSTOMER_SLOT");
                        enrolled.add(db.queryForObject("""
                                INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id,
                                    base_purchase_date, product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at,
                                    input_snapshot, decision_reasons)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb) RETURNING id""", Long.class,
                                organizationId, FLOW, customerId, chosen.base().productId(), chosen.base().orderId(), chosen.base().lineId(), baseDate,
                                chosen.cycle().version(), chosen.cycle().days(), Timestamp.from(chosen.step1()), Timestamp.from(step2),
                                Timestamp.from(step2.atZone(zone).plusDays(5).toInstant()), group, Timestamp.from(now), json(snapshot), json(reasons)));
                        if (due.size() > 1) skipped.add("OTHER_PRODUCTS_WAIT_FOR_CUSTOMER_SLOT");
                    }
                }
            } else {
                skipped.add(flow.isEmpty() ? "FLOW_NOT_CONFIGURED" : "FLOW_DISABLED");
            }

            for (Map<String, Object> enrollment : db.queryForList("""
                    SELECT * FROM crm_flow_enrollments WHERE organization_id = ? AND customer_id = ? AND status = 'ACTIVE' ORDER BY id""",
                    organizationId, customerId)) {
                advance(organizationId, customerId, enrollment, lines, flow.orElse(null), zone, now);
            }
            List<Map<String, Object>> views = db.queryForList("""
                    SELECT id, product_id, experiment_group, status, stop_reason, step1_at, step2_at, measure_end_at
                    FROM crm_flow_enrollments WHERE organization_id = ? AND customer_id = ? ORDER BY id""", organizationId, customerId);
            return new Evaluation(flow.map(f -> f.enabled() ? "ENABLED" : "DISABLED").orElse("NOT_CONFIGURED"), enrolled, missed, skipped, views);
        });
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 선정 기준 시각·입력 경계·진입을 허용한 정기 상태 실행. 상태 실행은 회사·작업 키·기준일·SCHEDULED·revision 0으로 하나뿐이라 번호만 적는다
     * (새 칸·외래 키 없음). 기준일은 선정 입력의 기준일(하루 실행이면 실행 행의 기준일). 성공한 정기 실행이 없으면(서비스를 직접 부른 시험) null.
     */
    private Map<String, Object> inputSnapshot(long organizationId, Selection input, ZoneId zone, int validLines, Flow flow) {
        LocalDate basis = input.basisDate();
        Map<String, Object> gate = db.query("""
                SELECT id, finished_at FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED' AND revision = 0
                  AND status = 'SUCCEEDED'""", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("jobRunId", rs.getLong("id"));
            row.put("basisDate", basis.toString());
            row.put("finishedAt", rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant().toString());
            return row;
        }, organizationId, CustomerStateDailyRun.KEY, java.sql.Date.valueOf(basis)).stream().findFirst().orElse(null);
        Map<String, Object> flowView = new LinkedHashMap<>();
        flowView.put("activatedAt", flow.activatedAt() == null ? null : flow.activatedAt().toString());
        flowView.put("controlPercent", flow.controlPercent());
        Map<String, Object> boundary = new LinkedHashMap<>();
        boundary.put("source", input.source());
        boundary.put("asOfAt", input.asOf().toString());
        boundary.put("orderIdWatermark", input.orderIdWatermark());
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("evaluatedAt", input.asOf().toString());
        snapshot.put("basisDate", basis.toString());
        snapshot.put("timezone", zone.getId());
        snapshot.put("stateGate", gate);
        snapshot.put("flowJobRunId", input.jobRunId());
        snapshot.put("inputBoundary", boundary);
        // 참고값: 진입 행을 쓰는 순간의 주문 ID 최댓값. 선정 쿼리의 경계가 아니다.
        snapshot.put("maxOrderIdAtWrite", maxOrderId(organizationId));
        snapshot.put("validLineCount", validLines);
        snapshot.put("flow", flowView);
        return snapshot;
    }

    long maxOrderId(long organizationId) {
        return db.queryForObject("SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?", Long.class, organizationId);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean exists(long organizationId, long customerId, Line base) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM crm_flow_enrollments WHERE organization_id = ? AND flow_key = ? AND customer_id = ? AND product_id = ?
                                 AND base_line_id = ?)""", Boolean.class, organizationId, FLOW, customerId, base.productId(), base.lineId()));
    }

    private void advance(long organizationId, long customerId, Map<String, Object> e, List<Line> lines, Flow flow, ZoneId zone, Instant now) {
        long id = ((Number) e.get("id")).longValue();
        long product = ((Number) e.get("product_id")).longValue();
        long baseLine = ((Number) e.get("base_line_id")).longValue();
        Instant baseAt = lines.stream().filter(l -> l.lineId() == baseLine).map(Line::orderedAt).findFirst().orElse(null);
        boolean repurchased = baseAt != null && lines.stream().anyMatch(l -> l.productId() == product && l.lineId() != baseLine
                && (l.orderedAt().isAfter(baseAt) || (l.orderedAt().equals(baseAt) && l.lineId() > baseLine)));
        if (baseAt == null) {
            stop(organizationId, id, "RETURN");
            return;
        }
        if (repurchased) {
            stop(organizationId, id, "PURCHASE");
            return;
        }
        if (!"GRANTED".equals(consents.consent(organizationId, customerId))) {
            stop(organizationId, id, "CONSENT");
            return;
        }
        if (caution(organizationId, customerId)) {
            stop(organizationId, id, "CAUTION");
            return;
        }
        Instant step1 = ((Timestamp) e.get("step1_at")).toInstant();
        Instant step2 = ((Timestamp) e.get("step2_at")).toInstant();
        if ("TREATMENT".equals(e.get("experiment_group"))) {
            if (flow != null && flow.emergencyPaused()) return;
            if (!now.isBefore(step1)) dispatch(organizationId, customerId, id, 1, step1, zone, now);
            if (!now.isBefore(step2)) dispatch(organizationId, customerId, id, 2, step2, zone, now);
            Integer done = db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE enrollment_id = ? AND status = ANY (?)", Integer.class,
                    id, TERMINAL.toArray(new String[0]));
            if (done != null && done == 2) complete(organizationId, id);
        } else if (!now.isBefore(step2.plus(STEP_VALIDITY))) {
            complete(organizationId, id);
        }
    }

    private void stop(long organizationId, long id, String reason) {
        db.update("""
                UPDATE crm_flow_enrollments SET status = 'STOPPED', stop_reason = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND id = ? AND status = 'ACTIVE'""", reason, organizationId, id);
        db.update("""
                UPDATE crm_message_attempts SET status = 'SKIPPED', reason = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND enrollment_id = ? AND status IN ('SCHEDULED', 'FAILED')""", "ENROLLMENT_STOPPED_" + reason, organizationId, id);
    }

    private void complete(long organizationId, long id) {
        db.update("UPDATE crm_flow_enrollments SET status = 'COMPLETED', row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND id = ? AND status = 'ACTIVE'",
                organizationId, id);
    }

    /** 사과형 문구 조건(2부 2장): 발송 업무일 d의 [d−29일, d+1일) 안 확정 근거 1건 이상 또는 IN_PROGRESS·SNOOZED 상담. */
    boolean apologyVariant(long organizationId, long customerId, ZoneId zone, Instant now) {
        LocalDate d = LocalDate.ofInstant(now, zone);
        Instant from = d.minusDays(29).atStartOfDay(zone).toInstant();
        Instant until = d.plusDays(1).atStartOfDay(zone).toInstant();
        boolean evidence = risks.evidence(organizationId, customerId).stream()
                .filter(ev -> !ev.cancelled()).map(RiskModel.Evidence::experiencedAt).anyMatch(t -> !t.isBefore(from) && t.isBefore(until));
        return evidence || Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM conversations WHERE organization_id = ? AND customer_id = ? AND status IN ('IN_PROGRESS', 'SNOOZED'))""",
                Boolean.class, organizationId, customerId));
    }

    private void dispatch(long organizationId, long customerId, long enrollmentId, int step, Instant stepAt, ZoneId zone, Instant now) {
        String key = "flow:" + enrollmentId + ":" + step + ":FAKE_EMAIL";
        Instant expires = stepAt.plus(STEP_VALIDITY);
        String template = apologyVariant(organizationId, customerId, zone, now) ? "CONSUMABLE_REORDER_APOLOGY_V1" : "CONSUMABLE_REORDER_V1";
        db.update("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status,
                    scheduled_at, expires_at, purpose)
                VALUES (?, ?, ?, ?, 'FAKE_EMAIL', ?, ?, 'SCHEDULED', ?, ?, 'ADVERTISING') ON CONFLICT (organization_id, idempotency_key) DO NOTHING""",
                organizationId, customerId, enrollmentId, step, key, template, Timestamp.from(stepAt), Timestamp.from(expires));
        String current = db.queryForObject("SELECT status FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ? FOR UPDATE",
                String.class, organizationId, key);
        if (!"SCHEDULED".equals(current) && !"FAILED".equals(current)) return;
        Instant allowed = RecoveryMessages.firstAllowed(now.isAfter(stepAt) ? now : stepAt, zone);
        if (!now.isBefore(expires) || !allowed.isBefore(expires)) {
            finish(organizationId, key, "EXPIRED", "STEP_VALIDITY_PASSED", now);
            return;
        }
        Integer recent = db.queryForObject("""
                SELECT count(*) FROM crm_message_attempts WHERE organization_id = ? AND customer_id = ? AND purpose = 'ADVERTISING'
                  AND status IN ('ACCEPTED', 'UNKNOWN') AND attempted_at > ?""", Integer.class, organizationId, customerId,
                Timestamp.from(now.minus(AD_CAP_WINDOW)));
        if (recent != null && recent >= AD_CAP) {
            finish(organizationId, key, "SKIPPED", "AD_CAP", now);
            return;
        }
        if (now.isBefore(allowed)) {
            db.update("UPDATE crm_message_attempts SET scheduled_at = ?, template_key = ?, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?",
                    Timestamp.from(allowed), template, organizationId, key);
            return;
        }
        String fake = db.queryForList("SELECT outcome FROM crm_fake_channel_outcomes WHERE organization_id = ? AND customer_id = ?", String.class,
                organizationId, customerId).stream().findFirst().orElse("ACCEPTED");
        db.update("""
                UPDATE crm_message_attempts SET status = ?, reason = ?, template_key = ?, attempted_at = ?, attempts = attempts + 1,
                    rendered_preview = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                fake, "FAILED".equals(fake) ? "FAKE_CHANNEL_FAILED" : null, template, Timestamp.from(now), preview(template), organizationId, key);
    }

    static String preview(String template) {
        return "CONSUMABLE_REORDER_APOLOGY_V1".equals(template)
                ? "지난번 불편을 드려 죄송합니다. 쓰시던 상품을 다시 주문하실 때가 되어 알려 드려요."
                : "쓰시던 상품을 다시 주문하실 때가 되어 알려 드려요.";
    }

    private void finish(long organizationId, String key, String status, String reason, Instant now) {
        db.update("UPDATE crm_message_attempts SET status = ?, reason = ?, row_version = row_version + 1, updated_at = ? WHERE organization_id = ? AND idempotency_key = ?",
                status, reason, Timestamp.from(now), organizationId, key);
    }
}
