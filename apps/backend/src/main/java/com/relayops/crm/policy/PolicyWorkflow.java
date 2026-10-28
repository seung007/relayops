package com.relayops.crm.policy;

import com.relayops.ax.PolicyIndexGenerations;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 정책 최소 업무(설계서 3부 1장 정책 승인자, 3부 7장 "회사 정책 색인 새 약속" 1번, 4부 "정책·문서 목록·상세"). 지원 입력은 텍스트 원문만이다.
 * 사업 정책은 대표, 상담 운영 정책은 CS 팀장이 승인하고 작성자는 자기 판을 결정하지 못한다(다른 승인자가 없으면 대기). 운영 관리자는 등록만 한다.
 * 승인·폐기는 같은 트랜잭션에 색인 발행 요청을 남기고, 시행·만료 시각이 지나 유효 집합이 바뀌면 {@link #enqueueIfChanged}가 같은 요청을 만든다.
 * 요청 처리는 검색 엔진이 연결된 설정에서만 {@link #process}로 기존 판 빌드·원자 전환({@link PolicyIndexGenerations#rebuild})을 쓴다.
 */
@Service
public class PolicyWorkflow {
    static final Map<String, String> APPROVER = Map.of("BUSINESS", "OWNER", "CS_OPERATIONS", "MANAGER");
    static final int MAX_BODY = 20_000;
    /** 실패한 빌드를 같은 차이로 다시 요청하기 전 기다리는 시간. */
    static final long RETRY_AFTER_SECONDS = 300;

    private final JdbcTemplate db;
    private final PolicyIndexGenerations generations;

    public PolicyWorkflow(JdbcTemplate db, PolicyIndexGenerations generations) {
        this.db = db;
        this.generations = generations;
    }

    public record Created(String failure, Long policyId, Long versionId) {}

    @Transactional
    public Created create(long org, long userId, String title, String kind, String body, Instant from, Instant until) {
        String invalid = invalid(kind, body, from, until);
        if (invalid != null) return new Created(invalid, null, null);
        long policy = db.queryForObject("INSERT INTO policy_documents(organization_id, title, policy_kind, created_by) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, org, title, kind, userId);
        long version = db.queryForObject("""
                INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, effective_until, body, created_by)
                VALUES (?, ?, 1, 'DRAFT', ?, ?, ?, ?) RETURNING id""", Long.class, org, policy, Timestamp.from(from), until == null ? null : Timestamp.from(until),
                body, userId);
        audit(org, policy, "POLICY_DRAFTED", userId, "v1");
        return new Created(null, policy, version);
    }

    @Transactional
    public Created draft(long org, long userId, long policyId, String body, Instant from, Instant until) {
        List<String> kind = db.queryForList("SELECT policy_kind FROM policy_documents WHERE organization_id = ? AND id = ? FOR UPDATE", String.class, org, policyId);
        if (kind.isEmpty()) return new Created("NOT_FOUND", null, null);
        String invalid = invalid(kind.get(0), body, from, until);
        if (invalid != null) return new Created(invalid, null, null);
        int next = db.queryForObject("SELECT COALESCE(max(version), 0) + 1 FROM policy_versions WHERE organization_id = ? AND policy_id = ?", Integer.class, org, policyId);
        try {
            long version = db.queryForObject("""
                    INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, effective_until, body, created_by)
                    VALUES (?, ?, ?, 'DRAFT', ?, ?, ?, ?) RETURNING id""", Long.class, org, policyId, next, Timestamp.from(from),
                    until == null ? null : Timestamp.from(until), body, userId);
            audit(org, policyId, "POLICY_DRAFTED", userId, "v" + next);
            return new Created(null, policyId, version);
        } catch (DuplicateKeyException e) {
            return new Created("DRAFT_EXISTS", policyId, null);
        }
    }

    private static String invalid(String kind, String body, Instant from, Instant until) {
        if (!APPROVER.containsKey(kind)) return "INVALID_KIND";
        if (body == null || body.isBlank() || body.length() > MAX_BODY) return "INVALID_BODY";
        if (from == null || (until != null && !until.isAfter(from))) return "INVALID_RANGE";
        return null;
    }

    public record Decided(String failure, Map<String, Object> version) {}

    /** 초안 결정. 승인하면 같은 정책의 앞선 승인 판은 새 판 시행 시각에 끝나고(먼저 시행될 판이 없으면 폐기), 색인 발행 요청을 같은 트랜잭션에 남긴다. */
    @Transactional
    public Decided decide(long org, long userId, String role, long policyId, long versionId, boolean approve, String reason, Instant now) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT v.status, v.created_by, v.effective_from, d.policy_kind FROM policy_versions v
                JOIN policy_documents d ON d.organization_id = v.organization_id AND d.id = v.policy_id
                WHERE v.organization_id = ? AND v.policy_id = ? AND v.id = ? FOR UPDATE OF v""", org, policyId, versionId);
        if (rows.isEmpty()) return new Decided("NOT_FOUND", null);
        Map<String, Object> v = rows.get(0);
        if (!APPROVER.get((String) v.get("policy_kind")).equals(role)) return new Decided("NOT_APPROVER", null);
        if (v.get("created_by") != null && ((Number) v.get("created_by")).longValue() == userId) return new Decided("SELF_DECISION_FORBIDDEN", null);
        if (!"DRAFT".equals(v.get("status"))) return new Decided("ALREADY_DECIDED", null);
        Timestamp at = Timestamp.from(now);
        if (approve) {
            Timestamp from = (Timestamp) v.get("effective_from");
            db.update("""
                    UPDATE policy_versions SET effective_until = ? WHERE organization_id = ? AND policy_id = ? AND status = 'APPROVED'
                      AND effective_from < ? AND (effective_until IS NULL OR effective_until > ?)""", from, org, policyId, from, from);
            db.update("""
                    UPDATE policy_versions SET status = 'RETIRED', retired_by = ?, retired_at = ? WHERE organization_id = ? AND policy_id = ?
                      AND status = 'APPROVED' AND effective_from >= ?""", userId, at, org, policyId, from);
        }
        db.update("UPDATE policy_versions SET status = ?, decided_by = ?, decided_at = ?, decision_reason = ? WHERE organization_id = ? AND id = ?",
                approve ? "APPROVED" : "REJECTED", userId, at, reason, org, versionId);
        if (approve) request(org, "APPROVED", versionId);
        audit(org, policyId, approve ? "POLICY_APPROVED" : "POLICY_REJECTED", userId, reason);
        return new Decided(null, versions(org, policyId).stream().filter(x -> x.get("id").equals(Long.toString(versionId))).findFirst().orElseThrow());
    }

    /** 정책 폐기: 승인된 판을 모두 폐기하고 색인 발행 요청을 남긴다. 감사 기록은 남고 답변 근거로는 더 쓰지 않는다. */
    @Transactional
    public String retire(long org, long userId, String role, long policyId, String reason) {
        List<String> kind = db.queryForList("SELECT policy_kind FROM policy_documents WHERE organization_id = ? AND id = ? FOR UPDATE", String.class, org, policyId);
        if (kind.isEmpty()) return "NOT_FOUND";
        if (!APPROVER.get(kind.get(0)).equals(role)) return "NOT_APPROVER";
        int retired = db.update("""
                UPDATE policy_versions SET status = 'RETIRED', retired_by = ?, retired_at = now() WHERE organization_id = ? AND policy_id = ? AND status = 'APPROVED'""",
                userId, org, policyId);
        if (retired == 0) return "NOTHING_TO_RETIRE";
        request(org, "RETIRED", null);
        audit(org, policyId, "POLICY_RETIRED", userId, reason);
        return null;
    }

    private void request(long org, String reason, Long versionId) {
        db.update("INSERT INTO policy_index_requests(organization_id, reason, policy_version_id) VALUES (?, ?, ?)", org, reason, versionId);
    }

    private void audit(long org, long policyId, String type, long userId, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'POLICY', ?, ?, 'USER', ?, ?)""", org, policyId, type, userId, reason == null ? null : reason.substring(0, Math.min(300, reason.length())));
    }

    // ---- 보기 ----

    public List<Map<String, Object>> list(long org) {
        Set<Long> indexed = activeVersionIds(org);
        List<Map<String, Object>> out = new ArrayList<>();
        db.query("""
                SELECT d.id, d.code, d.title, d.policy_kind,
                       (SELECT count(*) FROM policy_versions v WHERE v.organization_id = d.organization_id AND v.policy_id = d.id AND v.status = 'DRAFT') AS drafts,
                       e.id AS effective_id, e.version AS effective_version, e.effective_from, e.effective_until
                FROM policy_documents d
                LEFT JOIN LATERAL (SELECT id, version, effective_from, effective_until FROM policy_versions v
                                   WHERE v.organization_id = d.organization_id AND v.policy_id = d.id AND v.status = 'APPROVED'
                                     AND v.effective_from <= now() AND (v.effective_until IS NULL OR v.effective_until > now())
                                   ORDER BY v.version DESC LIMIT 1) e ON TRUE
                WHERE d.organization_id = ? ORDER BY d.id""", rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", Long.toString(rs.getLong("id")));
            row.put("code", rs.getString("code"));
            row.put("title", rs.getString("title"));
            row.put("kind", rs.getString("policy_kind"));
            row.put("approverRole", APPROVER.get(rs.getString("policy_kind")));
            row.put("drafts", rs.getInt("drafts"));
            long effective = rs.getLong("effective_id");
            boolean has = !rs.wasNull();
            row.put("effectiveVersion", has ? rs.getInt("effective_version") : null);
            row.put("effectiveFrom", has ? rs.getTimestamp("effective_from").toInstant().toString() : null);
            row.put("effectiveUntil", has && rs.getTimestamp("effective_until") != null ? rs.getTimestamp("effective_until").toInstant().toString() : null);
            row.put("searchable", has && indexed.contains(effective));
            out.add(row);
        }, org);
        return out;
    }

    public Map<String, Object> detail(long org, long policyId) {
        List<Map<String, Object>> doc = db.queryForList("SELECT id, code, title, policy_kind FROM policy_documents WHERE organization_id = ? AND id = ?", org, policyId);
        if (doc.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", Long.toString(policyId));
        out.put("code", doc.get(0).get("code"));
        out.put("title", doc.get(0).get("title"));
        out.put("kind", doc.get(0).get("policy_kind"));
        out.put("approverRole", APPROVER.get((String) doc.get(0).get("policy_kind")));
        out.put("versions", versions(org, policyId));
        return out;
    }

    List<Map<String, Object>> versions(long org, long policyId) {
        Set<Long> indexed = activeVersionIds(org);
        List<Map<String, Object>> out = new ArrayList<>();
        db.query("""
                SELECT v.id, v.version, v.status, v.effective_from, v.effective_until, v.body, v.created_at, v.decided_at, v.decision_reason, v.retired_at,
                       a.display_name AS author, b.display_name AS decider,
                       (v.status = 'APPROVED' AND v.effective_from <= now() AND (v.effective_until IS NULL OR v.effective_until > now())) AS in_force
                FROM policy_versions v LEFT JOIN users a ON a.id = v.created_by LEFT JOIN users b ON b.id = v.decided_by
                WHERE v.organization_id = ? AND v.policy_id = ? ORDER BY v.version DESC""", rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            long id = rs.getLong("id");
            row.put("id", Long.toString(id));
            row.put("version", rs.getInt("version"));
            row.put("status", rs.getString("status"));
            row.put("effectiveFrom", rs.getTimestamp("effective_from").toInstant().toString());
            row.put("effectiveUntil", rs.getTimestamp("effective_until") == null ? null : rs.getTimestamp("effective_until").toInstant().toString());
            row.put("inForce", rs.getBoolean("in_force"));
            row.put("searchable", indexed.contains(id));
            row.put("body", rs.getString("body"));
            row.put("author", rs.getString("author"));
            row.put("decider", rs.getString("decider"));
            row.put("decisionReason", rs.getString("decision_reason"));
            row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            row.put("decidedAt", rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant().toString());
            row.put("retiredAt", rs.getTimestamp("retired_at") == null ? null : rs.getTimestamp("retired_at").toInstant().toString());
            out.add(row);
        }, org, policyId);
        return out;
    }

    /** 승인함: 이 직원이 결정할 수 있는 초안(같은 유형 승인자, 자기 작성 제외)과 비교할 지금 승인 판 원문·시행 범위. */
    public List<Map<String, Object>> pendingFor(long org, long userId, String role) {
        List<Map<String, Object>> out = new ArrayList<>();
        db.query("""
                SELECT d.id AS policy_id, d.title, d.policy_kind, v.id, v.version, v.body, v.effective_from, v.effective_until, v.created_at,
                       a.display_name AS author, (v.created_by = ?) AS mine,
                       p.version AS prev_version, p.body AS prev_body, p.effective_from AS prev_from, p.effective_until AS prev_until
                FROM policy_versions v JOIN policy_documents d ON d.organization_id = v.organization_id AND d.id = v.policy_id
                LEFT JOIN users a ON a.id = v.created_by
                LEFT JOIN LATERAL (SELECT version, body, effective_from, effective_until FROM policy_versions p
                                   WHERE p.organization_id = v.organization_id AND p.policy_id = v.policy_id AND p.status = 'APPROVED'
                                   ORDER BY p.version DESC LIMIT 1) p ON TRUE
                WHERE v.organization_id = ? AND v.status = 'DRAFT' ORDER BY v.created_at""", rs -> {
            if (!APPROVER.get(rs.getString("policy_kind")).equals(role)) return;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("policyId", Long.toString(rs.getLong("policy_id")));
            row.put("title", rs.getString("title"));
            row.put("kind", rs.getString("policy_kind"));
            row.put("versionId", Long.toString(rs.getLong("id")));
            row.put("version", rs.getInt("version"));
            row.put("body", rs.getString("body"));
            row.put("effectiveFrom", rs.getTimestamp("effective_from").toInstant().toString());
            row.put("effectiveUntil", rs.getTimestamp("effective_until") == null ? null : rs.getTimestamp("effective_until").toInstant().toString());
            row.put("author", rs.getString("author"));
            row.put("mine", rs.getBoolean("mine"));
            row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            int prev = rs.getInt("prev_version");
            if (!rs.wasNull()) {
                Map<String, Object> before = new LinkedHashMap<>();
                before.put("version", prev);
                before.put("body", rs.getString("prev_body"));
                before.put("effectiveFrom", rs.getTimestamp("prev_from").toInstant().toString());
                before.put("effectiveUntil", rs.getTimestamp("prev_until") == null ? null : rs.getTimestamp("prev_until").toInstant().toString());
                row.put("before", before);
            } else {
                row.put("before", null);
            }
            out.add(row);
        }, userId, org);
        return out;
    }

    // ---- 색인 상태·발행 ----

    Set<Long> activeVersionIds(long org) {
        List<Set<Long>> found = db.query("""
                SELECT g.policy_version_ids FROM policy_index_active a
                JOIN policy_index_generations g ON g.organization_id = a.organization_id AND g.generation_id = a.generation_id
                WHERE a.organization_id = ?""", (rs, n) -> ids(rs.getArray(1)), org);
        return found.isEmpty() ? Set.of() : found.get(0);
    }

    Set<Long> effectiveVersionIds(long org) {
        return new TreeSet<>(db.queryForList("""
                SELECT id FROM policy_versions WHERE organization_id = ? AND status = 'APPROVED' AND effective_from <= now()
                  AND (effective_until IS NULL OR effective_until > now())""", Long.class, org));
    }

    private static Set<Long> ids(Array array) throws SQLException {
        Set<Long> out = new TreeSet<>();
        if (array == null) return out;
        for (Object o : (Object[]) array.getArray()) out.add(((Number) o).longValue());
        return out;
    }

    public Map<String, Object> indexStatus(long org) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<Long> active = activeVersionIds(org);
        Set<Long> effective = effectiveVersionIds(org);
        out.put("activeGenerationId", generations.active(org).orElse(null));
        out.put("activeVersionIds", active.stream().map(String::valueOf).toList());
        out.put("effectiveVersionIds", effective.stream().map(String::valueOf).toList());
        // 늦음: 지금 유효한 집합과 사용 중 판의 입력이 다름(새 승인·폐기·시행·만료가 아직 판에 없음). 정책 없음과 다르다.
        out.put("behind", !active.equals(effective));
        out.put("pendingRequests", db.queryForObject("SELECT count(*) FROM policy_index_requests WHERE organization_id = ? AND status = 'PENDING'", Integer.class, org));
        List<Map<String, Object>> recent = new ArrayList<>();
        db.query("""
                SELECT generation_id, status, failure_code, document_count, created_at, decided_at FROM policy_index_generations
                WHERE organization_id = ? ORDER BY id DESC LIMIT 5""", rs -> {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("generationId", rs.getString("generation_id"));
            g.put("status", rs.getString("status"));
            g.put("failureCode", rs.getString("failure_code"));
            g.put("documentCount", rs.getInt("document_count"));
            g.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            g.put("decidedAt", rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant().toString());
            recent.add(g);
        }, org);
        out.put("generations", recent);
        List<Map<String, Object>> requests = new ArrayList<>();
        db.query("""
                SELECT id, reason, status, generation_id, result, failure_code, requested_at, processed_at FROM policy_index_requests
                WHERE organization_id = ? ORDER BY id DESC LIMIT 5""", rs -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", Long.toString(rs.getLong("id")));
            r.put("reason", rs.getString("reason"));
            r.put("status", rs.getString("status"));
            r.put("generationId", rs.getString("generation_id"));
            r.put("result", rs.getString("result"));
            r.put("failureCode", rs.getString("failure_code"));
            r.put("requestedAt", rs.getTimestamp("requested_at").toInstant().toString());
            r.put("processedAt", rs.getTimestamp("processed_at") == null ? null : rs.getTimestamp("processed_at").toInstant().toString());
            requests.add(r);
        }, org);
        out.put("requests", requests);
        return out;
    }

    /** 시행·만료 시각 도달로 유효 집합이 사용 중 판과 달라졌으면 발행 요청을 만든다(대기 요청이 있거나 방금 실패했으면 만들지 않음). */
    public boolean enqueueIfChanged(long org) {
        if (activeVersionIds(org).equals(effectiveVersionIds(org)) && generations.active(org).isPresent()) return false;
        if (effectiveVersionIds(org).isEmpty() && generations.active(org).isEmpty()) return false;
        Integer blocking = db.queryForObject("""
                SELECT count(*) FROM policy_index_requests WHERE organization_id = ?
                  AND (status = 'PENDING' OR (status = 'FAILED' AND processed_at > now() - make_interval(secs => ?)))""", Integer.class, org, RETRY_AFTER_SECONDS);
        if (blocking != null && blocking > 0) return false;
        request(org, "EFFECTIVE_SET_CHANGED", null);
        return true;
    }

    public record Processed(int requests, PolicyIndexGenerations.Outcome outcome) {}

    /** 대기 요청을 한 번의 판 빌드로 처리한다. 같은 요청을 두 곳에서 처리해도 사용 중 판 교체는 직전 판 비교로 한 번만 성공한다. */
    public Processed process(long org, PolicyIndexGenerations.Builder builder) {
        Long upTo = db.queryForObject("SELECT max(id) FROM policy_index_requests WHERE organization_id = ? AND status = 'PENDING'", Long.class, org);
        if (upTo == null) return new Processed(0, null);
        PolicyIndexGenerations.Outcome outcome = generations.rebuild(org, builder);
        boolean failed = outcome.result() == PolicyIndexGenerations.Result.FAILED;
        int n = db.update("""
                UPDATE policy_index_requests SET status = ?, generation_id = ?, result = ?, failure_code = ?, processed_at = now()
                WHERE organization_id = ? AND status = 'PENDING' AND id <= ?""", failed ? "FAILED" : "DONE", outcome.generationId(), outcome.result().name(),
                outcome.failureCode() == null && failed ? "UNKNOWN" : outcome.failureCode(), org, upTo);
        return new Processed(n, outcome);
    }
}
