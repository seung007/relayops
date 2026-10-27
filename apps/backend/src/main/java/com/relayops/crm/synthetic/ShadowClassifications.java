package com.relayops.crm.synthetic;

import com.relayops.crm.cstype.TypeSuggestions;
import io.micrometer.core.instrument.Metrics;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 상담 유형 그림자 실행(5부 3장 "Java 쪽 예측·확정 기록", 합성 설정). 고객 글이 있는데 현재 원천 판의 예측이 없는 상담을 로컬 Python으로 분류해 기록만 한다.
 * 모델 단계(SHADOW·SUGGEST)는 바꾸지 않고, 처리 경로·권한·자동 발송도 바꾸지 않는다. 실패는 기록 없이 넘어간다(기존 경로 = 사람 판단).
 */
@Service
@Profile(CrmSynthetic.WITH_F0_CRM)
public class ShadowClassifications {
    static final int LIMIT = 200;
    private final JdbcTemplate db;
    private final TypeSuggestions suggestions;
    private final LocalPythonClient python;

    public ShadowClassifications(JdbcTemplate db, TypeSuggestions suggestions, LocalPythonClient python) {
        this.db = db;
        this.suggestions = suggestions;
        this.python = python;
    }

    public Map<TypeSuggestions.Result, Integer> runOnce(long organizationId) {
        List<Long> conversations = db.queryForList("""
                SELECT c.id FROM conversations c
                WHERE c.organization_id = ? AND EXISTS (SELECT 1 FROM messages m WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                        AND m.sender_type = 'CUSTOMER' AND NOT m.is_internal AND m.deleted_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM ml_predictions p WHERE p.organization_id = c.organization_id AND p.conversation_id = c.id
                        AND p.source_revision = (SELECT max(m.id) FROM messages m WHERE m.organization_id = c.organization_id AND m.conversation_id = c.id
                            AND m.sender_type = 'CUSTOMER' AND NOT m.is_internal AND m.deleted_at IS NULL))
                ORDER BY c.id LIMIT ?""", Long.class, organizationId, LIMIT);
        Map<TypeSuggestions.Result, Integer> counts = new EnumMap<>(TypeSuggestions.Result.class);
        for (Long conversation : conversations) {
            TypeSuggestions.Result result = suggestions.suggest(organizationId, conversation, python).result();
            counts.merge(result, 1, Integer::sum);
            // 그림자 예측 저장 결과(STORED·CLASSIFIER_FAILED 등, 정해진 값만). 정답 자료가 없어 정확도는 내지 않는다(관측 R5)
            Metrics.counter("relayops.ml.shadow.results", "result", result.name()).increment();
        }
        return counts;
    }
}
