package com.relayops.crm.recovery;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;

/** 회복 평가 하루 실행의 정의(부록 B-8 "회복 평가 하루 실행 첫 구현"). 후보는 기준일까지 400일 안에 상담 또는 위험 근거 사건이 있는 고객. */
@Component
@Profile(CrmProfile.WITH_F0)
class RecoveryEvaluationRuns implements DailyCustomerRuns.Job {
    private final JdbcTemplate db;
    private final RecoveryService recovery;

    RecoveryEvaluationRuns(JdbcTemplate db, RecoveryService recovery) {
        this.db = db;
        this.recovery = recovery;
    }

    @Override
    public String key() {
        return "crm.recovery-evaluation";
    }

    @Override
    public List<Long> candidates(long organizationId, LocalDate basis, long after, int limit) {
        Timestamp from = Timestamp.valueOf(basis.minusDays(400).atStartOfDay());
        return db.queryForList("""
                SELECT c.id FROM customers c WHERE c.organization_id = ? AND c.id > ?
                  AND (EXISTS (SELECT 1 FROM conversations v WHERE v.organization_id = c.organization_id AND v.customer_id = c.id AND v.updated_at >= ?)
                    OR EXISTS (SELECT 1 FROM crm_risk_evidence_events e WHERE e.organization_id = c.organization_id AND e.customer_id = c.id AND e.recorded_at >= ?))
                ORDER BY c.id LIMIT ?""", Long.class, organizationId, after, from, from, limit);
    }

    @Override
    public void evaluate(long organizationId, long customerId, long actorUserId) {
        recovery.evaluate(organizationId, customerId, actorUserId);
    }
}
