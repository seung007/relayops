package com.relayops.crm.synthetic;

import com.relayops.crm.policy.PolicyWorkflow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/**
 * 정책 색인 발행 처리(설계서 3부 7장 "회사 정책 색인 새 약속" 1번). 승인·폐기가 남긴 요청과, 시행·만료 시각이 지나 유효 집합이 사용 중 판과 달라진 회사를
 * 주기적으로 찾아 기존 판 빌드·원자 전환으로 처리한다. 검색 엔진(로컬 Python)이 붙은 합성 설정에서만 돈다. 다른 설정에서는 요청이 대기로 남고 화면이 "색인 늦음"으로 보인다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
class PolicyIndexPublisher {
    private static final Logger log = LoggerFactory.getLogger(PolicyIndexPublisher.class);
    private final PolicyWorkflow policies;
    private final LocalPythonClient python;
    private final JdbcTemplate db;

    PolicyIndexPublisher(PolicyWorkflow policies, LocalPythonClient python, JdbcTemplate db) {
        this.policies = policies;
        this.python = python;
        this.db = db;
    }

    @Scheduled(fixedDelayString = "${relayops.crm.policy-index.publish-interval:PT30S}", initialDelayString = "${relayops.crm.policy-index.initial-delay:PT20S}")
    public void tick() {
        for (Long org : db.queryForList("SELECT DISTINCT organization_id FROM policy_documents ORDER BY 1", Long.class)) {
            try {
                if (policies.enqueueIfChanged(org)) log.info("policy index org {} effective set changed → request", org);
                PolicyWorkflow.Processed done = policies.process(org, python);
                if (done.requests() > 0) {
                    log.info("policy index org {} {} request(s) → {} {} {}", org, done.requests(), done.outcome().result(), done.outcome().generationId(),
                            done.outcome().failureCode() == null ? "" : done.outcome().failureCode());
                }
            } catch (RuntimeException failure) {
                log.error("policy index publish org {} failed", org, failure);
            }
        }
    }
}
