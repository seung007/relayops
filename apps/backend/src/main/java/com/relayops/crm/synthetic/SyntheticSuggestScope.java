package com.relayops.crm.synthetic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.cstype.TypeSuggestions;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 합성 데모의 회사 단위 제안 범위(설계서 5부 3장). 합성·시연 회사만 있는 DB에서만 뜨는 설정이라({@link SyntheticEnvironmentGuard}) 실제 회사의 자동 승격이 아니다.
 * 운영 관리자가 사유를 남기고, 바꾸는 순간 Python 묶음의 저장된 평가 요약(합성 시험 분할)을 함께 기록한다. 시험 데이터에 맞춰 다시 조정하지 않는다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
public class SyntheticSuggestScope implements TypeSuggestions.StageScope {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public SyntheticSuggestScope(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    private Optional<Map<String, Object>> latest(long organizationId, String modelVersion) {
        return db.queryForList("""
                SELECT e.stage, e.reason, e.evaluation::text AS evaluation, e.created_at, u.display_name AS changed_by FROM ml_model_org_stage_events e
                JOIN users u ON u.id = e.changed_by WHERE e.organization_id = ? AND e.model_version = ? ORDER BY e.id DESC LIMIT 1""",
                organizationId, modelVersion).stream().findFirst();
    }

    @Override
    public Optional<String> stage(long organizationId, String modelVersion) {
        return latest(organizationId, modelVersion).map(row -> (String) row.get("stage"));
    }

    @Override
    public Optional<Map<String, Object>> evaluation(long organizationId, String modelVersion) {
        return latest(organizationId, modelVersion).filter(row -> "SUGGEST".equals(row.get("stage"))).map(row -> read((String) row.get("evaluation")));
    }

    /** 지금 범위와 이력(모델마다). */
    public Map<String, Object> view(long organizationId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> models = db.queryForList("SELECT model_version, stage FROM ml_model_versions WHERE taxonomy_version = ? ORDER BY created_at DESC",
                TypeSuggestions.TAXONOMY);
        List<Map<String, Object>> rows = models.stream().map(m -> {
            String model = (String) m.get("model_version");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("modelVersion", model);
            row.put("globalStage", m.get("stage"));
            Optional<Map<String, Object>> last = latest(organizationId, model);
            row.put("organizationStage", last.map(l -> l.get("stage")).orElse(m.get("stage")));
            row.put("reason", last.map(l -> l.get("reason")).orElse(null));
            row.put("changedBy", last.map(l -> l.get("changed_by")).orElse(null));
            row.put("changedAt", last.map(l -> ((java.sql.Timestamp) l.get("created_at")).toInstant().toString()).orElse(null));
            row.put("evaluation", last.map(l -> read((String) l.get("evaluation"))).orElse(null));
            return row;
        }).toList();
        out.put("synthetic", true);
        out.put("models", rows);
        return out;
    }

    /** 회사 범위 바꾸기. 전체 단계가 BLOCKED이거나 평가 요약의 모델 판이 다르면 거절한다. */
    public String change(long organizationId, long userId, String modelVersion, String stage, String reason, JsonNode evaluation) {
        List<String> global = db.queryForList("SELECT stage FROM ml_model_versions WHERE model_version = ? AND taxonomy_version = ?", String.class,
                modelVersion, TypeSuggestions.TAXONOMY);
        if (global.isEmpty()) return "MODEL_NOT_FOUND";
        if ("BLOCKED".equals(global.get(0))) return "MODEL_BLOCKED";
        if ("SUGGEST".equals(stage) && (evaluation == null || !modelVersion.equals(evaluation.path("modelVersion").asText())
                || !evaluation.path("synthetic").asBoolean())) {
            return "EVALUATION_MISMATCH";
        }
        try {
            db.update("""
                    INSERT INTO ml_model_org_stage_events(organization_id, model_version, stage, changed_by, reason, evaluation) VALUES (?, ?, ?, ?, ?, ?::jsonb)""",
                    organizationId, modelVersion, stage, userId, reason, json.writeValueAsString(evaluation == null ? Map.of() : evaluation));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'ML_MODEL_SCOPE', ?, ?, 'USER', ?, ?)""", organizationId, organizationId, "ML_SCOPE_" + stage, userId,
                modelVersion + " · " + reason.substring(0, Math.min(200, reason.length())));
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String text) {
        try {
            return json.readValue(text, Map.class);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }
}
