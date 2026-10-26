package com.relayops.crm.recovery;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 회복 평가 하루 실행(부록 B-8 "회복 평가 하루 실행 첫 구현"). 같은 날 정기 실행은 하나(revision 0), 실패·실행권 만료는 같은 run의 새 attempt로 커서 다음부터.
 * f0 설정의 예약 작업 0 조건 때문에 자동 예약은 없고 명시 호출만 받는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RecoveryEvaluationRuns {
    static final String JOB_KEY = "crm.recovery-evaluation";
    static final int BATCH = 100;
    static final Duration LEASE = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(RecoveryEvaluationRuns.class);

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final RecoveryService recovery;
    private final CustomerStateService states;
    private final Clock clock = Clock.systemUTC();

    RecoveryEvaluationRuns(JdbcTemplate db, TransactionTemplate transaction, RecoveryService recovery, CustomerStateService states) {
        this.db = db;
        this.transaction = transaction;
        this.recovery = recovery;
        this.states = states;
    }

    public record Run(long id, LocalDate basisDate, String status, int attemptNo, int processedCount, Long lastCustomerId, boolean skipped,
                      boolean busy, String errorCode) {}

    private record Claim(long runId, int attemptNo, String owner, Long lastCustomerId, int processed) {}

    public Run runToday(long organizationId, long actorUserId) {
        Instant now = clock.instant();
        LocalDate basis = LocalDate.ofInstant(now, states.settings(organizationId).zone());
        String owner = UUID.randomUUID().toString();
        Object claimed = transaction.execute(status -> claim(organizationId, basis, now, owner, actorUserId));
        if (claimed instanceof Run decided) return decided;
        Claim claim = (Claim) claimed;

        Long last = claim.lastCustomerId();
        int processed = claim.processed();
        while (true) {
            List<Long> customers = candidates(organizationId, basis, last);
            if (customers.isEmpty()) break;
            for (Long customer : customers) {
                try {
                    recovery.evaluate(organizationId, customer, actorUserId);
                } catch (RuntimeException failure) {
                    log.error("Recovery evaluation run {} failed at customer {}; resume continues after {}", claim.runId(), customer, last, failure);
                    finish(organizationId, claim, owner, last, processed, "FAILED", "CUSTOMER_EVALUATION_FAILED");
                    return load(organizationId, claim.runId(), claim.attemptNo(), false, "CUSTOMER_EVALUATION_FAILED");
                }
                last = customer;
                processed++;
            }
            if (!checkpoint(organizationId, claim, owner, last, processed)) {
                endAttempt(organizationId, claim, "LEASE_LOST", "LEASE_LOST");
                return load(organizationId, claim.runId(), claim.attemptNo(), false, "LEASE_LOST");
            }
        }
        finish(organizationId, claim, owner, last, processed, "SUCCEEDED", null);
        return load(organizationId, claim.runId(), claim.attemptNo(), false, null);
    }

    private Object claim(long organizationId, LocalDate basis, Instant now, String owner, long actorUserId) {
        db.update("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at)
                VALUES (?, ?, ?, 'SCHEDULED', 0, ?) ON CONFLICT (organization_id, job_key, basis_date, purpose, revision) DO NOTHING""",
                organizationId, JOB_KEY, Date.valueOf(basis), Timestamp.from(now));
        Map<String, Object> run = db.queryForMap("""
                SELECT id, status, lease_until, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id FROM job_runs
                WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED' AND revision = 0 FOR UPDATE""",
                organizationId, JOB_KEY, Date.valueOf(basis));
        long runId = ((Number) run.get("id")).longValue();
        int attempts = db.queryForObject("SELECT count(*) FROM job_attempts WHERE organization_id = ? AND job_run_id = ?", Integer.class, organizationId, runId);
        if ("SUCCEEDED".equals(run.get("status"))) return load(organizationId, runId, attempts, true, null);
        if ("RUNNING".equals(run.get("status")) && ((Timestamp) run.get("lease_until")).toInstant().isAfter(now)) {
            return new Run(runId, basis, "RUNNING", attempts, ((Number) run.get("processed_count")).intValue(), null, false, true, "JOB_RUNNING");
        }
        db.update("""
                UPDATE job_attempts SET ended_at = now(), result = 'LEASE_LOST', error_code = 'LEASE_EXPIRED'
                WHERE organization_id = ? AND job_run_id = ? AND ended_at IS NULL""", organizationId, runId);
        db.update("""
                UPDATE job_runs SET status = 'RUNNING', lease_owner = ?, lease_until = ?, heartbeat_at = now(), finished_at = NULL
                WHERE organization_id = ? AND id = ?""", owner, Timestamp.from(now.plus(LEASE)), organizationId, runId);
        db.update("INSERT INTO job_attempts(organization_id, job_run_id, attempt_no, started_by) VALUES (?, ?, ?, ?)",
                organizationId, runId, attempts + 1, actorUserId);
        Long last = run.get("last_customer_id") == null ? null : ((Number) run.get("last_customer_id")).longValue();
        return new Claim(runId, attempts + 1, owner, last, ((Number) run.get("processed_count")).intValue());
    }

    /** 기준일까지 400일 안에 상담 또는 위험 근거 사건이 있는 고객. 고객 번호 오름차순, 커서 다음부터. */
    private List<Long> candidates(long organizationId, LocalDate basis, Long after) {
        Timestamp from = Timestamp.valueOf(basis.minusDays(400).atStartOfDay());
        return db.queryForList("""
                SELECT c.id FROM customers c WHERE c.organization_id = ? AND c.id > ?
                  AND (EXISTS (SELECT 1 FROM conversations v WHERE v.organization_id = c.organization_id AND v.customer_id = c.id AND v.updated_at >= ?)
                    OR EXISTS (SELECT 1 FROM crm_risk_evidence_events e WHERE e.organization_id = c.organization_id AND e.customer_id = c.id AND e.recorded_at >= ?))
                ORDER BY c.id LIMIT ?""", Long.class, organizationId, after == null ? 0L : after, from, from, BATCH);
    }

    private boolean checkpoint(long organizationId, Claim claim, String owner, Long last, int processed) {
        return db.update("""
                UPDATE job_runs SET cursor = jsonb_build_object('lastCustomerId', ?::bigint), processed_count = ?, heartbeat_at = now(), lease_until = ?
                WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                last, processed, Timestamp.from(clock.instant().plus(LEASE)), organizationId, claim.runId(), owner) == 1;
    }

    private void finish(long organizationId, Claim claim, String owner, Long last, int processed, String status, String errorCode) {
        transaction.executeWithoutResult(tx -> {
            int updated = db.update("""
                    UPDATE job_runs SET status = ?, cursor = jsonb_build_object('lastCustomerId', ?::bigint), processed_count = ?, heartbeat_at = now(),
                        lease_owner = NULL, lease_until = NULL, finished_at = now()
                    WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                    status, last, processed, organizationId, claim.runId(), owner);
            endAttempt(organizationId, claim, updated == 1 ? status : "LEASE_LOST", updated == 1 ? errorCode : "LEASE_LOST");
        });
    }

    private void endAttempt(long organizationId, Claim claim, String result, String errorCode) {
        db.update("""
                UPDATE job_attempts SET ended_at = now(), result = ?, error_code = ?
                WHERE organization_id = ? AND job_run_id = ? AND attempt_no = ? AND ended_at IS NULL""",
                result, errorCode, organizationId, claim.runId(), claim.attemptNo());
    }

    private Run load(long organizationId, long runId, int attemptNo, boolean skipped, String errorCode) {
        Map<String, Object> run = db.queryForMap("""
                SELECT basis_date, status, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id FROM job_runs
                WHERE organization_id = ? AND id = ?""", organizationId, runId);
        return new Run(runId, ((Date) run.get("basis_date")).toLocalDate(), (String) run.get("status"), attemptNo,
                ((Number) run.get("processed_count")).intValue(),
                run.get("last_customer_id") == null ? null : ((Number) run.get("last_customer_id")).longValue(), skipped, false, errorCode);
    }
}
