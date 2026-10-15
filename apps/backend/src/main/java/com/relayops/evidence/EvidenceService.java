package com.relayops.evidence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 근거 자료(구현 단계 5b 일부, 설계 v6 D50, CONTRACTS 10.8.4 P5). 사람 등록만, 외부 4유형만.
 * 외부 수치는 주장 글로만 저장하고 예상 효과·결과 값으로 복사하지 않는다(AC-VOC-14).
 */
@Service
public class EvidenceService {
    static final Set<String> EXTERNAL = Set.of("OFFICIAL_SOURCE", "BENCHMARK", "SIMILAR_CASE", "VENDOR_CASE");
    static final Set<String> INTERNAL = Set.of("INTERNAL_CASE", "INTERNAL_METRIC", "POLICY");
    static final List<String> FOUR = List.of("similarities", "differences", "sideEffects", "limitations");

    private final JdbcTemplate db;
    private final ObjectMapper json;

    public EvidenceService(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public Map<String, Object> register(long org, long actorId, JsonNode body) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty() || "AGENT".equals(roles.get(0))) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "근거 자료 등록 권한이 없습니다.");
        String type = text(body, "type");
        if (INTERNAL.contains(type)) return registerInternal(org, actorId, type, body);
        if (!EXTERNAL.contains(type)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EVIDENCE_TYPE_NOT_AVAILABLE", "근거 유형 값이 올바르지 않습니다(7유형).");
        }
        for (String f : List.of("title", "url", "collectedAt", "claim", "applicability")) {
            if (text(body, f) == null) throw new ApiException(HttpStatus.BAD_REQUEST, "EVIDENCE_FIELD_REQUIRED", f + "가 필요합니다.");
        }
        boolean unknown = body.path("publishedAtUnknown").asBoolean(false);
        String published = text(body, "publishedAt");
        if (unknown == (published != null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EVIDENCE_FIELD_REQUIRED", "게시일 또는 publishedAtUnknown = true가 필요합니다.");
        }
        Map<String, String> four = new LinkedHashMap<>();
        for (String f : FOUR) {
            JsonNode node = body.get(f);
            if (node == null || !node.isObject()) throw new ApiException(HttpStatus.BAD_REQUEST, "EVIDENCE_FIELD_REQUIRED", f + "가 필요합니다(text는 비워도 됨).");
            String t = node.path("text").isTextual() ? node.path("text").asText().trim() : "";
            String status = t.isEmpty() ? "UNVERIFIED" : node.path("status").asText("UNVERIFIED");
            if (!Set.of("UNVERIFIED", "VERIFIED").contains(status)) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS", "status는 UNVERIFIED·VERIFIED입니다.");
            ObjectNode cell = json.createObjectNode().put("text", t).put("status", status);
            four.put(f, cell.toString());
        }
        Long id = db.queryForObject("""
                INSERT INTO evidence_items(organization_id, evidence_type, title, url, collected_at, published_at, published_at_unknown, claim, applicability,
                    similarities, differences, side_effects, limitations, created_by)
                VALUES (?,?,?,?,?,?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),CAST(? AS jsonb),CAST(? AS jsonb),?) RETURNING id""", Long.class,
                org, type, text(body, "title"), text(body, "url"), ts(text(body, "collectedAt")), published == null ? null : ts(published), unknown,
                text(body, "claim"), text(body, "applicability"), four.get("similarities"), four.get("differences"), four.get("sideEffects"),
                four.get("limitations"), actorId);
        return view(org, id);
    }

    /** 내부 유형은 내부 참조(Case·지표·정책 버전) 하나가 필수(D50). 외부 4칸은 쓰지 않는다. */
    private Map<String, Object> registerInternal(long org, long actorId, String type, JsonNode body) {
        if (text(body, "title") == null || text(body, "claim") == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EVIDENCE_FIELD_REQUIRED", "title·claim이 필요합니다.");
        }
        Long conversation = null, policy = null;
        String metric = null;
        switch (type) {
            case "INTERNAL_CASE" -> {
                conversation = body.path("internalConversationId").isNumber() ? body.path("internalConversationId").asLong() : null;
                Integer n = conversation == null ? 0 : db.queryForObject("SELECT count(*) FROM conversations WHERE organization_id=? AND id=?", Integer.class, org, conversation);
                if (n == null || n == 0) throw new ApiException(HttpStatus.BAD_REQUEST, "INTERNAL_REF_REQUIRED", "있는 Case 번호(internalConversationId)가 필요합니다.");
            }
            case "INTERNAL_METRIC" -> {
                metric = text(body, "internalMetricCode");
                if (metric == null) throw new ApiException(HttpStatus.BAD_REQUEST, "INTERNAL_REF_REQUIRED", "지표 코드(internalMetricCode)가 필요합니다.");
            }
            default -> {
                policy = body.path("policyVersionId").isNumber() ? body.path("policyVersionId").asLong() : null;
                Integer n = policy == null ? 0 : db.queryForObject("SELECT count(*) FROM policy_versions WHERE organization_id=? AND id=?", Integer.class, org, policy);
                if (n == null || n == 0) throw new ApiException(HttpStatus.BAD_REQUEST, "INTERNAL_REF_REQUIRED", "있는 정책 버전(policyVersionId)이 필요합니다.");
            }
        }
        Long id = db.queryForObject("""
                INSERT INTO evidence_items(organization_id, evidence_type, title, url, collected_at, published_at_unknown, claim, applicability,
                    internal_conversation_id, internal_metric_code, policy_version_id, created_by)
                VALUES (?,?,?,?,now(),true,?,?,?,?,?,?) RETURNING id""", Long.class, org, type, text(body, "title"), text(body, "url"),
                text(body, "claim"), text(body, "applicability"), conversation, metric, policy, actorId);
        return view(org, id);
    }

    public Map<String, Object> list(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : db.queryForList("SELECT id FROM evidence_items WHERE organization_id=? ORDER BY id DESC", Long.class, org)) items.add(view(org, id));
        return Map.of("items", items);
    }

    /** 근거 자료 한 건의 응답 모양. 근거 자료 목록과 개선 보고서 7칸이 같은 모양을 쓴다(CONTRACTS 10.8.13). */
    public Map<String, Object> view(long org, long id) {
        Map<String, Object> r = db.queryForMap("SELECT * FROM evidence_items WHERE organization_id=? AND id=?", org, id);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("evidenceId", r.get("id"));
        v.put("type", r.get("evidence_type"));
        v.put("title", r.get("title"));
        v.put("url", r.get("url"));
        v.put("collectedAt", r.get("collected_at") == null ? null : ((Timestamp) r.get("collected_at")).toInstant().toString());
        v.put("publishedAt", r.get("published_at") == null ? null : ((Timestamp) r.get("published_at")).toInstant().toString());
        v.put("publishedAtUnknown", r.get("published_at_unknown"));
        v.put("claim", r.get("claim"));
        v.put("applicability", r.get("applicability"));
        v.put("similarities", read(r.get("similarities")));
        v.put("differences", read(r.get("differences")));
        v.put("sideEffects", read(r.get("side_effects")));
        v.put("limitations", read(r.get("limitations")));
        v.put("internalConversationId", r.get("internal_conversation_id"));
        v.put("internalMetricCode", r.get("internal_metric_code"));
        v.put("policyVersionId", r.get("policy_version_id"));
        return v;
    }

    private JsonNode read(Object pg) {
        if (pg == null) return null;
        try {
            return json.readTree(pg.toString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode n = body.get(field);
        return n == null || !n.isTextual() || n.asText().isBlank() ? null : n.asText();
    }

    private static Timestamp ts(String value) {
        try {
            return Timestamp.from(OffsetDateTime.parse(value).toInstant());
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE", "날짜 형식이 올바르지 않습니다.");
        }
    }
}
