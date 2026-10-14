package com.relayops.improvement;

import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.voc.VocService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.*;

/**
 * 계보(설계 v6 D49, AC-VOC-26): 결과 → 과제 → 제안 → Issue → 근거 조각 → VOC 원천 → 원천 레코드·주문, 반대 방향도.
 * 연결 테이블(issue_observation_links 등)의 외래 키만 따라간다. 기획자에게는 가린 발췌(10.4).
 */
@Service
public class LineageService {
    private final JdbcTemplate db;
    private final VocService voc;

    public LineageService(JdbcTemplate db, VocService voc) {
        this.db = db;
        this.voc = voc;
    }

    public Map<String, Object> lineage(long org, long actorId, String from, long id) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty() || "AGENT".equals(roles.get(0))) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "계보는 상담사가 볼 수 없습니다.");
        boolean masked = "PLANNER".equals(roles.get(0));
        Set<Long> issues = new TreeSet<>();
        switch (from == null ? "" : from) {
            case "OUTCOME" -> issues.addAll(db.queryForList("""
                    SELECT p.issue_id FROM improvement_outcomes o JOIN improvement_actions a ON a.id=o.action_id JOIN improvement_proposals p ON p.id=a.proposal_id
                    WHERE o.organization_id=? AND o.id=?""", Long.class, org, id));
            case "ISSUE" -> issues.addAll(db.queryForList("SELECT id FROM issues WHERE organization_id=? AND id=?", Long.class, org, id));
            case "SOURCE_RECORD" -> issues.addAll(db.queryForList("""
                    SELECT DISTINCT l.issue_id FROM voc_sources s JOIN issue_observation_links l ON l.source_id=s.id
                    WHERE s.organization_id=? AND s.source_customer_record_id=?""", Long.class, org, id));
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LINEAGE_FROM", "from은 OUTCOME·ISSUE·SOURCE_RECORD입니다.");
        }
        if (issues.isEmpty() && !"SOURCE_RECORD".equals(from)) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "시작점을 찾을 수 없습니다.");
        Long[] ids = issues.toArray(Long[]::new);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("from", from);
        view.put("id", id);
        view.put("outcomes", db.query("""
                SELECT o.id, o.action_id, o.as_of FROM improvement_outcomes o JOIN improvement_actions a ON a.id=o.action_id
                JOIN improvement_proposals p ON p.id=a.proposal_id WHERE p.organization_id=? AND p.issue_id = ANY(?) ORDER BY o.id""",
                (rs, n) -> Map.of("outcomeId", rs.getLong(1), "actionId", rs.getLong(2), "asOf", rs.getTimestamp(3).toInstant().toString()), org, ids));
        view.put("actions", db.query("""
                SELECT a.id, a.proposal_id, a.status FROM improvement_actions a JOIN improvement_proposals p ON p.id=a.proposal_id
                WHERE p.organization_id=? AND p.issue_id = ANY(?) ORDER BY a.id""",
                (rs, n) -> Map.of("actionId", rs.getLong(1), "proposalId", rs.getLong(2), "status", rs.getString(3)), org, ids));
        view.put("proposals", db.query("SELECT id, issue_id, status FROM improvement_proposals WHERE organization_id=? AND issue_id = ANY(?) ORDER BY id",
                (rs, n) -> Map.of("proposalId", rs.getLong(1), "issueId", rs.getLong(2), "status", rs.getString(3)), org, ids));
        view.put("issues", db.query("SELECT id, title, status FROM issues WHERE organization_id=? AND id = ANY(?) ORDER BY id",
                (rs, n) -> Map.of("issueId", rs.getLong(1), "title", rs.getString(2), "status", rs.getString(3)), org, ids));
        List<Map<String, Object>> observations = db.query("""
                SELECT DISTINCT l.observation_id, l.source_id, l.issue_id, o.quote FROM issue_observation_links l JOIN voc_observations o ON o.id=l.observation_id
                WHERE l.organization_id=? AND l.issue_id = ANY(?) ORDER BY l.observation_id""", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("observationId", rs.getLong(1));
            m.put("sourceId", rs.getLong(2));
            m.put("issueId", rs.getLong(3));
            m.put("quote", masked ? voc.maskText(org, rs.getLong(2), rs.getString(4)) : rs.getString(4));
            return m;
        }, org, ids);
        view.put("observations", observations);
        view.put("sources", db.query("""
                SELECT DISTINCT s.id, s.source_type, s.occurred_at, s.order_id, s.source_customer_record_id FROM voc_sources s
                JOIN issue_observation_links l ON l.source_id=s.id WHERE l.organization_id=? AND l.issue_id = ANY(?) ORDER BY s.id""", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceId", rs.getLong(1));
            m.put("sourceType", rs.getString(2));
            m.put("occurredAt", rs.getTimestamp(3).toInstant().toString());
            m.put("orderId", rs.getObject(4));
            m.put("sourceRecordId", rs.getObject(5));
            return m;
        }, org, ids));
        view.put("sourceRecords", db.query("""
                SELECT DISTINCT r.id, r.source_system, r.source_customer_id FROM voc_sources s JOIN issue_observation_links l ON l.source_id=s.id
                JOIN source_customer_records r ON r.id=s.source_customer_record_id WHERE l.organization_id=? AND l.issue_id = ANY(?) ORDER BY r.id""",
                (rs, n) -> Map.of("recordId", rs.getLong(1), "sourceSystem", rs.getString(2), "sourceCustomerId", rs.getString(3)), org, ids));
        view.put("orders", db.query("""
                SELECT DISTINCT o.id, o.order_number FROM voc_sources s JOIN issue_observation_links l ON l.source_id=s.id JOIN orders o ON o.id=s.order_id
                WHERE l.organization_id=? AND l.issue_id = ANY(?) ORDER BY o.id""",
                (rs, n) -> Map.of("orderId", rs.getLong(1), "orderNumber", rs.getString(2)), org, ids));
        view.put("masked", masked);
        return view;
    }
}
