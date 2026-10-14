package com.relayops.voc;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 안전 표현 검토 기록(설계 v6 D21). 원천 전문에 CRITICAL 사전을 제외 규칙 없이 적용한 일치를 원천 수집·분석 때 남긴다.
 * 목록 조회는 읽기만 한다. 같은 위치·사전 버전은 한 번만 남는다(멱등).
 */
@Component
public class SafetyFlagRecorder {
    private final JdbcTemplate db;
    private final VocAxes axes;

    public SafetyFlagRecorder(JdbcTemplate db, VocAxes axes) {
        this.db = db;
        this.axes = axes;
    }

    public int record(long org, long sourceId, String text) {
        int created = 0;
        for (VocAxes.Match m : axes.criticalMatches(text)) {
            created += db.update("""
                    INSERT INTO voc_safety_flags(organization_id, source_id, expression, span_start, span_end, dictionary_version)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, org, sourceId, m.expression(), m.start(), m.end(), axes.dictionaryVersion());
        }
        return created;
    }

    /** 사전 버전이 바뀌었거나 V16 전에 수집한 원천의 빠진 기록을 채운다(기동 때, 멱등). */
    public int backfill() {
        int created = 0;
        for (var row : db.queryForList("""
                SELECT s.id, s.organization_id, s.original_text FROM voc_sources s
                WHERE NOT EXISTS (SELECT 1 FROM voc_safety_flags f WHERE f.organization_id=s.organization_id AND f.source_id=s.id
                                    AND f.dictionary_version=?)
                ORDER BY s.id
                """, axes.dictionaryVersion())) {
            created += record(((Number) row.get("organization_id")).longValue(), ((Number) row.get("id")).longValue(),
                    (String) row.get("original_text"));
        }
        return created;
    }
}
