package com.relayops.ax;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * CONTRACTS 4.2.2: 분석 시작 시점의 맥락을 원장에 기록하고, 발송 직전에 현재 값과 비교한다.
 *
 * <p>스냅샷은 Java가 DB에서 직접 계산한다. 브라우저나 LLM이 보낸 값은 쓰지 않는다.
 * 읽음 처리처럼 답변 내용과 무관한 변경은 비교 대상에 넣지 않는다.
 */
@Service
public class ContextSnapshotService {

    /** 스냅샷 이후 달라진 것. 앞에 있을수록 먼저 판정한다. */
    public enum Change {
        /** Case가 종료·해결 등으로 바뀜 → 이 분석은 버린다 */
        STATUS_CHANGED(false),
        /** 사람 연결 요청·자동화 차단 → 사람이 맡고 있으므로 버린다 */
        AUTOMATION_CHANGED(false),
        /** 상담사가 먼저 공개 답변함 → 버린다 */
        HUMAN_REPLIED(false),
        /** 다른 AI 답변이 먼저 나감 → 중복이므로 버린다 */
        ALREADY_REPLIED(false),
        /** 고객 새 메시지 → 새 메시지의 분석이 따로 처리하므로 버린다 */
        NEW_CUSTOMER_MESSAGE(false),
        /** 기존 고객 메시지 수정·삭제 → 새 분석이 없으므로 사람에게 넘긴다 */
        CUSTOMER_MESSAGE_CHANGED(true),
        /** 주문·결제·출고 변경 → 사람에게 넘긴다 */
        ORDER_CHANGED(true),
        /** 적용 정책 변경 → 사람에게 넘긴다 */
        POLICY_CHANGED(true);

        private final boolean needsHuman;

        Change(boolean needsHuman) {
            this.needsHuman = needsHuman;
        }

        public boolean needsHuman() {
            return needsHuman;
        }
    }

    record Snapshot(Long lastCustomerMessageId, String customerMessagesHash, Long lastHumanPublicMessageId,
                    int aiPublicMessageCount, String conversationStatus, String automationMode,
                    boolean autoReplyBlocked, String orderHash, String policyHash) {}

    private final JdbcTemplate db;

    public ContextSnapshotService(JdbcTemplate db) {
        this.db = db;
    }

    /** 분석 시작 시점의 맥락을 저장하고 스냅샷 ID를 돌려준다. */
    public long capture(long organizationId, long conversationId, long triggerMessageId, Long orderId) {
        Snapshot now = current(organizationId, conversationId, orderId, false);
        return db.queryForObject("""
                INSERT INTO ax_context_snapshots(
                    organization_id,conversation_id,trigger_message_id,order_id,last_customer_message_id,
                    customer_messages_hash,last_human_public_message_id,ai_public_message_count,
                    conversation_status,automation_mode,auto_reply_blocked,order_hash,policy_hash
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class,
                organizationId, conversationId, triggerMessageId, orderId, now.lastCustomerMessageId(),
                now.customerMessagesHash(), now.lastHumanPublicMessageId(), now.aiPublicMessageCount(),
                now.conversationStatus(), now.automationMode(), now.autoReplyBlocked(), now.orderHash(),
                now.policyHash());
    }

    /**
     * 저장된 스냅샷과 현재 값을 비교한다. 호출자는 Case 행을 이미 잠근 트랜잭션 안에서 불러야 한다.
     * 주문·정책 행은 여기서 공유 잠금을 걸어 비교 후 커밋 전까지 바뀌지 않게 한다.
     *
     * @return 달라진 것이 없으면 null
     */
    public Change changedSince(long organizationId, long conversationId, long snapshotId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT * FROM ax_context_snapshots WHERE organization_id=? AND conversation_id=? AND id=?
                """, organizationId, conversationId, snapshotId);
        if (rows.isEmpty()) return Change.STATUS_CHANGED; // 다른 Case의 스냅샷은 신뢰하지 않는다
        Map<String, Object> row = rows.get(0);
        Long orderId = nullableLong(row.get("order_id"));
        Snapshot then = new Snapshot(nullableLong(row.get("last_customer_message_id")),
                (String) row.get("customer_messages_hash"), nullableLong(row.get("last_human_public_message_id")),
                ((Number) row.get("ai_public_message_count")).intValue(), (String) row.get("conversation_status"),
                (String) row.get("automation_mode"), Boolean.TRUE.equals(row.get("auto_reply_blocked")),
                (String) row.get("order_hash"), (String) row.get("policy_hash"));
        Snapshot now = current(organizationId, conversationId, orderId, true);

        if (!then.conversationStatus().equals(now.conversationStatus())) return Change.STATUS_CHANGED;
        if (!then.automationMode().equals(now.automationMode())
                || then.autoReplyBlocked() != now.autoReplyBlocked()) return Change.AUTOMATION_CHANGED;
        if (!Objects.equals(then.lastHumanPublicMessageId(), now.lastHumanPublicMessageId())) return Change.HUMAN_REPLIED;
        if (then.aiPublicMessageCount() != now.aiPublicMessageCount()) return Change.ALREADY_REPLIED;
        if (!Objects.equals(then.lastCustomerMessageId(), now.lastCustomerMessageId())
                && now.lastCustomerMessageId() != null
                && (then.lastCustomerMessageId() == null || now.lastCustomerMessageId() > then.lastCustomerMessageId())) {
            return Change.NEW_CUSTOMER_MESSAGE;
        }
        if (!then.customerMessagesHash().equals(now.customerMessagesHash())) return Change.CUSTOMER_MESSAGE_CHANGED;
        if (!Objects.equals(then.orderHash(), now.orderHash())) return Change.ORDER_CHANGED;
        if (!then.policyHash().equals(now.policyHash())) return Change.POLICY_CHANGED;
        return null;
    }

    private Snapshot current(long organizationId, long conversationId, Long orderId, boolean lockSources) {
        Map<String, Object> conversation = db.queryForMap("""
                SELECT status, automation_mode, auto_reply_blocked FROM conversations
                WHERE organization_id=? AND id=?
                """, organizationId, conversationId);
        Map<String, Object> customer = db.queryForMap("""
                SELECT max(id) FILTER (WHERE deleted_at IS NULL) AS last_id,
                       md5(coalesce(string_agg(id::text || ':' || coalesce(edited_at::text, '') || ':'
                           || coalesce(deleted_at::text, ''), ',' ORDER BY id), '')) AS hash
                FROM messages WHERE organization_id=? AND conversation_id=? AND sender_type='CUSTOMER'
                """, organizationId, conversationId);
        Long lastHuman = db.queryForObject("""
                SELECT max(id) FROM messages WHERE organization_id=? AND conversation_id=?
                  AND sender_type='AGENT' AND generated_by='HUMAN' AND is_internal=FALSE AND deleted_at IS NULL
                """, Long.class, organizationId, conversationId);
        Integer aiCount = db.queryForObject("""
                SELECT count(*) FROM messages WHERE organization_id=? AND conversation_id=?
                  AND generated_by='AI' AND is_internal=FALSE
                """, Integer.class, organizationId, conversationId);

        String orderHash = null;
        if (orderId != null) {
            if (lockSources) {
                db.queryForList("SELECT id FROM orders WHERE organization_id=? AND id=? FOR SHARE", organizationId, orderId);
                db.queryForList("SELECT order_id FROM payments WHERE organization_id=? AND order_id=? FOR SHARE", organizationId, orderId);
                db.queryForList("SELECT order_id FROM fulfillments WHERE organization_id=? AND order_id=? FOR SHARE", organizationId, orderId);
                db.queryForList("SELECT order_id FROM order_returns WHERE organization_id=? AND order_id=? FOR SHARE", organizationId, orderId);
            }
            List<String> found = db.queryForList("""
                    SELECT md5(concat_ws('|', o.status, o.customer_id::text,
                           (SELECT p.status FROM payments p WHERE p.organization_id=o.organization_id AND p.order_id=o.id),
                           (SELECT concat_ws(':', f.status, f.tracking_number, f.carrier, f.expected_ship_date::text,
                                   f.shipped_at::text) FROM fulfillments f
                             WHERE f.organization_id=o.organization_id AND f.order_id=o.id),
                           (SELECT concat_ws(':', r.received_at::text, r.refunded_at::text) FROM order_returns r
                             WHERE r.organization_id=o.organization_id AND r.order_id=o.id)))
                    FROM orders o WHERE o.organization_id=? AND o.id=?
                    """, String.class, organizationId, orderId);
            orderHash = found.isEmpty() ? "missing" : found.get(0);
        }

        if (lockSources) {
            db.queryForList("""
                    SELECT pv.id FROM policy_versions pv
                    WHERE pv.organization_id=? AND pv.status='APPROVED' FOR SHARE
                    """, organizationId);
        }
        String policyHash = db.queryForObject("""
                SELECT md5(coalesce(string_agg(pv.id::text || ':' || pv.version::text || ':' || pie.index_version,
                       ',' ORDER BY pv.id, pie.index_version), ''))
                FROM policy_versions pv
                JOIN policy_index_entries pie ON pie.organization_id=pv.organization_id
                    AND pie.policy_version_id=pv.id AND pie.status='ACTIVE'
                WHERE pv.organization_id=? AND pv.status='APPROVED'
                  AND pv.effective_from<=CURRENT_TIMESTAMP
                  AND (pv.effective_until IS NULL OR pv.effective_until>CURRENT_TIMESTAMP)
                """, String.class, organizationId);

        return new Snapshot(nullableLong(customer.get("last_id")), (String) customer.get("hash"), lastHuman,
                aiCount == null ? 0 : aiCount, String.valueOf(conversation.get("status")),
                String.valueOf(conversation.get("automation_mode")),
                Boolean.TRUE.equals(conversation.get("auto_reply_blocked")), orderHash, policyHash);
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
