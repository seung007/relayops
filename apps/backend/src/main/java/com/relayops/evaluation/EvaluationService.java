package com.relayops.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.voc.VocService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.*;

/**
 * 평가 환류(설계 v6 D51, FR-218, AC-VOC-25·28). 후보 = VOC 원천 단위(가린 원문). 교정·사람 추가가 있는 원천과
 * AI 평가 과제의 근거 원천이 후보가 된다. 사람이 원천 전체 정답을 승인한 후보만 평가셋 버전이 되고,
 * 내보내기는 고객 의견 평가 하네스(--cases)의 입력 형식이다. 승인 전에는 어떤 평가셋에도 없다.
 */
@Service
public class EvaluationService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final VocService voc;
    private final ObjectMapper json;

    public EvaluationService(JdbcTemplate db, TransactionTemplate tx, VocService voc, ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.voc = voc;
        this.json = json;
    }

    /** 후보 생성(멱등): 교정(RELABEL·DISMISS)·사람 추가가 있는 원천, 완료된 AI 평가 과제의 근거 원천. */
    void sync(long org) {
        db.update("""
                INSERT INTO evaluation_case_candidates(organization_id, source_id, reason)
                SELECT DISTINCT o.organization_id, o.source_id, 'CORRECTION' FROM classification_corrections c JOIN voc_observations o ON o.id=c.observation_id
                WHERE o.organization_id=? AND c.correction_type IN ('RELABEL','DISMISS') ON CONFLICT DO NOTHING""", org);
        db.update("""
                INSERT INTO evaluation_case_candidates(organization_id, source_id, reason)
                SELECT DISTINCT o.organization_id, o.source_id, 'HUMAN_ADDITION' FROM voc_observations o
                WHERE o.organization_id=? AND o.origin='HUMAN' ON CONFLICT DO NOTHING""", org);
        db.update("""
                INSERT INTO evaluation_case_candidates(organization_id, source_id, reason, action_id)
                SELECT DISTINCT a.organization_id, l.source_id, 'AI_EVALUATION_ACTION', a.id FROM improvement_actions a
                JOIN improvement_proposals p ON p.id=a.proposal_id JOIN issue_observation_links l ON l.issue_id=p.issue_id
                WHERE a.organization_id=? AND a.status='COMPLETED' AND (a.primary_target='AI_EVALUATION' OR 'AI_EVALUATION' = ANY(a.secondary_targets))
                ON CONFLICT DO NOTHING""", org);
    }

    /** 목록(출력물 설계 1.3): 생성 오래된 순, 기본은 검토 대기만. 원천의 가린 원문과 현재 조각 전체를 보여 준다. */
    public Map<String, Object> candidates(long org, long actorId, String status) {
        requireDecider(org, actorId);
        sync(org);
        String filter = "DECIDED".equals(status) ? "EXISTS" : "NOT EXISTS";
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : db.queryForList("SELECT c.id, c.source_id, c.reason, c.action_id, c.created_at FROM evaluation_case_candidates c WHERE c.organization_id=? AND "
                + filter + " (SELECT 1 FROM evaluation_candidate_decisions d WHERE d.candidate_id=c.id) ORDER BY c.created_at, c.id LIMIT 200", org)) {
            long source = ((Number) r.get("source_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("candidateId", r.get("id"));
            m.put("sourceId", source);
            m.put("reason", r.get("reason"));
            m.put("actionId", r.get("action_id"));
            m.put("createdAt", ((Timestamp) r.get("created_at")).toInstant().toString());
            Map<String, Object> current = current(org, source);
            m.put("maskedText", current.get("maskedText"));
            m.put("observations", current.get("observations"));
            List<Map<String, Object>> decision = db.queryForList("SELECT decision, reason FROM evaluation_candidate_decisions WHERE candidate_id=?", r.get("id"));
            m.put("decision", decision.isEmpty() ? null : decision.get(0));
            items.add(m);
        }
        return Map.of("items", items, "total", items.size());
    }

    /** 원천의 가린 원문과 현재 값 조각 전체(의견 아님 제외). 인용은 가린 원문의 같은 구간이라 길이가 맞는다(D51). */
    private Map<String, Object> current(long org, long sourceId) {
        String text = db.queryForObject("SELECT original_text FROM voc_sources WHERE organization_id=? AND id=?", String.class, org, sourceId);
        String masked = voc.maskText(org, sourceId, text);
        List<Map<String, Object>> obs = db.query("SELECT cv.span_start, cv.span_end, cv.subject_type, cv.attribute, cv.polarity FROM ("
                + VocService.CURRENT_VALUES + ") cv WHERE cv.organization_id=? AND cv.source_id=? AND NOT cv.dismissed ORDER BY cv.span_start, cv.id", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            int start = rs.getInt(1), end = rs.getInt(2);
            m.put("quote", masked.substring(Math.max(0, start), Math.min(masked.length(), end)));
            m.put("subjectType", rs.getString(3));
            m.put("attribute", rs.getString(4));
            m.put("polarity", rs.getString(5));
            return m;
        }, org, sourceId);
        return Map.of("maskedText", masked, "observations", obs);
    }

    /** 승인 = 사람이 원천 전체 정답을 확인함. 그 시점의 가린 원문과 조각을 결정 행에 고정한다. 반려는 사유 필수. */
    public Map<String, Object> decide(long org, long actorId, long candidateId, String decision, String reason) {
        requireDecider(org, actorId);
        if (!Set.of("APPROVED", "REJECTED").contains(decision)) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION", "decision은 APPROVED·REJECTED입니다.");
        if ("REJECTED".equals(decision) && (reason == null || reason.isBlank())) throw new ApiException(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", "반려 사유가 필요합니다.");
        return tx.execute(s -> {
            List<Long> sources = db.queryForList("SELECT source_id FROM evaluation_case_candidates WHERE organization_id=? AND id=?", Long.class, org, candidateId);
            if (sources.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "평가 후보를 찾을 수 없습니다.");
            Integer done = db.queryForObject("SELECT count(*) FROM evaluation_candidate_decisions WHERE candidate_id=?", Integer.class, candidateId);
            if (done != null && done > 0) throw new ApiException(HttpStatus.CONFLICT, "CANDIDATE_ALREADY_DECIDED", "이미 결정한 평가 후보입니다.");
            Map<String, Object> current = current(org, sources.get(0));
            db.update("""
                    INSERT INTO evaluation_candidate_decisions(organization_id, candidate_id, decision, reason, masked_text, expected, decided_by)
                    VALUES (?,?,?,?,?,CAST(? AS jsonb),?)""", org, candidateId, decision, reason, "APPROVED".equals(decision) ? current.get("maskedText") : null,
                    "APPROVED".equals(decision) ? write(current.get("observations")) : null, actorId);
            return Map.of("candidateId", candidateId, "decision", decision);
        });
    }

    /** 승인된 후보로 평가셋 버전을 만든다. 같은 이름은 409, 승인된 후보가 없으면 409. */
    public Map<String, Object> createSet(long org, long actorId, String label) {
        requireDecider(org, actorId);
        if (label == null || !label.matches("[A-Za-z0-9._-]{1,60}")) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LABEL", "label은 영문·숫자·.-_ 60자 이하입니다.");
        return tx.execute(s -> {
            Integer exists = db.queryForObject("SELECT count(*) FROM evaluation_dataset_versions WHERE organization_id=? AND label=?", Integer.class, org, label);
            if (exists != null && exists > 0) throw new ApiException(HttpStatus.CONFLICT, "EVALUATION_SET_EXISTS", "같은 이름의 평가셋 버전이 있습니다.");
            List<Map<String, Object>> approved = db.queryForList("""
                    SELECT c.id, c.reason, d.masked_text, d.expected::text AS expected FROM evaluation_case_candidates c
                    JOIN evaluation_candidate_decisions d ON d.candidate_id=c.id WHERE c.organization_id=? AND d.decision='APPROVED' ORDER BY c.id""", org);
            if (approved.isEmpty()) throw new ApiException(HttpStatus.CONFLICT, "NO_APPROVED_CANDIDATES", "승인된 평가 후보가 없습니다.");
            Long version = db.queryForObject("INSERT INTO evaluation_dataset_versions(organization_id, label, item_count, created_by) VALUES (?,?,?,?) RETURNING id",
                    Long.class, org, label, approved.size(), actorId);
            for (Map<String, Object> a : approved) {
                ObjectNode c = json.createObjectNode();
                // 하네스 결과 파일은 사례 id를 남기므로 id에 평가셋 버전을 넣어 결과에 버전이 남게 한다(AC-VOC-28)
                c.put("id", label + ":" + a.get("id"));
                c.put("split", "feedback");
                c.put("category", "feedback-" + String.valueOf(a.get("reason")).toLowerCase(Locale.ROOT));
                c.putArray("messages").add((String) a.get("masked_text"));
                c.set("expected", read((String) a.get("expected")));
                c.put("datasetVersion", label);
                db.update("INSERT INTO evaluation_dataset_items(organization_id, version_id, candidate_id, case_body) VALUES (?,?,?,CAST(? AS jsonb))",
                        org, version, a.get("id"), c.toString());
            }
            return Map.of("label", label, "versionId", version, "itemCount", approved.size());
        });
    }

    public Map<String, Object> sets(long org, long actorId) {
        requireDecider(org, actorId);
        return Map.of("items", db.query("SELECT label, item_count, created_at FROM evaluation_dataset_versions WHERE organization_id=? ORDER BY id DESC",
                (rs, n) -> Map.of("label", rs.getString(1), "itemCount", rs.getInt(2), "createdAt", rs.getTimestamp(3).toInstant().toString()), org));
    }

    /** 내보내기: 하네스 `--cases` 입력 형식(JSON 배열). */
    public JsonNode export(long org, long actorId, String label) {
        requireDecider(org, actorId);
        List<String> bodies = db.queryForList("""
                SELECT i.case_body::text FROM evaluation_dataset_items i JOIN evaluation_dataset_versions v ON v.id=i.version_id
                WHERE v.organization_id=? AND v.label=? ORDER BY i.id""", String.class, org, label);
        Integer exists = db.queryForObject("SELECT count(*) FROM evaluation_dataset_versions WHERE organization_id=? AND label=?", Integer.class, org, label);
        if (exists == null || exists == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "평가셋 버전을 찾을 수 없습니다.");
        ArrayNode out = json.createArrayNode();
        bodies.forEach(b -> out.add(read(b)));
        return out;
    }

    /** 10.4: 평가 후보 결정·평가셋은 팀장·CS/CX 관리자. */
    private void requireDecider(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty() || !Set.of("ADMIN", "MANAGER", "CX_MANAGER").contains(roles.get(0))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "평가 후보는 팀장·CS/CX 관리자 업무입니다.");
        }
    }

    private String write(Object v) {
        try { return json.writeValueAsString(v); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private JsonNode read(String text) {
        try { return json.readTree(text); } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
