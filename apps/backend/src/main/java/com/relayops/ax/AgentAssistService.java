package com.relayops.ax;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 상담사 화면의 AI 상담 보조 영역 (ADR-047, FR-104·FR-105).
 *
 * <p>사람에게 넘어간 Case에서 최신 분석 결과를 상담사가 판단에 쓸 순서로 묶는다. 불확실한 지점은 AI가 추정하지 않고
 * Java가 원장에서 확인하지 못한 값만 적는다. 이 결과는 콘솔 상세에만 붙이고 고객 API에는 싣지 않는다(DOMAIN 5-1).
 */
@Service
public class AgentAssistService {
    // AI가 직접 안내한 경로는 상담 보조 대상이 아니다
    private static final Set<String> ASSIST_DISPOSITIONS = Set.of("HANDOFF", "APPROVAL", "FAILURE");

    public record Assist(long analysisRunId, Instant analyzedAt, String route, String disposition,
                         String reasonCode, String failureStage, String csType, String csTypeName,
                         List<EvidenceItem> evidence, OrderFacts orderFacts,
                         List<PendingTransaction> pendingTransactions, List<Uncertainty> uncertainties,
                         String summary, String recommendedAction,
                         List<AgentReferenceKnowledge.Group> referenceKnowledge,
                         String draftResponse, String draftUnavailableReason) {}

    public record EvidenceItem(long policyId, String policyCode, String title, long policyVersionId, int version,
                               String sourceRef, String excerpt, boolean currentlyValid) {}

    public record OrderFacts(long orderId, String orderNumber, String orderStatus, long amount, String paymentStatus,
                             String fulfillmentStatus, LocalDate expectedShipDate, String carrier,
                             String trackingNumber, Instant shippedAt) {}

    public record PendingTransaction(String operation, long approvalId, String orderNumber, long amount,
                                     String requiredAuthority, String approvalStatus, String taskStatus,
                                     Instant expiresAt, List<StateChange> changes) {}

    public record StateChange(String target, String from, String to) {}

    public record Uncertainty(String code, String detail) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final CsRouteMap routeMap;
    private final CsGuidanceBranch guidance;
    private final AgentReferenceKnowledge knowledge;

    public AgentAssistService(JdbcTemplate db, ObjectMapper json, CsRouteMap routeMap,
                              CsGuidanceBranch guidance, AgentReferenceKnowledge knowledge) {
        this.db = db;
        this.json = json;
        this.routeMap = routeMap;
        this.guidance = guidance;
        this.knowledge = knowledge;
    }

    /** @return 사람에게 넘어간 분석이 없으면 null */
    @Transactional(readOnly = true)
    public Assist latest(long organizationId, long conversationId) {
        List<Map<String, Object>> runs = db.queryForList("""
                SELECT * FROM ax_analysis_runs
                WHERE organization_id=? AND conversation_id=? AND route IS NOT NULL
                  AND disposition <> 'STALE_DISCARDED'
                ORDER BY id DESC LIMIT 1
                """, organizationId, conversationId);
        if (runs.isEmpty()) return null;
        Map<String, Object> run = runs.get(0);
        String disposition = (String) run.get("disposition");
        if (!ASSIST_DISPOSITIONS.contains(disposition)) return null;

        long runId = number(run, "id");
        String route = (String) run.get("route");
        String reasonCode = (String) run.get("reason_code");
        boolean failed = "R4_FAILURE".equals(route);
        // 분석 뒤 맥락이 바뀐 이관은 옛 맥락의 초안이라 상담사에게 넣지 않는다 (CONTRACTS 4.2.2)
        boolean stale = "CONTEXT_CHANGED".equals(reasonCode);
        String csType = failed ? null : (String) run.get("cs_type");
        Long orderId = nullableNumber(run, "order_id");

        List<EvidenceItem> evidence = failed ? List.of() : evidence(organizationId, runId);
        OrderFacts order = orderId == null ? null : orderFacts(organizationId, orderId);
        List<Uncertainty> uncertainties = uncertainties(organizationId, run, failed, stale, csType, evidence, order);

        // R4에서는 AI 결과가 유효하지 않으므로 확인된 맥락과 실패 사유만 보낸다 (DOMAIN 8-3)
        String summary = failed ? null : (String) run.get("summary");
        String action = failed ? null : (String) run.get("recommended_action");
        String draft = failed || stale ? null : draft(run);
        String draftUnavailable = draft != null ? null
                : failed ? "AI 분석이 실패해 초안이 없음"
                : stale ? "분석 뒤 맥락이 바뀌어 초안을 쓰지 않음"
                : "AI가 초안을 만들지 않음";

        String csTypeName = csType == null ? null
                : routeMap.types().containsKey(csType) ? routeMap.types().get(csType).name() : null;
        return new Assist(runId, instant(run.get("created_at")), route, disposition, reasonCode,
                (String) run.get("failure_stage"), csType, csTypeName, evidence, order,
                pendingTransactions(organizationId, conversationId), uncertainties, summary, action,
                knowledge.find(csType, reasonCode), draft, draftUnavailable);
    }

    private List<EvidenceItem> evidence(long organizationId, long runId) {
        // 인용 당시 값과 함께 지금도 승인·시행 중인 원본인지 다시 대조해 보여준다
        return db.query("""
                SELECT e.policy_id, d.code, d.title, e.policy_version_id, e.policy_version, e.source_ref, e.excerpt,
                       EXISTS (
                           SELECT 1 FROM policy_versions p
                           JOIN policy_index_entries i ON i.organization_id=p.organization_id AND i.policy_version_id=p.id
                           WHERE p.organization_id=e.organization_id AND p.id=e.policy_version_id
                             AND p.policy_id=e.policy_id AND p.version=e.policy_version
                             AND p.status='APPROVED' AND p.effective_from<=CURRENT_TIMESTAMP
                             AND (p.effective_until IS NULL OR p.effective_until>CURRENT_TIMESTAMP)
                             AND i.index_version=e.index_version AND i.status='ACTIVE'
                       ) AS currently_valid
                FROM ax_analysis_evidence e
                JOIN policy_documents d ON d.id=e.policy_id AND d.organization_id=e.organization_id
                WHERE e.organization_id=? AND e.analysis_run_id=?
                ORDER BY e.policy_id, e.source_ref
                """, (rs, n) -> new EvidenceItem(rs.getLong("policy_id"), rs.getString("code"), rs.getString("title"),
                rs.getLong("policy_version_id"), rs.getInt("policy_version"), rs.getString("source_ref"),
                rs.getString("excerpt"), rs.getBoolean("currently_valid")), organizationId, runId);
    }

    private OrderFacts orderFacts(long organizationId, long orderId) {
        List<OrderFacts> found = db.query("""
                SELECT o.id, o.order_number, o.status, o.amount, p.status AS payment_status,
                       f.status AS fulfillment_status, f.expected_ship_date, f.carrier, f.tracking_number, f.shipped_at
                FROM orders o
                LEFT JOIN payments p ON p.organization_id=o.organization_id AND p.order_id=o.id
                LEFT JOIN fulfillments f ON f.organization_id=o.organization_id AND f.order_id=o.id
                WHERE o.organization_id=? AND o.id=?
                """, (rs, n) -> {
            Date shipDate = rs.getDate("expected_ship_date");
            Timestamp shippedAt = rs.getTimestamp("shipped_at");
            return new OrderFacts(rs.getLong("id"), rs.getString("order_number"), rs.getString("status"),
                    rs.getLong("amount"), rs.getString("payment_status"), rs.getString("fulfillment_status"),
                    shipDate == null ? null : shipDate.toLocalDate(), rs.getString("carrier"),
                    rs.getString("tracking_number"), shippedAt == null ? null : shippedAt.toInstant());
        }, organizationId, orderId);
        return found.isEmpty() ? null : found.get(0);
    }

    private List<PendingTransaction> pendingTransactions(long organizationId, long conversationId) {
        // 결정 대기이거나 승인됐지만 아직 실행이 끝나지 않은 취소만 "변경될" 거래다
        return db.query("""
                SELECT a.id AS approval_id, o.order_number, c.amount, a.required_authority, a.status AS approval_status,
                       t.status AS task_status, a.expires_at, o.status AS order_status,
                       p.status AS payment_status, f.status AS fulfillment_status
                FROM cancellation_claims c
                JOIN task_runs t ON t.id=c.task_id AND t.organization_id=c.organization_id
                JOIN approvals a ON a.claim_id=c.id
                JOIN orders o ON o.id=c.order_id AND o.organization_id=c.organization_id
                LEFT JOIN payments p ON p.organization_id=o.organization_id AND p.order_id=o.id
                LEFT JOIN fulfillments f ON f.organization_id=o.organization_id AND f.order_id=o.id
                WHERE c.organization_id=? AND t.conversation_id=?
                  AND (a.status='PENDING' OR (a.status='APPROVED' AND t.status NOT IN ('SUCCEEDED','CANCELED')))
                ORDER BY a.id
                """, (rs, n) -> new PendingTransaction("FULL_ORDER_CANCELLATION", rs.getLong("approval_id"),
                rs.getString("order_number"), rs.getLong("amount"), rs.getString("required_authority"),
                rs.getString("approval_status"), rs.getString("task_status"),
                rs.getTimestamp("expires_at").toInstant(),
                // 전체 취소가 성공하면 CancellationService가 바꾸는 값과 같다
                List.of(new StateChange("ORDER", rs.getString("order_status"), "CANCELED"),
                        new StateChange("PAYMENT", rs.getString("payment_status"), "REFUNDED"),
                        new StateChange("FULFILLMENT", rs.getString("fulfillment_status"), "CANCELED"))),
                organizationId, conversationId);
    }

    private List<Uncertainty> uncertainties(long organizationId, Map<String, Object> run, boolean failed, boolean stale,
                                            String csType, List<EvidenceItem> evidence, OrderFacts order) {
        List<Uncertainty> items = new ArrayList<>();
        if (failed) {
            String stage = (String) run.get("failure_stage");
            items.add(new Uncertainty("AI_ANALYSIS_FAILED",
                    "AI 분석 결과 없음" + (stage == null ? "" : " (실패 단계: " + stage + ")")));
        }
        if (stale) {
            items.add(new Uncertainty("CONTEXT_CHANGED", "분석 뒤 고객 메시지·주문·정책이 바뀜. 요약은 이전 맥락 기준"));
        }
        if (order == null) {
            items.add(new Uncertainty("ORDER_NOT_LINKED", "문의와 연결된 주문 없음"));
        }
        if (failed) return items;

        if (evidence.isEmpty()) {
            items.add(new Uncertainty("NO_POLICY_EVIDENCE", "인용한 승인·시행 중 정책 없음"));
        } else {
            long invalid = evidence.stream().filter(item -> !item.currentlyValid()).count();
            if (invalid > 0) {
                items.add(new Uncertainty("EVIDENCE_NOT_CURRENT", "인용 정책 " + invalid + "건이 현재 승인·시행 원본과 다름"));
            }
        }
        if (csType == null || CsRouteMap.UNKNOWN.equals(csType)) {
            items.add(new Uncertainty("CS_TYPE_UNKNOWN", "문의 유형 미분류"));
        }
        Object confidence = run.get("confidence");
        Double minimum = db.queryForObject(
                "SELECT min_automation_confidence FROM organization_settings WHERE organization_id=?",
                Double.class, organizationId);
        if (confidence instanceof Number value && minimum != null && value.doubleValue() < minimum) {
            items.add(new Uncertainty("LOW_CONFIDENCE",
                    String.format("AI 확신도 %.2f, 자동 처리 기준 %.2f 미만", value.doubleValue(), minimum)));
        }
        if (order != null && csType != null) {
            CsGuidanceBranch.Handoff branch = guidance.check(organizationId, csType, order.orderId());
            if (branch != null && "MISSING_CONTEXT".equals(branch.reasonCode())) {
                items.add(new Uncertainty("LEDGER_VALUE_MISSING", branch.detail()));
            }
        }
        return items;
    }

    private String draft(Map<String, Object> run) {
        try {
            JsonNode value = json.readTree(String.valueOf(run.get("raw_payload"))).path("analysis").path("draftResponse");
            return value.isTextual() && !value.textValue().isBlank() ? value.textValue().strip() : null;
        } catch (Exception exception) {
            return null; // 원장에 남은 요청 본문을 읽지 못하면 초안이 없는 것으로 본다
        }
    }

    private static Instant instant(Object value) {
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.time.OffsetDateTime offset) return offset.toInstant();
        return null;
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private static Long nullableNumber(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : ((Number) value).longValue();
    }
}
