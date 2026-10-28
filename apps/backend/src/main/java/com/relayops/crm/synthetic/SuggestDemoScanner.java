package com.relayops.crm.synthetic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/**
 * 합성 데모에서 제안 범위를 켠 회사의 새 고객 글을 곧바로 분류한다(하루 한 번 그림자 실행을 기다리지 않음). 예측 기록·늦은 예측 STALE 규칙은
 * 기존 {@link ShadowClassifications}·TypeSuggestions 그대로이고, 처리 경로·권한·자동 발송은 바꾸지 않는다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
class SuggestDemoScanner {
    private static final Logger log = LoggerFactory.getLogger(SuggestDemoScanner.class);
    private final JdbcTemplate db;
    private final ShadowClassifications classifications;

    SuggestDemoScanner(JdbcTemplate db, ShadowClassifications classifications) {
        this.db = db;
        this.classifications = classifications;
    }

    @Scheduled(fixedDelayString = "${relayops.crm.ml.suggest-scan-interval:PT10S}", initialDelayString = "${relayops.crm.ml.suggest-initial-delay:PT15S}")
    public void tick() {
        for (Long org : db.queryForList("""
                SELECT DISTINCT ON (organization_id, model_version) organization_id FROM ml_model_org_stage_events
                ORDER BY organization_id, model_version, id DESC""", Long.class).stream().distinct().toList()) {
            if (db.queryForObject("""
                    SELECT count(*) FROM (SELECT DISTINCT ON (model_version) stage FROM ml_model_org_stage_events WHERE organization_id = ?
                                          ORDER BY model_version, id DESC) s WHERE stage = 'SUGGEST'""", Integer.class, org) == 0) continue;
            try {
                var counts = classifications.runOnce(org);
                if (!counts.isEmpty()) log.info("suggest demo org {} → {}", org, counts);
            } catch (RuntimeException failure) {
                log.error("suggest demo org {} failed", org, failure);
            }
        }
    }
}
