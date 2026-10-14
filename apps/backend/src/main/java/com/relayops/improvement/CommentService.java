package com.relayops.improvement;

import com.relayops.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 작업 의견(설계 v6 D45, 10.4 "작업 의견(댓글) 작성", 10.8.4 P4 받는 쪽 대신 기록). 추가만 한다. */
@Service
public class CommentService {
    static final Set<String> TYPES = Set.of("ISSUE", "PROPOSAL", "ACTION");

    private final JdbcTemplate db;

    public CommentService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> create(long org, long actorId, String targetType, Long targetId, String body, String onBehalfOfTarget) {
        String role = role(org, actorId);
        if (!TYPES.contains(targetType) || targetId == null) bad("INVALID_TARGET_TYPE", "targetType은 ISSUE·PROPOSAL·ACTION이고 targetId가 필요합니다.");
        // 10.4: 팀장·CS/CX 관리자·기획자는 모든 대상, 상담사는 제안에만
        if ("AGENT".equals(role) && !"PROPOSAL".equals(targetType)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "상담사는 개선 제안에만 작업 의견을 남길 수 있습니다.");
        }
        if (body == null || body.isBlank() || body.length() > 4000) bad("COMMENT_BODY_REQUIRED", "작업 의견 내용이 필요합니다(4000자 이하).");
        if (onBehalfOfTarget != null && !ImprovementService.TARGETS.contains(onBehalfOfTarget)) bad("INVALID_TARGET", "반영 대상 값이 올바르지 않습니다.");
        String table = switch (targetType) { case "ISSUE" -> "issues"; case "PROPOSAL" -> "improvement_proposals"; default -> "improvement_actions"; };
        Integer exists = db.queryForObject("SELECT count(*) FROM " + table + " WHERE organization_id=? AND id=?", Integer.class, org, targetId);
        if (exists == null || exists == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "대상을 찾을 수 없습니다.");
        Long id = db.queryForObject("""
                INSERT INTO comments(organization_id, target_type, issue_id, proposal_id, action_id, body, on_behalf_of_target, author_id)
                VALUES (?,?,?,?,?,?,?,?) RETURNING id""", Long.class, org, targetType,
                "ISSUE".equals(targetType) ? targetId : null, "PROPOSAL".equals(targetType) ? targetId : null,
                "ACTION".equals(targetType) ? targetId : null, body.trim(), onBehalfOfTarget, actorId);
        return view(org, id);
    }

    public Map<String, Object> list(long org, long actorId, String targetType, long targetId) {
        role(org, actorId);
        if (!TYPES.contains(targetType)) bad("INVALID_TARGET_TYPE", "targetType은 ISSUE·PROPOSAL·ACTION입니다.");
        String column = switch (targetType) { case "ISSUE" -> "issue_id"; case "PROPOSAL" -> "proposal_id"; default -> "action_id"; };
        List<Map<String, Object>> items = db.queryForList("SELECT id FROM comments WHERE organization_id=? AND target_type=? AND " + column + "=? ORDER BY id",
                org, targetType, targetId).stream().map(r -> view(org, ((Number) r.get("id")).longValue())).toList();
        return Map.of("items", items, "total", items.size());
    }

    private Map<String, Object> view(long org, long id) {
        Map<String, Object> r = db.queryForMap("""
                SELECT c.*, u.display_name, m.role FROM comments c JOIN users u ON u.id=c.author_id
                LEFT JOIN organization_members m ON m.organization_id=c.organization_id AND m.user_id=c.author_id WHERE c.organization_id=? AND c.id=?""", org, id);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("commentId", r.get("id"));
        v.put("targetType", r.get("target_type"));
        v.put("body", r.get("body"));
        v.put("author", r.get("display_name"));
        v.put("authorRole", r.get("role"));
        v.put("onBehalfOfTarget", r.get("on_behalf_of_target"));
        v.put("createdAt", ((java.sql.Timestamp) r.get("created_at")).toInstant().toString());
        return v;
    }

    private String role(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        return roles.get(0);
    }

    private static void bad(String code, String message) {
        throw new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
