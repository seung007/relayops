package com.relayops.crm.caution;

import com.relayops.api.ApiException;
import com.relayops.crm.recovery.RecoveryService;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 수동 주의 표시(설계서 부록 B-3). CS 팀장이 행동 사유·근거 상담·설명·보호 대상 직원·재검토 예정일과 함께 등록하고,
 * 30일마다 재검토(유지하면 다음 예정일)하거나 사유와 함께 해제한다. 자동 해제·AI 판정·위험 점수 변경은 없다.
 * 등록·해제는 발송·회복 판단과 같은 고객 게이트 잠금 안에서 해서, 같은 고객의 발송 검사와 순서가 섞이지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CautionService {
    public static final Set<String> REASONS = Set.of("ABUSIVE_LANGUAGE", "THREAT", "REPEATED_UNREASONABLE_DEMAND", "RETURN_ABUSE", "OTHER_CONDUCT");
    static final int REVIEW_DAYS = 30;

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;

    public CautionService(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states) {
        this.db = db;
        this.transaction = transaction;
        this.states = states;
    }

    public record SetRequest(String reasonCode, Long evidenceConversationId, String description, Long protectedUserId, LocalDate reviewDueOn) {}

    public Map<String, Object> set(long organizationId, long actorId, long customerId, SetRequest request) {
        if (request.reasonCode() == null || !REASONS.contains(request.reasonCode())) throw bad("CAUTION_REASON_INVALID", "행동 사유 코드가 맞지 않습니다.");
        String description = trimmed(request.description(), 1000);
        if (description == null) throw bad("CAUTION_DESCRIPTION_REQUIRED", "행동 근거 설명이 필요합니다.");
        if (request.evidenceConversationId() == null || request.protectedUserId() == null) {
            throw bad("CAUTION_FIELDS_REQUIRED", "근거 상담과 보호 대상 직원이 필요합니다.");
        }
        LocalDate today = today(organizationId);
        LocalDate due = request.reviewDueOn() == null ? today.plusDays(REVIEW_DAYS) : request.reviewDueOn();
        if (due.isBefore(today) || due.isAfter(today.plusDays(REVIEW_DAYS))) throw bad("CAUTION_REVIEW_DATE_INVALID", "재검토 예정일은 오늘부터 30일 안이어야 합니다.");
        return transaction.execute(status -> {
            lockCustomer(customerId);
            Boolean evidence = db.queryForObject("SELECT EXISTS (SELECT 1 FROM conversations WHERE organization_id = ? AND id = ? AND customer_id = ?)",
                    Boolean.class, organizationId, request.evidenceConversationId(), customerId);
            if (!Boolean.TRUE.equals(evidence)) throw bad("CAUTION_EVIDENCE_INVALID", "이 고객의 상담만 근거로 쓸 수 있습니다.");
            Boolean member = db.queryForObject("SELECT EXISTS (SELECT 1 FROM organization_members WHERE organization_id = ? AND user_id = ? AND role IN ('AGENT', 'MANAGER'))",
                    Boolean.class, organizationId, request.protectedUserId());
            if (!Boolean.TRUE.equals(member)) throw bad("CAUTION_PROTECTED_USER_INVALID", "같은 회사의 상담 직원만 보호 대상으로 정할 수 있습니다.");
            long id;
            try {
                id = db.queryForObject("""
                        INSERT INTO customer_caution_flags(organization_id, customer_id, reason_code, evidence_conversation_id, description, protected_user_id,
                            review_due_on, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                        organizationId, customerId, request.reasonCode(), request.evidenceConversationId(), description, request.protectedUserId(),
                        Date.valueOf(due), actorId);
            } catch (DuplicateKeyException e) {
                throw new ApiException(HttpStatus.CONFLICT, "CAUTION_ALREADY_ACTIVE", "이미 활성 주의 표시가 있습니다. 재검토하거나 해제한 뒤 다시 등록해 주세요.");
            }
            event(organizationId, id, customerId, "SET", actorId, description, due);
            return view(organizationId, id);
        });
    }

    /** 재검토: 유지하면 다음 예정일을 오늘 + 30일로. 메모 필수. */
    public Map<String, Object> review(long organizationId, long actorId, long customerId, long flagId, long rowVersion, String note) {
        String text = trimmed(note, 1000);
        if (text == null) throw bad("CAUTION_NOTE_REQUIRED", "재검토 메모가 필요합니다.");
        LocalDate next = today(organizationId).plusDays(REVIEW_DAYS);
        return transaction.execute(status -> {
            lockCustomer(customerId);
            int updated = db.update("""
                    UPDATE customer_caution_flags SET review_due_on = ?, row_version = row_version + 1, updated_at = now()
                    WHERE organization_id = ? AND id = ? AND customer_id = ? AND status = 'ACTIVE' AND row_version = ?""",
                    Date.valueOf(next), organizationId, flagId, customerId, rowVersion);
            if (updated != 1) throw conflict(organizationId, flagId, customerId);
            event(organizationId, flagId, customerId, "REVIEWED", actorId, text, next);
            return view(organizationId, flagId);
        });
    }

    /** 해제: 사유 필수. 다른 이유의 자동화 제외(customers.automation_excluded)는 그대로 둔다. */
    public Map<String, Object> release(long organizationId, long actorId, long customerId, long flagId, long rowVersion, String reason) {
        String text = trimmed(reason, 1000);
        if (text == null) throw bad("CAUTION_RELEASE_REASON_REQUIRED", "해제 사유가 필요합니다.");
        return transaction.execute(status -> {
            lockCustomer(customerId);
            int updated = db.update("""
                    UPDATE customer_caution_flags SET status = 'RELEASED', released_by = ?, released_at = now(), release_reason = ?,
                        row_version = row_version + 1, updated_at = now()
                    WHERE organization_id = ? AND id = ? AND customer_id = ? AND status = 'ACTIVE' AND row_version = ?""",
                    actorId, text, organizationId, flagId, customerId, rowVersion);
            if (updated != 1) throw conflict(organizationId, flagId, customerId);
            event(organizationId, flagId, customerId, "RELEASED", actorId, text, null);
            return view(organizationId, flagId);
        });
    }

    /** 고객의 활성 표시(없으면 null)와 이력. 내부 직원용이며 고객 응답에는 싣지 않는다. */
    public Map<String, Object> summary(long organizationId, long customerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        Long active = db.queryForList("SELECT id FROM customer_caution_flags WHERE organization_id = ? AND customer_id = ? AND status = 'ACTIVE'",
                Long.class, organizationId, customerId).stream().findFirst().orElse(null);
        body.put("active", active == null ? null : view(organizationId, active));
        body.put("automationExcluded", Boolean.TRUE.equals(db.queryForObject(CustomerCaution.AUTOMATION_EXCLUDED_SQL, Boolean.class, organizationId, customerId)));
        body.put("history", db.query("""
                SELECT e.id, e.flag_id, e.action, e.note, e.review_due_on, e.occurred_at, u.display_name FROM customer_caution_events e
                LEFT JOIN users u ON u.id = e.actor_user_id WHERE e.organization_id = ? AND e.customer_id = ? ORDER BY e.occurred_at DESC, e.id DESC LIMIT 50""",
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", Long.toString(rs.getLong("id")));
                    row.put("flagId", Long.toString(rs.getLong("flag_id")));
                    row.put("action", rs.getString("action"));
                    row.put("note", rs.getString("note"));
                    Date due = rs.getDate("review_due_on");
                    row.put("reviewDueOn", due == null ? null : due.toString());
                    row.put("occurredAt", rs.getTimestamp("occurred_at").toInstant().toString());
                    row.put("actor", rs.getString("display_name"));
                    return row;
                }, organizationId, customerId));
        return body;
    }

    /** 재검토 예정일이 오늘이거나 지난 활성 표시(CS 팀장의 내 업무). */
    public List<Map<String, Object>> dueReviews(long organizationId) {
        LocalDate today = today(organizationId);
        return db.queryForList("""
                SELECT id FROM customer_caution_flags WHERE organization_id = ? AND status = 'ACTIVE' AND review_due_on <= ?
                ORDER BY review_due_on, id LIMIT 100""", Long.class, organizationId, Date.valueOf(today))
                .stream().map(id -> view(organizationId, id)).toList();
    }

    /** 보호 대상 직원(활성 표시가 있을 때). 담당 배정·인수인계가 이 직원에게 다시 넘기지 않게 쓴다. */
    public Optional<Long> protectedUser(long organizationId, long customerId) {
        return db.queryForList("SELECT protected_user_id FROM customer_caution_flags WHERE organization_id = ? AND customer_id = ? AND status = 'ACTIVE'",
                Long.class, organizationId, customerId).stream().findFirst();
    }

    Map<String, Object> view(long organizationId, long flagId) {
        return db.queryForObject("""
                SELECT f.*, pu.display_name AS protected_name, cu.display_name AS created_name FROM customer_caution_flags f
                LEFT JOIN users pu ON pu.id = f.protected_user_id LEFT JOIN users cu ON cu.id = f.created_by
                WHERE f.organization_id = ? AND f.id = ?""", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", Long.toString(rs.getLong("id")));
            row.put("customerId", Long.toString(rs.getLong("customer_id")));
            row.put("status", rs.getString("status"));
            row.put("reasonCode", rs.getString("reason_code"));
            row.put("evidenceConversationId", Long.toString(rs.getLong("evidence_conversation_id")));
            row.put("description", rs.getString("description"));
            row.put("protectedUserId", Long.toString(rs.getLong("protected_user_id")));
            row.put("protectedUserName", rs.getString("protected_name"));
            row.put("reviewDueOn", rs.getDate("review_due_on").toString());
            row.put("createdBy", rs.getString("created_name"));
            row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            Timestamp released = rs.getTimestamp("released_at");
            row.put("releasedAt", released == null ? null : released.toInstant().toString());
            row.put("releaseReason", rs.getString("release_reason"));
            row.put("rowVersion", rs.getLong("row_version"));
            return row;
        }, organizationId, flagId);
    }

    private ApiException conflict(long organizationId, long flagId, long customerId) {
        Boolean exists = db.queryForObject("SELECT EXISTS (SELECT 1 FROM customer_caution_flags WHERE organization_id = ? AND id = ? AND customer_id = ?)",
                Boolean.class, organizationId, flagId, customerId);
        if (!Boolean.TRUE.equals(exists)) return new ApiException(HttpStatus.NOT_FOUND, "CAUTION_NOT_FOUND", "볼 수 있는 주의 표시가 없습니다.");
        return new ApiException(HttpStatus.CONFLICT, "CAUTION_CONCURRENTLY_CHANGED", "다른 사람이 먼저 바꿨거나 이미 해제된 표시입니다. 다시 불러 주세요.");
    }

    private void event(long organizationId, long flagId, long customerId, String action, long actorId, String note, LocalDate due) {
        db.update("""
                INSERT INTO customer_caution_events(organization_id, flag_id, customer_id, action, actor_user_id, note, review_due_on)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", organizationId, flagId, customerId, action, actorId, note, due == null ? null : Date.valueOf(due));
    }

    private void lockCustomer(long customerId) {
        db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", RecoveryService.CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
    }

    private LocalDate today(long organizationId) {
        return states.today(states.settings(organizationId).zone());
    }

    private static String trimmed(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        return text.length() > max ? null : text;
    }

    private static ApiException bad(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
