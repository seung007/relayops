package com.relayops.crm.state;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 고객 타임라인(설계서 부록 B-8 "고객 상태 조회 첫 구현"의 타임라인 행). 원천 표에서 사건을 모아 발생 시각·종류·원천 ID 내림차순으로 준다.
 * 금액·상담 제목·원문·고객 가치는 넣지 않는다. 만족도 점수는 관계 위험 근거라 OWNER·ADMIN·MANAGER·AGENT에게만 보인다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CustomerTimelineService {
    public static final List<String> KINDS = List.of("ORDER_PLACED", "ORDER_CANCELED", "RETURN_REQUESTED", "RETURN_REFUNDED",
            "CONVERSATION_STATUS_CHANGED", "SATISFACTION_SUBMITTED", "MESSAGE_SENT", "CONVERSATION_LINKED_TO_MESSAGE",
            "RECOVERY_ENTERED", "RECOVERY_BASIS_EXTENDED", "RECOVERY_TASK_CREATED", "RECOVERY_TASK_CLOSED", "COMPENSATION_REQUESTED",
            "COMPENSATION_DECIDED", "RECOVERY_CONFIRMED", "RECOVERY_WINDOW_CLOSED", "CAUTION_FLAG_SET", "CAUTION_FLAG_REVIEWED", "CAUTION_FLAG_RELEASED");
    /** 주의 표시 이력은 상담을 다루는 역할에게만(부록 B-3). 마케팅 담당자 응답에서는 뺀다. */
    static final Set<String> CAUTION_ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");
    /** 업무 금액(보상 요청 금액)을 보는 역할(3부 1장 "업무 금액"). 마케팅 담당자는 주문만 보므로 보상 금액을 빼고 준다. */
    static final Set<String> AMOUNT_ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");
    static final Set<String> SCORE_ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");

    private static final String EVENTS = """
            SELECT 'ORDER_PLACED' AS kind, o.id AS ref_id, o.ordered_at AS occurred_at, o.id AS order_id, NULL::bigint AS conversation_id,
                   o.status AS status, (o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL) AS valid_order,
                   NULL::int AS score, NULL::text AS purpose, NULL::int AS step, NULL::text AS detail, NULL::bigint AS amount
            FROM orders o
            LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
            LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
            WHERE o.organization_id = :org AND o.customer_id = :customer
            UNION ALL
            SELECT 'ORDER_CANCELED', o.id, o.canceled_at, o.id, NULL, o.status, NULL, NULL, NULL, NULL, NULL, NULL
            FROM orders o WHERE o.organization_id = :org AND o.customer_id = :customer AND o.canceled_at IS NOT NULL
            UNION ALL
            SELECT 'RETURN_REQUESTED', r.order_id, r.requested_at, r.order_id, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
            FROM order_returns r JOIN orders o ON o.id = r.order_id AND o.organization_id = r.organization_id
            WHERE o.organization_id = :org AND o.customer_id = :customer
            UNION ALL
            SELECT 'RETURN_REFUNDED', r.order_id, r.refunded_at, r.order_id, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
            FROM order_returns r JOIN orders o ON o.id = r.order_id AND o.organization_id = r.organization_id
            WHERE o.organization_id = :org AND o.customer_id = :customer AND r.refunded_at IS NOT NULL
            UNION ALL
            SELECT 'CONVERSATION_STATUS_CHANGED', h.id, h.created_at, NULL, h.conversation_id, h.to_status, NULL, NULL, NULL, NULL, NULL, NULL
            FROM conversation_status_history h JOIN conversations c ON c.id = h.conversation_id AND c.organization_id = h.organization_id
            WHERE c.organization_id = :org AND c.customer_id = :customer
            UNION ALL
            SELECT 'SATISFACTION_SUBMITTED', s.id, s.submitted_at, NULL, s.conversation_id, NULL, NULL, s.score, NULL, NULL, NULL, NULL
            FROM customer_satisfaction_responses s WHERE s.organization_id = :org AND s.customer_id = :customer
            UNION ALL
            SELECT 'MESSAGE_SENT', m.id, m.attempted_at, NULL, NULL, m.status, NULL, NULL, m.purpose, m.step, NULL, NULL
            FROM crm_message_attempts m WHERE m.organization_id = :org AND m.customer_id = :customer AND m.status IN ('ACCEPTED', 'UNKNOWN')
            UNION ALL
            SELECT 'CONVERSATION_LINKED_TO_MESSAGE', l.id, l.linked_at, NULL, l.conversation_id, l.basis, NULL, NULL, 'ADVERTISING', l.step, NULL, NULL
            FROM crm_conversation_message_links l JOIN conversations c ON c.id = l.conversation_id AND c.organization_id = l.organization_id
            WHERE c.organization_id = :org AND c.customer_id = :customer
            UNION ALL
            SELECT 'RECOVERY_ENTERED', e.id, e.entered_at, NULL, NULL, NULL, NULL, NULL, 'RECOVERY', 1, NULL, NULL
            FROM crm_recovery_entries e WHERE e.organization_id = :org AND e.customer_id = :customer
            UNION ALL
            SELECT 'RECOVERY_BASIS_EXTENDED', b.id, b.created_at, NULL, NULL, NULL, NULL, NULL, 'RECOVERY', b.revision, NULL, NULL
            FROM crm_recovery_basis_revisions b JOIN crm_recovery_entries e ON e.id = b.entry_id AND e.organization_id = b.organization_id
            WHERE e.organization_id = :org AND e.customer_id = :customer AND b.revision > 1
            UNION ALL
            SELECT 'RECOVERY_TASK_CREATED', t.id, t.created_at, NULL, NULL, t.kind, NULL, NULL, NULL, NULL, t.reason_code, NULL
            FROM crm_tasks t WHERE t.organization_id = :org AND t.customer_id = :customer
            UNION ALL
            SELECT 'RECOVERY_TASK_CLOSED', t.id, t.updated_at, NULL, NULL, t.status, NULL, NULL, NULL, NULL, t.kind, NULL
            FROM crm_tasks t WHERE t.organization_id = :org AND t.customer_id = :customer AND t.status IN ('DONE', 'CANCELLED')
            UNION ALL
            SELECT 'COMPENSATION_REQUESTED', q.id, q.created_at, NULL, NULL, 'REQUESTED', NULL, NULL, NULL, NULL, q.kind, q.amount_krw
            FROM crm_compensation_requests q WHERE q.organization_id = :org AND q.customer_id = :customer
            UNION ALL
            SELECT 'COMPENSATION_DECIDED', q.id, q.decided_at, NULL, NULL, q.status, NULL, NULL, NULL, NULL, q.kind, q.amount_krw
            FROM crm_compensation_requests q WHERE q.organization_id = :org AND q.customer_id = :customer AND q.decided_at IS NOT NULL
            UNION ALL
            SELECT 'RECOVERY_CONFIRMED', r.id, r.occurred_at, NULL, NULL, r.answer, NULL, NULL, 'RECOVERY', r.basis_revision, NULL, NULL
            FROM recovery_confirmation_events r WHERE r.organization_id = :org AND r.customer_id = :customer
            UNION ALL
            SELECT 'RECOVERY_WINDOW_CLOSED', e.id, e.entered_at + interval '37 days', NULL, NULL, NULL, NULL, NULL, 'RECOVERY', NULL, NULL, NULL
            FROM crm_recovery_entries e WHERE e.organization_id = :org AND e.customer_id = :customer AND e.entered_at + interval '37 days' <= now()
            UNION ALL
            SELECT 'CAUTION_FLAG_' || CASE ce.action WHEN 'SET' THEN 'SET' WHEN 'REVIEWED' THEN 'REVIEWED' ELSE 'RELEASED' END, ce.id, ce.occurred_at,
                   NULL, NULL, ce.action, NULL, NULL, NULL, NULL, f.reason_code, NULL
            FROM customer_caution_events ce JOIN customer_caution_flags f ON f.id = ce.flag_id AND f.organization_id = ce.organization_id
            WHERE ce.organization_id = :org AND ce.customer_id = :customer""";

    private final JdbcTemplate db;
    private final com.relayops.crm.risk.CustomerRiskService risks;

    public CustomerTimelineService(JdbcTemplate db, com.relayops.crm.risk.CustomerRiskService risks) {
        this.db = db;
        this.risks = risks;
    }

    public record Cursor(Instant occurredAt, String kind, long refId) {
        public String encode() {
            String raw = occurredAt.getEpochSecond() + ":" + occurredAt.getNano() + ":" + kind + ":" + refId;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }

        /** 잘못된 cursor는 IllegalArgumentException. */
        public static Cursor decode(String value) {
            String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split(":");
            if (parts.length != 4 || !KINDS.contains(parts[2])) throw new IllegalArgumentException("cursor");
            return new Cursor(Instant.ofEpochSecond(Long.parseLong(parts[0]), Long.parseLong(parts[1])), parts[2], Long.parseLong(parts[3]));
        }
    }

    public record Page(List<Map<String, Object>> items, String nextCursor, Instant asOfAt) {}

    public Page page(long organizationId, long customerId, String role, Set<String> kinds, Cursor after, int limit) {
        Instant asOf = Instant.now();
        List<Object> args = new ArrayList<>();
        String inner = EVENTS.replace(":org", "?").replace(":customer", "?");
        // EVENTS 안의 자리표시자 순서대로 회사·고객을 채운다(원천 SELECT마다 각 1개씩. 주의 표시 세 종류는 SELECT 하나)
        for (int i = 0; i < KINDS.size() - 2; i++) {
            args.add(organizationId);
            args.add(customerId);
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM (").append(inner).append(") t WHERE t.occurred_at IS NOT NULL AND t.kind = ANY (?)");
        args.add(kinds.stream().filter(k -> CAUTION_ROLES.contains(role) || !k.startsWith("CAUTION_")).toArray(String[]::new));
        if (after != null) {
            sql.append(" AND (t.occurred_at, t.kind, t.ref_id) < (?, ?, ?)");
            args.add(Timestamp.from(after.occurredAt()));
            args.add(after.kind());
            args.add(after.refId());
        }
        sql.append(" ORDER BY t.occurred_at DESC, t.kind DESC, t.ref_id DESC LIMIT ?");
        args.add(limit + 1);

        boolean showScore = SCORE_ROLES.contains(role);
        boolean showAmount = AMOUNT_ROLES.contains(role);
        List<Map<String, Object>> items = new ArrayList<>();
        List<Cursor> cursors = new ArrayList<>();
        db.query(sql.toString(), rs -> {
            Map<String, Object> item = new LinkedHashMap<>();
            String kind = rs.getString("kind");
            Instant occurred = rs.getTimestamp("occurred_at").toInstant();
            item.put("type", kind);
            item.put("occurredAt", occurred.toString());
            long order = rs.getLong("order_id");
            if (!rs.wasNull()) item.put("orderId", Long.toString(order));
            long conversation = rs.getLong("conversation_id");
            if (!rs.wasNull()) item.put("conversationId", Long.toString(conversation));
            String status = rs.getString("status");
            if (status != null) item.put("status", status);
            boolean valid = rs.getBoolean("valid_order");
            if (!rs.wasNull()) item.put("validOrder", valid);
            int score = rs.getInt("score");
            if (!rs.wasNull() && showScore) item.put("score", score);
            String purpose = rs.getString("purpose");
            if (purpose != null) item.put("messagePurpose", purpose); // 문구 원문·링크는 넣지 않는다
            int step = rs.getInt("step");
            if (!rs.wasNull()) item.put(kind.startsWith("RECOVERY_") ? "basisRevision" : "messageStep", step);
            String detail = rs.getString("detail");
            if (detail != null) item.put("detail", detail); // 작업 이유·종류, 보상 종류(코드)
            long amount = rs.getLong("amount");
            if (!rs.wasNull() && showAmount) item.put("amountKrw", amount);
            if (kind.startsWith("RECOVERY_") || kind.startsWith("COMPENSATION_")) item.put("recoveryRef", Long.toString(rs.getLong("ref_id")));
            if ("RECOVERY_WINDOW_CLOSED".equals(kind)) item.put("outcome", outcome(organizationId, customerId, rs.getLong("ref_id"), asOf));
            items.add(item);
            cursors.add(new Cursor(occurred, kind, rs.getLong("ref_id")));
        }, args.toArray());

        String next = null;
        if (items.size() > limit) {
            items.remove(limit);
            next = cursors.get(limit - 1).encode();
        }
        return new Page(items, next, asOf);
    }

    /** 닫힌 37일 창의 대표 결과(2부 3장 네 결과). 집계(RecoveryResults)와 같은 판정이며 경험 시각으로 비교한다. */
    private String outcome(long organizationId, long customerId, long entryId, Instant now) {
        Map<String, Object> entry = db.queryForMap("SELECT entered_at, first_confirmed_at FROM crm_recovery_entries WHERE id = ?", entryId);
        Instant entered = ((Timestamp) entry.get("entered_at")).toInstant();
        Instant confirmed = entry.get("first_confirmed_at") == null ? null : ((Timestamp) entry.get("first_confirmed_at")).toInstant();
        List<Instant> adverse = risks.evidence(organizationId, customerId).stream().filter(e -> !e.cancelled())
                .map(com.relayops.crm.risk.RiskModel.Evidence::experiencedAt).filter(t -> !t.isBefore(entered)).toList();
        return com.relayops.crm.risk.RecoveryOutcome.classify(entered, confirmed, adverse, now).name();
    }
}
