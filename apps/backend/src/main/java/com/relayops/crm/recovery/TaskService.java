package com.relayops.crm.recovery;

import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CS 팀 확인 작업(설계서 부록 B-8 "회복 진입·확인 작업 첫 구현", 3부 1장 회복 작업 행). 상태는 OPEN → IN_PROGRESS → DONE / CANCELLED.
 * 바꾸는 요청은 row_version을 비교하는 한 문장 UPDATE라 동시에 가져가면 한 명만 성공한다. 바꿀 때마다 감사 기록을 남긴다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class TaskService {
    private final JdbcTemplate db;

    public TaskService(JdbcTemplate db) {
        this.db = db;
    }

    public record Task(long id, long customerId, Long entryId, String kind, String reasonCode, String escalatedRole, String status,
                       Long assigneeUserId, Instant dueAt, String resolutionCode, String note, long rowVersion, Instant createdAt) {}

    public enum Failure { NOT_FOUND, VERSION_CONFLICT, INVALID_TRANSITION, NOT_ASSIGNEE, ASSIGNEE_NOT_ALLOWED }

    /** 바뀐 작업 또는 실패 이유. */
    public record Change(Task task, Failure failure) {}

    /** 기한: 만든 날 다음 날 18:00(회사 시간대). 영업일 달력은 아직 반영하지 않는다. */
    static Instant dueAt(Instant now, ZoneId zone) {
        LocalDate next = LocalDate.ofInstant(now, zone).plusDays(1);
        return next.atTime(18, 0).atZone(zone).toInstant();
    }

    public Optional<Long> createIfAbsent(long organizationId, long customerId, Long entryId, String kind, String reasonCode, String sourceRef,
                                         String escalatedRole, ZoneId zone, Instant now, long actorUserId) {
        List<Long> ids = db.queryForList("""
                INSERT INTO crm_tasks(organization_id, customer_id, entry_id, kind, reason_code, source_ref, escalated_role, due_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id""", Long.class,
                organizationId, customerId, entryId, kind, reasonCode, sourceRef, escalatedRole, Timestamp.from(dueAt(now, zone)));
        ids.forEach(id -> audit(organizationId, id, "TASK_CREATED", actorUserId, reasonCode));
        return ids.stream().findFirst();
    }

    public Optional<Task> find(long organizationId, long taskId) {
        return db.query("SELECT * FROM crm_tasks WHERE organization_id = ? AND id = ?", (rs, n) -> task(rs), organizationId, taskId)
                .stream().findFirst();
    }

    public List<Task> list(long organizationId, String scope, Long assignee, String status) {
        StringBuilder sql = new StringBuilder("SELECT * FROM crm_tasks WHERE organization_id = ?");
        List<Object> args = new java.util.ArrayList<>(List.of(organizationId));
        if ("queue".equals(scope)) sql.append(" AND status = 'OPEN'");
        if ("mine".equals(scope)) {
            sql.append(" AND assignee_user_id = ?");
            args.add(assignee);
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        sql.append(" ORDER BY due_at, id LIMIT 100");
        return db.query(sql.toString(), (rs, n) -> task(rs), args.toArray());
    }

    public Change claim(long organizationId, long taskId, long expectedVersion, long userId) {
        int updated = db.update("""
                UPDATE crm_tasks SET status = 'IN_PROGRESS', assignee_user_id = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND id = ? AND status = 'OPEN' AND row_version = ?""", userId, organizationId, taskId, expectedVersion);
        return result(organizationId, taskId, expectedVersion, updated, "TASK_CLAIMED", userId, null);
    }

    public Change assign(long organizationId, long taskId, long expectedVersion, long assigneeUserId, long actorUserId) {
        Boolean allowed = db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM organization_members WHERE organization_id = ? AND user_id = ? AND enabled AND role IN ('AGENT', 'MANAGER'))""",
                Boolean.class, organizationId, assigneeUserId);
        if (!Boolean.TRUE.equals(allowed)) return new Change(null, Failure.ASSIGNEE_NOT_ALLOWED);
        int updated = db.update("""
                UPDATE crm_tasks SET status = 'IN_PROGRESS', assignee_user_id = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND id = ? AND status IN ('OPEN', 'IN_PROGRESS') AND row_version = ?""",
                assigneeUserId, organizationId, taskId, expectedVersion);
        return result(organizationId, taskId, expectedVersion, updated, "TASK_ASSIGNED", actorUserId, "담당 " + assigneeUserId);
    }

    public Change complete(long organizationId, long taskId, long expectedVersion, String resolutionCode, String note, long userId, boolean manager) {
        Optional<Task> current = find(organizationId, taskId);
        if (current.isEmpty()) return new Change(null, Failure.NOT_FOUND);
        if (!manager && !Long.valueOf(userId).equals(current.get().assigneeUserId())) return new Change(null, Failure.NOT_ASSIGNEE);
        int updated = db.update("""
                UPDATE crm_tasks SET status = 'DONE', resolution_code = ?, note = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND id = ? AND status = 'IN_PROGRESS' AND row_version = ?""",
                resolutionCode, note, organizationId, taskId, expectedVersion);
        return result(organizationId, taskId, expectedVersion, updated, "TASK_COMPLETED", userId, resolutionCode);
    }

    public Change cancel(long organizationId, long taskId, long expectedVersion, String reason, long userId) {
        int updated = db.update("""
                UPDATE crm_tasks SET status = 'CANCELLED', note = ?, row_version = row_version + 1, updated_at = now()
                WHERE organization_id = ? AND id = ? AND status IN ('OPEN', 'IN_PROGRESS') AND row_version = ?""",
                reason, organizationId, taskId, expectedVersion);
        return result(organizationId, taskId, expectedVersion, updated, "TASK_CANCELLED", userId, reason);
    }

    private Change result(long organizationId, long taskId, long expectedVersion, int updated, String event, long actorUserId, String reason) {
        Optional<Task> task = find(organizationId, taskId);
        if (task.isEmpty()) return new Change(null, Failure.NOT_FOUND);
        if (updated == 0) {
            return new Change(task.get(), task.get().rowVersion() != expectedVersion ? Failure.VERSION_CONFLICT : Failure.INVALID_TRANSITION);
        }
        audit(organizationId, taskId, event, actorUserId, reason);
        return new Change(task.get(), null);
    }

    private void audit(long organizationId, long taskId, String event, long actorUserId, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'CRM_TASK', ?, ?, ?, ?, ?)""", organizationId, taskId, event, actorUserId == 0 ? "SYSTEM" : "USER",
                actorUserId == 0 ? null : actorUserId, // 0 = 예약 실행(SYSTEM)
                reason == null ? null : reason.substring(0, Math.min(300, reason.length())));
    }

    /** 응답 칸. 대기열 요약(AGENT의 queue)은 고객 ID·메모를 넣지 않는다. */
    public static Map<String, Object> view(Task task, boolean summaryOnly) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", Long.toString(task.id()));
        view.put("kind", task.kind());
        view.put("reasonCode", task.reasonCode());
        view.put("dueAt", task.dueAt().toString());
        view.put("status", task.status());
        view.put("rowVersion", task.rowVersion());
        if (summaryOnly) return view;
        view.put("customerId", Long.toString(task.customerId()));
        view.put("entryId", task.entryId() == null ? null : Long.toString(task.entryId()));
        view.put("escalatedRole", task.escalatedRole());
        view.put("assigneeUserId", task.assigneeUserId() == null ? null : Long.toString(task.assigneeUserId()));
        view.put("resolutionCode", task.resolutionCode());
        view.put("note", task.note());
        view.put("createdAt", task.createdAt().toString());
        return view;
    }

    private static Task task(ResultSet rs) throws SQLException {
        long assignee = rs.getLong("assignee_user_id");
        Long assigneeId = rs.wasNull() ? null : assignee;
        long entry = rs.getLong("entry_id");
        Long entryId = rs.wasNull() ? null : entry;
        return new Task(rs.getLong("id"), rs.getLong("customer_id"), entryId, rs.getString("kind"), rs.getString("reason_code"),
                rs.getString("escalated_role"), rs.getString("status"), assigneeId, rs.getTimestamp("due_at").toInstant(),
                rs.getString("resolution_code"), rs.getString("note"), rs.getLong("row_version"), rs.getTimestamp("created_at").toInstant());
    }
}
