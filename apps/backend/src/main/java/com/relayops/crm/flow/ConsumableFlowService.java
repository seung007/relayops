package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.caution.CustomerCaution;
import com.relayops.crm.recovery.RecoveryMessages;
import com.relayops.crm.risk.CustomerRiskService;
import com.relayops.crm.risk.RiskModel;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.observability.CrmMeters;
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
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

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
    // FAILED는 재시도가 끝났거나 명확한 거절이라 더 보내지 않는다(재시도 대기는 SCHEDULED). UNKNOWN은 조회로 확정할 때까지 진입을 열어 둔다.
    private static final List<String> TERMINAL = List.of("ACCEPTED", "SKIPPED", "EXPIRED", "FAILED");
    /** 부록 B-9: 재시도 가능한 응답만 최대 3회, 1분·5분·15분에 ±20% 분산, Retry-After가 더 길면 그 값. */
    static final List<Duration> RETRY_DELAYS = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15));
    static final double RETRY_JITTER = 0.2;

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final CustomerRiskService risks;
    private final RecoveryMessages consents;
    private final AbExperiments experiments;
    private final FakeMessageChannel channel;
    private final int perCompanyPerMinute;

    public ConsumableFlowService(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, CustomerRiskService risks,
                                 RecoveryMessages consents, AbExperiments experiments, FakeMessageChannel channel,
                                 @org.springframework.beans.factory.annotation.Value("${relayops.crm.flow-dispatch.per-company-per-minute:60}") int perCompanyPerMinute) {
        this.db = db;
        this.channel = channel;
        this.perCompanyPerMinute = perCompanyPerMinute;
        this.experiments = experiments;
        this.transaction = transaction;
        this.states = states;
        this.risks = risks;
        this.consents = consents;
    }

    public record Line(long lineId, long orderId, long productId, Instant orderedAt) {}

    record Flow(boolean enabled, Instant activatedAt, int controlPercent, boolean emergencyPaused) {}

    public record Evaluation(String flowStatus, List<Long> enrolled, int missed, List<String> skippedReasons, List<Map<String, Object>> enrollments) {}

    /**
     * 새 진입을 고르는 입력 경계(부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정, "주문 원천 사건과 재구매 선정 입력 경계").
     * 하루 실행은 실행 행의 기준일·as_of_at·input_event_seq(JOB_RUN), 고객 한 명 평가는 평가 시작 때 읽은 지금 시각·커밋된 사건 번호(EVALUATION).
     * inputEventSeq가 null이면 V44 이전에 만든 실행 행이라 주문 ID 상한(orderIdWatermark)으로 이어 간다(숫자를 사건 번호로 다시 해석하지 않음).
     * 진행 중 진입의 중단·발송 판단에는 쓰지 않는다.
     */
    public record Selection(String source, Long jobRunId, LocalDate basisDate, Instant asOf, long orderIdWatermark, Long inputEventSeq) {}

    /** 경계 안 유효 품목과 그중 전환 기준선 사실(그 이전 이력 없음)로 고른 품목. */
    public record Selectable(List<Line> lines, Set<Long> fromBaseline) {}

    record BoundaryFlow(Flow flow, long inputSeq, boolean baseline) {}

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
        return Boolean.TRUE.equals(db.queryForObject(CustomerCaution.AUTOMATION_EXCLUDED_SQL, Boolean.class,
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
            Selection input = selection != null ? selection : new Selection("EVALUATION", null, LocalDate.ofInstant(now, zone), now, maxOrderId(organizationId),
                    committedInputSeq(organizationId));
            boolean events = input.inputEventSeq() != null;
            Selectable selectable = events ? eventLines(organizationId, customerId, input.asOf(), input.inputEventSeq())
                    : new Selectable(validLines(organizationId, customerId, input.asOf(), input.orderIdWatermark()), Set.of());
            // 경계 이하 흐름 설정(켜짐·시작 시각·대조군 비율). 주문 ID 경계 실행은 설정 이력이 없어 지금 설정을 쓴다.
            Optional<BoundaryFlow> boundaryFlow = events ? flowAt(organizationId, input.inputEventSeq()) : flow.map(f -> new BoundaryFlow(f, 0, false));
            List<Line> lines = validLines(organizationId, customerId, now);

            if (flow.isPresent() && flow.get().enabled() && (boundaryFlow.isEmpty() || !boundaryFlow.get().flow().enabled())) {
                skipped.add("FLOW_DISABLED_AT_INPUT_BOUNDARY");
            } else if (flow.isPresent() && flow.get().enabled()) {
                Flow selectionFlow = boundaryFlow.get().flow();
                Map<Long, Line> latestByProduct = new LinkedHashMap<>();
                for (Line line : selectable.lines()) latestByProduct.put(line.productId(), line);
                record Candidate(Line base, Cycle cycle, Instant step1) {}
                List<Candidate> due = new ArrayList<>();
                for (Line base : latestByProduct.values()) {
                    Optional<Cycle> cycle = events ? cycleAt(organizationId, base.productId(), input.inputEventSeq()) : cycle(organizationId, base.productId());
                    if (cycle.isEmpty() || !cycle.get().enabled()) continue;
                    LocalDate baseDate = LocalDate.ofInstant(base.orderedAt(), zone);
                    Instant step1 = step1(baseDate, cycle.get().days(), zone);
                    if (step1.isBefore(selectionFlow.activatedAt()) || input.asOf().isBefore(step1) || exists(organizationId, customerId, base)) continue;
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
                    // 최신 안전 검사: 고정 입력으로 고른 기준 품목이 지금 원장에서도 유효한지, 경계 뒤 같은 상품을 다시 샀는지(고정 입력·근거는 고치지 않음)
                    else if (lines.stream().noneMatch(l -> l.lineId() == due.get(0).base().lineId())) skipped.add("BASE_LINE_NO_LONGER_VALID");
                    else if (repurchasedSince(lines, due.get(0).base())) skipped.add("PURCHASED_AFTER_INPUT_BOUNDARY");
                    else {
                        Candidate chosen = due.get(0);
                        LocalDate baseDate = LocalDate.ofInstant(chosen.base().orderedAt(), zone);
                        Instant step2 = step2(chosen.step1(), zone);
                        int bucket = bucket(organizationId, customerId, chosen.base().productId(), chosen.base().lineId());
                        String group = bucket < selectionFlow.controlPercent() ? "CONTROL" : "TREATMENT";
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
                        if (events) chosenView.put("factsFromBaseline", selectable.fromBaseline().contains(chosen.base().lineId()));
                        List<Map<String, Object>> dueView = new ArrayList<>();
                        for (Candidate candidate : due) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("productId", candidate.base().productId());
                            row.put("lineId", candidate.base().lineId());
                            row.put("productCycleVersion", candidate.cycle().version());
                            row.put("step1At", candidate.step1().toString());
                            dueView.add(row);
                        }
                        Map<String, Object> snapshot = inputSnapshot(organizationId, input, zone, selectable.lines().size(), boundaryFlow.get());
                        snapshot.put("chosen", chosenView);
                        snapshot.put("dueCandidates", dueView);
                        List<String> reasons = new ArrayList<>(List.of("STEP1_DUE_WITHIN_48H", "NO_ACTIVE_PROMOTION", "CONSENT_GRANTED", "NO_CAUTION_FLAG",
                                "NOT_IN_RECOVERY", "EARLIEST_DUE_PRODUCT"));
                        if (due.size() > 1) reasons.add("OTHER_PRODUCTS_WAIT_FOR_CUSTOMER_SLOT");
                        // 문구는 진입 때 고정: 발송군만 진행 중 실험의 변형 또는 지금 기본 문구 판(설계서 2부 5장 "문구·혜택 A/B")
                        AbExperiments.Assignment message = "TREATMENT".equals(group) ? experiments.assign(organizationId, customerId, now) : null;
                        // 단계 수도 진입 때 고정: 마케팅 담당자가 승인한 판(흐름 조정)이 있으면 그 판, 없으면 처음 설계의 2단계(판 없음)
                        Map<String, Object> steps = db.queryForList("""
                                SELECT version, step_count FROM crm_flow_step_settings WHERE organization_id = ? AND flow_key = ? ORDER BY version DESC LIMIT 1""",
                                organizationId, FLOW).stream().findFirst().orElse(null);
                        enrolled.add(db.queryForObject("""
                                INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id,
                                    base_purchase_date, product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at,
                                    input_snapshot, decision_reasons, message_template_key, message_version, ab_experiment_id, ab_variant, ab_sample,
                                    step_count, step_setting_version)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                                organizationId, FLOW, customerId, chosen.base().productId(), chosen.base().orderId(), chosen.base().lineId(), baseDate,
                                chosen.cycle().version(), chosen.cycle().days(), Timestamp.from(chosen.step1()), Timestamp.from(step2),
                                Timestamp.from(step2.atZone(zone).plusDays(5).toInstant()), group, Timestamp.from(now), json(snapshot), json(reasons),
                                message == null ? null : message.templateKey(), message == null ? null : message.messageVersion(),
                                message == null ? null : message.experimentId(), message == null ? null : message.variant(), message != null && message.sample(),
                                steps == null ? 2 : ((Number) steps.get("step_count")).intValue(), steps == null ? null : ((Number) steps.get("version")).intValue()));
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
    private Map<String, Object> inputSnapshot(long organizationId, Selection input, ZoneId zone, int validLines, BoundaryFlow boundaryFlow) {
        Flow flow = boundaryFlow.flow();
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
        if (input.inputEventSeq() != null) {
            flowView.put("settingsInputSeq", boundaryFlow.inputSeq());
            flowView.put("settingsFromBaseline", boundaryFlow.baseline());
        }
        Map<String, Object> boundary = new LinkedHashMap<>();
        boundary.put("source", input.source());
        boundary.put("asOfAt", input.asOf().toString());
        if (input.inputEventSeq() != null) {
            Map<String, Object> cursor = db.queryForList("SELECT baseline_input_seq, baseline_at FROM crm_tenant_cursors WHERE organization_id = ?", organizationId)
                    .stream().findFirst().orElse(Map.of());
            boundary.put("kind", "EVENT_SEQ");
            boundary.put("committedInputSeq", input.inputEventSeq());
            boundary.put("baselineInputSeq", cursor.get("baseline_input_seq") == null ? 0L : ((Number) cursor.get("baseline_input_seq")).longValue());
            boundary.put("baselineAt", cursor.get("baseline_at") == null ? null : ((Timestamp) cursor.get("baseline_at")).toInstant().toString());
            // 참고값: 같은 실행 행의 주문 ID 상한. 선정 경계가 아니다.
            boundary.put("orderIdWatermarkReference", input.orderIdWatermark());
        } else {
            boundary.put("kind", "ORDER_ID");
            boundary.put("orderIdWatermark", input.orderIdWatermark());
        }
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

    /** 그 회사의 커밋된 사건 번호. 잠그지 않고 읽어 아직 커밋되지 않은 쓰기의 번호는 들어오지 않는다. */
    long committedInputSeq(long organizationId) {
        return db.queryForObject("SELECT COALESCE(max(committed_input_seq), 0) FROM crm_tenant_cursors WHERE organization_id = ?", Long.class, organizationId);
    }

    /**
     * 사건 번호 경계 이하의 원천 사건을 원천별 마지막 상태로 투영한 유효 품목(부록 B-8 "주문 원천 사건과 재구매 선정 입력 경계").
     * 원장의 지금 값을 읽지 않으므로 경계 뒤의 커밋(늦은 커밋·취소·결제 환불·반품 환불)은 들어오지 않는다. 같은 경계로 다시 부르면 같은 결과.
     */
    public Selectable eventLines(long organizationId, long customerId, Instant asOf, long inputEventSeq) {
        Set<Long> fromBaseline = new HashSet<>();
        List<Line> lines = db.query("""
                WITH mine AS (
                    SELECT DISTINCT order_id FROM crm_source_events
                    WHERE organization_id = ? AND source_type = 'ORDER' AND customer_id = ? AND input_seq <= ?),
                o AS (
                    SELECT DISTINCT ON (e.order_id) e.order_id, e.customer_id, e.payload, e.baseline FROM crm_source_events e
                    WHERE e.organization_id = ? AND e.source_type = 'ORDER' AND e.input_seq <= ? AND e.order_id IN (SELECT order_id FROM mine)
                    ORDER BY e.order_id, e.input_seq DESC),
                facts AS (
                    SELECT DISTINCT ON (e.source_type, e.source_id) e.source_type, e.source_id, e.order_id, e.payload, e.baseline FROM crm_source_events e
                    WHERE e.organization_id = ? AND e.source_type IN ('ORDER_LINE', 'PAYMENT', 'RETURN') AND e.input_seq <= ?
                      AND e.order_id IN (SELECT order_id FROM mine)
                    ORDER BY e.source_type, e.source_id, e.input_seq DESC)
                SELECT l.source_id::bigint AS line_id, o.order_id, (l.payload->>'productId')::bigint AS product_id,
                       (o.payload->>'orderedAt')::timestamptz AS ordered_at, (o.baseline OR l.baseline) AS from_baseline
                FROM o JOIN facts l ON l.source_type = 'ORDER_LINE' AND l.order_id = o.order_id
                WHERE o.customer_id = ? AND o.payload->>'status' = 'PAID' AND o.payload->>'deleted' IS NULL
                  AND l.payload->>'status' = 'ACTIVE' AND l.payload->>'deleted' IS NULL AND l.payload->>'productId' IS NOT NULL
                  AND (o.payload->>'orderedAt')::timestamptz <= ?
                  AND NOT EXISTS (SELECT 1 FROM facts p WHERE p.source_type = 'PAYMENT' AND p.order_id = o.order_id
                                    AND p.payload->>'deleted' IS NULL AND p.payload->>'status' <> 'PAID')
                  AND NOT EXISTS (SELECT 1 FROM facts r WHERE r.source_type = 'RETURN' AND r.order_id = o.order_id
                                    AND r.payload->>'deleted' IS NULL AND r.payload->>'refundedAt' IS NOT NULL)
                ORDER BY ordered_at, o.order_id, line_id""", (rs, n) -> {
            if (rs.getBoolean("from_baseline")) fromBaseline.add(rs.getLong("line_id"));
            return new Line(rs.getLong("line_id"), rs.getLong("order_id"), rs.getLong("product_id"), rs.getTimestamp("ordered_at").toInstant());
        }, organizationId, customerId, inputEventSeq, organizationId, inputEventSeq, organizationId, inputEventSeq, customerId, Timestamp.from(asOf));
        return new Selectable(lines, fromBaseline);
    }

    /** 경계 이하 마지막 흐름 설정 판. */
    Optional<BoundaryFlow> flowAt(long organizationId, long inputEventSeq) {
        return db.query("""
                SELECT enabled, activated_at, control_percent, emergency_paused, input_seq, baseline FROM crm_flow_setting_versions
                WHERE organization_id = ? AND flow_key = ? AND input_seq <= ? ORDER BY input_seq DESC LIMIT 1""",
                (rs, n) -> new BoundaryFlow(new Flow(rs.getBoolean("enabled"), rs.getTimestamp("activated_at") == null ? null
                        : rs.getTimestamp("activated_at").toInstant(), rs.getInt("control_percent"), rs.getBoolean("emergency_paused")),
                        rs.getLong("input_seq"), rs.getBoolean("baseline")), organizationId, FLOW, inputEventSeq).stream().findFirst();
    }

    /** 경계 이하에 커밋된 마지막 상품 주기 판. */
    Optional<Cycle> cycleAt(long organizationId, long productId, long inputEventSeq) {
        return db.query("""
                SELECT version, enabled, cycle_days FROM crm_product_cycles WHERE organization_id = ? AND product_id = ? AND input_seq <= ?
                ORDER BY version DESC LIMIT 1""", (rs, n) -> new Cycle(rs.getInt("version"), rs.getBoolean("enabled"), rs.getInt("cycle_days")),
                organizationId, productId, inputEventSeq).stream().findFirst();
    }

    /** 기준 품목보다 뒤에 같은 상품을 산 유효 품목이 지금 원장에 있는가(advance의 재구매 판단과 같은 순서). */
    private static boolean repurchasedSince(List<Line> lines, Line base) {
        return lines.stream().anyMatch(l -> l.productId() == base.productId() && l.lineId() != base.lineId()
                && (l.orderedAt().isAfter(base.orderedAt()) || (l.orderedAt().equals(base.orderedAt()) && l.lineId() > base.lineId())));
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
            String fixed = (String) e.get("message_template_key");
            if (!now.isBefore(step1)) dispatch(organizationId, customerId, id, 1, step1, zone, now, fixed);
            // 1단계 판으로 진입한 고객은 2단계를 보내지 않는다(측정 끝은 그대로 2단계 예정 + 5일)
            int stepCount = e.get("step_count") == null ? 2 : ((Number) e.get("step_count")).intValue();
            if (stepCount == 2 && !now.isBefore(step2)) dispatch(organizationId, customerId, id, 2, step2, zone, now, fixed);
            Integer done = db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE enrollment_id = ? AND status = ANY (?)", Integer.class,
                    id, TERMINAL.toArray(new String[0]));
            if (done != null && done >= stepCount) complete(organizationId, id);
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
                WHERE organization_id = ? AND enrollment_id = ? AND status = 'SCHEDULED'""", "ENROLLMENT_STOPPED_" + reason, organizationId, id);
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

    /** fixed: 진입 때 고정한 일반 문구(V47 이전 진입은 없음 → 처음 문구). 사과형 조건이면 사과형이 앞선다(2부 2장). */
    private void dispatch(long organizationId, long customerId, long enrollmentId, int step, Instant stepAt, ZoneId zone, Instant now, String fixed) {
        String key = "flow:" + enrollmentId + ":" + step + ":FAKE_EMAIL";
        Instant expires = stepAt.plus(STEP_VALIDITY);
        String template = apologyVariant(organizationId, customerId, zone, now) ? "CONSUMABLE_REORDER_APOLOGY_V1"
                : fixed == null ? AbExperiments.BASE_TEMPLATE : fixed;
        db.update("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status,
                    scheduled_at, expires_at, purpose)
                VALUES (?, ?, ?, ?, 'FAKE_EMAIL', ?, ?, 'SCHEDULED', ?, ?, 'ADVERTISING') ON CONFLICT (organization_id, idempotency_key) DO NOTHING""",
                organizationId, customerId, enrollmentId, step, key, template, Timestamp.from(stepAt), Timestamp.from(expires));
        Map<String, Object> current = db.queryForMap("""
                SELECT status, attempts, scheduled_at FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ? FOR UPDATE""",
                organizationId, key);
        if (!"SCHEDULED".equals(current.get("status"))) return;
        int calls = ((Number) current.get("attempts")).intValue();
        // 재시도 대기: 정한 시각 전에는 보내지 않는다(그 사이 동의·구매·기한 검사는 advance가 매번 다시 한다)
        if (calls > 0 && now.isBefore(((Timestamp) current.get("scheduled_at")).toInstant())) return;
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
        // 회사 발송 한도(부록 B-9, 기본 분당 60건): 넘으면 보내지 않고 예약으로 두어 발송 스캔이 다음에 보낸다
        if (channel.callsBetween(organizationId, now.minus(Duration.ofMinutes(1)), now) >= perCompanyPerMinute) {
            CrmMeters.dispatch("BUDGET_DEFERRED");
            return;
        }
        FakeMessageChannel.Response response = channel.send(organizationId, customerId, key, now);
        int made = calls + 1;
        switch (response.kind()) {
            case ACCEPTED -> db.update("""
                    UPDATE crm_message_attempts SET status = 'ACCEPTED', reason = NULL, template_key = ?, attempted_at = ?, attempts = ?, rendered_preview = ?,
                        provider_request_id = ?, last_response = ?, row_version = row_version + 1, updated_at = now()
                    WHERE organization_id = ? AND idempotency_key = ?""",
                    template, Timestamp.from(now), made, preview(template), response.providerRequestId(), response.code(), organizationId, key);
            // 접수했는지 모름: 다시 보내지 않고 같은 키 조회(reconcileUnknown)로만 확정한다
            case NO_RESPONSE -> db.update("""
                    UPDATE crm_message_attempts SET status = 'UNKNOWN', reason = ?, template_key = ?, attempted_at = ?, attempts = ?, rendered_preview = ?,
                        last_response = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                    response.code(), template, Timestamp.from(now), made, preview(template), response.code(), organizationId, key);
            case REJECTED -> db.update("""
                    UPDATE crm_message_attempts SET status = 'FAILED', reason = 'PROVIDER_REJECTED', template_key = ?, attempted_at = ?, attempts = ?,
                        last_response = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                    template, Timestamp.from(now), made, response.code(), organizationId, key);
            case RETRYABLE, RATE_LIMITED -> retryOrFail(organizationId, key, template, made, now, response.retryAfter(), response.code());
        }
    }

    /** 명확한 미접수·429 뒤: 재시도가 남았으면 다음 시각에 예약, 3회를 다 썼으면 FAILED. */
    private void retryOrFail(long organizationId, String key, String template, int made, Instant now, Duration retryAfter, String code) {
        if (made > RETRY_DELAYS.size()) {
            CrmMeters.dispatch("RETRY_EXHAUSTED");
            db.update("""
                    UPDATE crm_message_attempts SET status = 'FAILED', reason = 'RETRY_EXHAUSTED', template_key = ?, attempted_at = ?, attempts = ?,
                        last_response = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                    template, Timestamp.from(now), made, code, organizationId, key);
            return;
        }
        db.update("""
                UPDATE crm_message_attempts SET status = 'SCHEDULED', reason = NULL, template_key = ?, attempted_at = ?, attempts = ?, scheduled_at = ?,
                    last_response = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                template, Timestamp.from(now), made, Timestamp.from(nextRetry(key, made, now, retryAfter)), code, organizationId, key);
        CrmMeters.dispatch("RETRY_SCHEDULED");
    }

    /**
     * retry번째 재시도 시각(1부터). 분산은 키·차례로 정한 값이라 다시 계산해도 같다(시험·대사에서 재현 가능).
     * Retry-After가 분산한 지연보다 길면 Retry-After를 따른다.
     */
    static Instant nextRetry(String key, int retry, Instant now, Duration retryAfter) {
        Duration base = RETRY_DELAYS.get(retry - 1);
        double unit;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((key + ":retry:" + retry).getBytes(StandardCharsets.UTF_8));
            unit = (ByteBuffer.wrap(digest, 0, 8).getLong() >>> 11) / (double) (1L << 53);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Duration delay = Duration.ofMillis(Math.round(base.toMillis() * (1 - RETRY_JITTER + 2 * RETRY_JITTER * unit)));
        if (retryAfter != null && retryAfter.compareTo(delay) > 0) delay = retryAfter;
        return now.plus(delay);
    }

    /**
     * 결과 미상(UNKNOWN) 대사(부록 B-9 6번): 같은 키로 FAKE 대행사에 조회해 접수했으면 ACCEPTED, 접수하지 않았음이 확인되면 명확한 미접수로 보고
     * 재시도 규칙을 따른다. 조회 없이 다시 보내거나 성공으로 바꾸지 않는다. 고객 게이트를 잡고 한 건씩 처리한다.
     */
    public int reconcileUnknown(long organizationId, Instant now, int limit) {
        List<Map<String, Object>> unknown = db.queryForList("""
                SELECT customer_id, idempotency_key FROM crm_message_attempts
                WHERE organization_id = ? AND status = 'UNKNOWN' AND enrollment_id IS NOT NULL ORDER BY attempted_at, id LIMIT ?""", organizationId, limit);
        int done = 0;
        for (Map<String, Object> row : unknown) {
            long customerId = ((Number) row.get("customer_id")).longValue();
            String key = (String) row.get("idempotency_key");
            Boolean changed = transaction.execute(status -> {
                db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
                Map<String, Object> current = db.queryForMap("SELECT status, attempts, template_key FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ? FOR UPDATE",
                        organizationId, key);
                if (!"UNKNOWN".equals(current.get("status"))) return false;
                Optional<String> accepted = channel.lookup(organizationId, key);
                if (accepted.isPresent()) {
                    db.update("""
                            UPDATE crm_message_attempts SET status = 'ACCEPTED', reason = NULL, provider_request_id = ?, last_response = 'RECONCILED_ACCEPTED',
                                row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""", accepted.get(), organizationId, key);
                    CrmMeters.dispatch("RECONCILED_ACCEPTED");
                } else {
                    retryOrFail(organizationId, key, (String) current.get("template_key"), ((Number) current.get("attempts")).intValue(), now, null,
                            "RECONCILED_NOT_ACCEPTED");
                }
                return true;
            });
            if (Boolean.TRUE.equals(changed)) done++;
        }
        return done;
    }

    /**
     * 발송 스캔(부록 B-9 "발송 스캔은 1초마다 최대 100건"): 예약 시각이 된 흐름 메시지의 진입을 하나씩 다시 진행한다. 진입마다 고객 게이트를 잡고
     * 동의·구매·주의·긴급 멈춤·기한·상한을 지금 다시 검사한 뒤에만 보낸다(advance와 같은 길). worker/workers로 진입을 나눠 여러 일꾼이 겹치지 않게 한다.
     */
    public int dispatchDue(long organizationId, Instant now, int limit, int worker, int workers) {
        List<Map<String, Object>> due = db.queryForList("""
                SELECT enrollment_id, customer_id FROM crm_message_attempts
                WHERE organization_id = ? AND status = 'SCHEDULED' AND scheduled_at <= ? AND enrollment_id IS NOT NULL AND enrollment_id % ? = ?
                GROUP BY enrollment_id, customer_id ORDER BY min(scheduled_at), enrollment_id LIMIT ?""",
                organizationId, Timestamp.from(now), workers, worker, limit);
        for (Map<String, Object> row : due) {
            advanceEnrollment(organizationId, ((Number) row.get("customer_id")).longValue(), ((Number) row.get("enrollment_id")).longValue(), now);
        }
        return due.size();
    }

    /** 진입 하나를 지금 시각으로 다시 진행(새 진입을 고르지 않는다). */
    public void advanceEnrollment(long organizationId, long customerId, long enrollmentId, Instant now) {
        transaction.executeWithoutResult(status -> {
            db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
            ZoneId zone = states.settings(organizationId).zone();
            for (Map<String, Object> enrollment : db.queryForList("""
                    SELECT * FROM crm_flow_enrollments WHERE organization_id = ? AND customer_id = ? AND id = ? AND status = 'ACTIVE'""",
                    organizationId, customerId, enrollmentId)) {
                advance(organizationId, customerId, enrollment, validLines(organizationId, customerId, now), flow(organizationId).orElse(null), zone, now);
            }
        });
    }

    static String preview(String template) {
        return "CONSUMABLE_REORDER_APOLOGY_V1".equals(template)
                ? "지난번 불편을 드려 죄송합니다. 쓰시던 상품을 다시 주문하실 때가 되어 알려 드려요."
                : AbExperiments.TEMPLATES.getOrDefault(template, AbExperiments.TEMPLATES.get(AbExperiments.BASE_TEMPLATE));
    }

    private void finish(long organizationId, String key, String status, String reason, Instant now) {
        CrmMeters.dispatch(reason);
        db.update("UPDATE crm_message_attempts SET status = ?, reason = ?, row_version = row_version + 1, updated_at = ? WHERE organization_id = ? AND idempotency_key = ?",
                status, reason, Timestamp.from(now), organizationId, key);
    }
}
