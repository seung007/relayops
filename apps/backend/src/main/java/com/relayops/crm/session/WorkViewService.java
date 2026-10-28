package com.relayops.crm.session;

import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 상담 운영의 고정 업무 보기 3개(설계서 부록 B-3 "저장된 뷰"): 환불·승인 대기·주의 고객. 조건·정렬은 고정이고 임의 조건·SQL은 받지 않는다.
 * 권한·회사·담당 범위를 SQL에서 먼저 걸고 LIMIT한다(화면에서 거르지 않음). 기본 50·최대 100, 정렬값 + id의 키셋 커서.
 * 환불 보기의 기한은 Java가 계산해 저장한 청약철회 환급 기한(cancellation_claims.refund_due_on)만 쓴다. 없으면 비워 두고 임의 SLA로 채우지 않는다.
 * 유형은 직원이 확인한 상담 유형(ml_type_decisions 최신 행)만 쓰고, 그림자 예측은 쓰지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class WorkViewService {
    public enum View { REFUND, APPROVAL, CAUTION }

    /** 반품·환불(C1~C5)과 수리·교환·환급 기준(D3). 원본은 cs-route-map(설계서 5부 3장). */
    static final Set<String> REFUND_TYPES = Set.of("C1", "C2", "C3", "C4", "C5", "D3");
    public static final int DEFAULT_SIZE = 50;
    public static final int MAX_SIZE = 100;

    private final JdbcTemplate db;

    public WorkViewService(JdbcTemplate db) {
        this.db = db;
    }

    public record Page(List<Map<String, Object>> items, String nextCursor) {}

    /** assignee가 있으면(상담 담당자) 그 사람 담당 상담만. cursor가 다른 보기 것이면 IllegalArgumentException. */
    public Page page(View view, long organizationId, long viewerId, Long assignee, String cursor, int size) {
        String[] key = cursor == null ? null : decode(view, cursor);
        return switch (view) {
            case REFUND -> refund(organizationId, assignee, key, size);
            case APPROVAL -> approval(organizationId, viewerId, assignee, key, size);
            case CAUTION -> caution(organizationId, assignee, key, size);
        };
    }

    private Page refund(long org, Long assignee, String[] key, int size) {
        List<Object> args = new ArrayList<>(List.of(org, org, org, REFUND_TYPES.toArray(new String[0])));
        StringBuilder sql = new StringBuilder("""
                WITH latest_type AS (
                    SELECT DISTINCT ON (d.conversation_id) d.conversation_id, d.decided_type FROM ml_type_decisions d
                    WHERE d.organization_id = ? ORDER BY d.conversation_id, d.id DESC),
                claim AS (
                    SELECT a.conversation_id, min(cc.refund_due_on) AS due_on, bool_or(a.status = 'PENDING') AS pending, count(*) AS claims
                    FROM approvals a JOIN cancellation_claims cc ON cc.id = a.claim_id AND cc.organization_id = a.organization_id
                    WHERE a.organization_id = ? AND cc.released_at IS NULL GROUP BY a.conversation_id)
                SELECT * FROM (
                    SELECT c.id, c.customer_id, c.status, c.created_at, c.assigned_user_id, u.display_name AS assignee_name, lt.decided_type,
                           cl.due_on, COALESCE(cl.pending, FALSE) AS pending, COALESCE(cl.claims, 0) AS claims, COALESCE(cl.due_on, 'infinity'::date) AS k_due
                    FROM conversations c
                    LEFT JOIN latest_type lt ON lt.conversation_id = c.id
                    LEFT JOIN claim cl ON cl.conversation_id = c.id
                    LEFT JOIN users u ON u.id = c.assigned_user_id
                    WHERE c.organization_id = ? AND c.status <> 'CLOSED' AND (lt.decided_type = ANY (?) OR cl.conversation_id IS NOT NULL)""");
        if (assignee != null) {
            sql.append(" AND c.assigned_user_id = ?");
            args.add(assignee);
        }
        sql.append(") v");
        if (key != null) {
            sql.append(" WHERE (v.k_due, v.created_at, v.id) > (?::date, ?, ?)");
            args.add(key[0]);
            args.add(Timestamp.from(Instant.parse(key[1])));
            args.add(Long.parseLong(key[2]));
        }
        sql.append(" ORDER BY v.k_due, v.created_at, v.id LIMIT ?");
        args.add(size + 1);
        List<Map<String, Object>> items = new ArrayList<>();
        List<String[]> keys = new ArrayList<>();
        db.query(sql.toString(), rs -> {
            Map<String, Object> row = conversationRow(rs);
            row.put("confirmedType", rs.getString("decided_type"));
            Date due = rs.getDate("due_on");
            row.put("refundDueOn", due == null ? null : due.toString());
            row.put("openClaims", rs.getInt("claims"));
            row.put("approvalPending", rs.getBoolean("pending"));
            row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            items.add(row);
            keys.add(new String[]{rs.getString("k_due"), rs.getTimestamp("created_at").toInstant().toString(), Long.toString(rs.getLong("id"))});
        }, args.toArray());
        return finish(View.REFUND, items, keys, size);
    }

    private Page approval(long org, long viewer, Long assignee, String[] key, int size) {
        List<Object> args = new ArrayList<>(List.of(org));
        StringBuilder sql = new StringBuilder("""
                SELECT * FROM (
                    SELECT a.id, a.conversation_id, c.customer_id, a.status, a.expires_at, a.required_authority, a.authority_reason, a.reason, a.requested_at,
                           a.requested_by, ru.display_name AS requester_name, cc.amount, cc.refund_due_on, c.assigned_user_id,
                           au.display_name AS assignee_name,
                           COALESCE(a.expires_at, 'infinity'::timestamptz) AS k_exp,
                           COALESCE(to_char(a.expires_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'infinity') AS k_exp_text
                    FROM approvals a
                    JOIN conversations c ON c.id = a.conversation_id AND c.organization_id = a.organization_id
                    LEFT JOIN cancellation_claims cc ON cc.id = a.claim_id AND cc.organization_id = a.organization_id
                    LEFT JOIN users ru ON ru.id = a.requested_by
                    LEFT JOIN users au ON au.id = c.assigned_user_id
                    WHERE a.organization_id = ? AND a.status = 'PENDING'""");
        if (assignee != null) {
            sql.append(" AND c.assigned_user_id = ?");
            args.add(assignee);
        }
        sql.append(") v");
        if (key != null) {
            sql.append(" WHERE (v.k_exp, v.id) > (?::timestamptz, ?)");
            args.add(key[0]);
            args.add(Long.parseLong(key[1]));
        }
        sql.append(" ORDER BY v.k_exp, v.id LIMIT ?");
        args.add(size + 1);
        Instant now = Instant.now();
        List<Map<String, Object>> items = new ArrayList<>();
        List<String[]> keys = new ArrayList<>();
        db.query(sql.toString(), rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("approvalId", Long.toString(rs.getLong("id")));
            row.put("conversationId", Long.toString(rs.getLong("conversation_id")));
            row.put("customerId", Long.toString(rs.getLong("customer_id")));
            Timestamp expires = rs.getTimestamp("expires_at");
            row.put("expiresAt", expires == null ? null : expires.toInstant().toString());
            // 만료 처리 전이라도 시각이 지났으면 결정할 수 없다(서버 결정 주소가 다시 판정)
            row.put("expired", expires != null && !expires.toInstant().isAfter(now));
            row.put("requiredAuthority", rs.getString("required_authority"));
            row.put("authorityReason", rs.getString("authority_reason"));
            row.put("reason", rs.getString("reason"));
            row.put("requestedAt", rs.getTimestamp("requested_at").toInstant().toString());
            row.put("requester", rs.getString("requester_name"));
            long amount = rs.getLong("amount");
            row.put("amountKrw", rs.wasNull() ? null : amount);
            Date due = rs.getDate("refund_due_on");
            row.put("refundDueOn", due == null ? null : due.toString());
            long requestedBy = rs.getLong("requested_by");
            row.put("requestedByMe", !rs.wasNull() && requestedBy == viewer);
            long assigned = rs.getLong("assigned_user_id");
            row.put("assigneeId", rs.wasNull() ? null : Long.toString(assigned));
            row.put("assigneeName", rs.getString("assignee_name"));
            items.add(row);
            keys.add(new String[]{rs.getString("k_exp_text"), Long.toString(rs.getLong("id"))});
        }, args.toArray());
        return finish(View.APPROVAL, items, keys, size);
    }

    private Page caution(long org, Long assignee, String[] key, int size) {
        List<Object> args = new ArrayList<>(List.of(org));
        StringBuilder sql = new StringBuilder("""
                SELECT c.id, c.customer_id, c.status, c.updated_at, c.assigned_user_id, u.display_name AS assignee_name,
                       f.id AS flag_id, f.reason_code, f.description, f.review_due_on, pu.display_name AS protected_name
                FROM conversations c
                JOIN customer_caution_flags f ON f.organization_id = c.organization_id AND f.customer_id = c.customer_id AND f.status = 'ACTIVE'
                LEFT JOIN users u ON u.id = c.assigned_user_id
                LEFT JOIN users pu ON pu.id = f.protected_user_id
                WHERE c.organization_id = ? AND c.status <> 'CLOSED'""");
        if (assignee != null) {
            sql.append(" AND c.assigned_user_id = ?");
            args.add(assignee);
        }
        if (key != null) {
            sql.append(" AND (c.updated_at, c.id) < (?, ?)");
            args.add(Timestamp.from(Instant.parse(key[0])));
            args.add(Long.parseLong(key[1]));
        }
        sql.append(" ORDER BY c.updated_at DESC, c.id DESC LIMIT ?");
        args.add(size + 1);
        List<Map<String, Object>> items = new ArrayList<>();
        List<String[]> keys = new ArrayList<>();
        db.query(sql.toString(), rs -> {
            Map<String, Object> row = conversationRow(rs);
            row.put("cautionId", Long.toString(rs.getLong("flag_id")));
            row.put("reasonCode", rs.getString("reason_code"));
            row.put("guidance", rs.getString("description"));
            row.put("reviewDueOn", rs.getDate("review_due_on").toString());
            row.put("protectedUser", rs.getString("protected_name"));
            row.put("updatedAt", rs.getTimestamp("updated_at").toInstant().toString());
            items.add(row);
            keys.add(new String[]{rs.getTimestamp("updated_at").toInstant().toString(), Long.toString(rs.getLong("id"))});
        }, args.toArray());
        return finish(View.CAUTION, items, keys, size);
    }

    private static Map<String, Object> conversationRow(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("conversationId", Long.toString(rs.getLong("id")));
        row.put("customerId", Long.toString(rs.getLong("customer_id")));
        row.put("status", rs.getString("status"));
        long assignee = rs.getLong("assigned_user_id");
        row.put("assigneeId", rs.wasNull() ? null : Long.toString(assignee));
        row.put("assigneeName", rs.getString("assignee_name"));
        return row;
    }

    private static Page finish(View view, List<Map<String, Object>> items, List<String[]> keys, int size) {
        if (items.size() <= size) return new Page(items, null);
        items.remove(size);
        return new Page(items, encode(view, keys.get(size - 1)));
    }

    static String encode(View view, String[] key) {
        String raw = "v1|" + view.name() + "|" + String.join("|", key);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static String[] decode(View view, String cursor) {
        String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
        int expected = view == View.REFUND ? 5 : 4;
        if (parts.length != expected || !"v1".equals(parts[0]) || !view.name().equals(parts[1])) throw new IllegalArgumentException("cursor");
        String[] key = java.util.Arrays.copyOfRange(parts, 2, parts.length);
        if (view == View.REFUND && !"infinity".equals(key[0])) LocalDate.parse(key[0]);
        return key;
    }
}
