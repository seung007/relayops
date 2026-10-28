package com.relayops.crm.jobs;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.observability.CrmMeters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 고객 단위 하루 실행(부록 B-8 "회복 평가 하루 실행 첫 구현", "흐름 평가 하루 실행"). 같은 날 정기 실행은 작업마다 하나(revision 0),
 * 실패·실행권 만료는 같은 run의 새 attempt로 커서 다음부터. f0 설정의 예약 작업 0 조건 때문에 자동 예약은 없고 명시 호출만 받는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class DailyCustomerRuns {
    static final int BATCH = 100;
    /** 예약 실행의 행위자. 감사 기록에는 SYSTEM으로 남는다. */
    public static final long SYSTEM = 0L;
    static final Duration LEASE = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(DailyCustomerRuns.class);

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final Clock clock;

    DailyCustomerRuns(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, BusinessClock clock) {
        this.db = db;
        this.clock = clock.clock();
        this.transaction = transaction;
        this.states = states;
    }

    /** 하루 실행 하나의 정의. 후보는 고객 번호 오름차순으로 after 다음부터 limit명, 평가는 고객 한 명 단위로 멱등이어야 한다. */
    public interface Job {
        String key();

        List<Long> candidates(long organizationId, LocalDate basis, long after, int limit);

        void evaluate(long organizationId, long customerId, long actorUserId);

        /** 시작 전 조건. 값이 있으면 실행 행을 만들지 않고 그 코드로 멈춘다(예: 오늘 상태 실행이 아직 성공하지 않음). */
        default String precondition(long organizationId, LocalDate basis) {
            return null;
        }

        /** 실행권을 잡은 뒤(시도마다) 한 번. 실행 결과를 담을 행 준비 등. */
        default void begin(long organizationId, long jobRunId, LocalDate basis) {
        }

        /** 실행 안의 고객 한 명. 기본은 실행 번호를 쓰지 않는 평가. */
        default void evaluateInRun(long organizationId, long customerId, long actorUserId, long jobRunId, LocalDate basis) {
            evaluate(organizationId, customerId, actorUserId);
        }

        /** SUCCEEDED로 바꾸는 같은 트랜잭션 안에서 결과를 발행. 실패하면 run은 FAILED로 남는다. */
        default void publish(long organizationId, long jobRunId, LocalDate basis) {
        }

        /** 이 시도가 끝날 때(성공·실패·실행권 상실 모두) 한 번. 시도 동안만 쓰는 메모리 정리 등. 실패해도 실행 결과는 바꾸지 않는다. */
        default void end(long organizationId, long jobRunId) {
        }
    }

    public record Run(long id, LocalDate basisDate, String status, int attemptNo, int processedCount, Long lastCustomerId, boolean skipped,
                      boolean busy, String errorCode) {}

    private record Claim(long runId, int attemptNo, String owner, Long lastCustomerId, int processed) {}

    /** 실행권을 잡은 시도 하나. 접수(accept)와 실행(execute)을 나눠 직원 요청은 접수만 기다린다. */
    private record Started(Claim claim, LocalDate basis, String owner) {}

    /** 예약 tick·시험이 쓰는 동기 실행: 접수하고 같은 스레드에서 끝까지 돈다. */
    public Run runToday(Job job, long organizationId, long actorUserId) {
        Object started = start(job, organizationId, actorUserId);
        if (started instanceof Run decided) return decided;
        return execute(job, organizationId, actorUserId, (Started) started);
    }

    /**
     * 직원 요청의 비동기 실행(설계서 4부 "긴 작업은 202+runId"): 실행 행·시도 행·실행권을 커밋한 뒤 정해진 크기의 실행기에 넘기고 바로 돌아온다.
     * 실행기가 가득 차면 이 시도를 FAILED(EXECUTOR_BUSY)로 닫아 같은 run을 다시 요청하면 이어 가게 한다. 서버가 도중에 꺼지면 실행권(5분)이
     * 지난 뒤 같은 요청이 커서 다음부터 이어 간다.
     */
    public Run accept(Job job, long organizationId, long actorUserId, Executor executor) {
        Object started = start(job, organizationId, actorUserId);
        if (started instanceof Run decided) return decided;
        Started run = (Started) started;
        Claim claim = run.claim();
        try {
            executor.execute(() -> {
                try {
                    execute(job, organizationId, actorUserId, run);
                } catch (RuntimeException failure) {
                    log.error("Daily run {} stopped unexpectedly; resume continues after the saved cursor", claim.runId(), failure);
                }
            });
        } catch (RejectedExecutionException full) {
            finish(organizationId, claim, run.owner(), claim.lastCustomerId(), claim.processed(), "FAILED", "EXECUTOR_BUSY", null);
            return load(organizationId, claim.runId(), claim.attemptNo(), false, "EXECUTOR_BUSY");
        }
        return new Run(claim.runId(), run.basis(), "RUNNING", claim.attemptNo(), claim.processed(), claim.lastCustomerId(), false, false, null);
    }

    private Object start(Job job, long organizationId, long actorUserId) {
        Instant now = clock.instant();
        LocalDate basis = LocalDate.ofInstant(now, states.settings(organizationId).zone());
        String blocked = job.precondition(organizationId, basis);
        if (blocked != null) return new Run(0, basis, "BLOCKED", 0, 0, null, false, false, blocked);
        String owner = UUID.randomUUID().toString();
        Object claimed = transaction.execute(status -> claim(job.key(), organizationId, basis, now, owner, actorUserId));
        if (claimed instanceof Run decided) return decided;
        return new Started((Claim) claimed, basis, owner);
    }

    private Run execute(Job job, long organizationId, long actorUserId, Started accepted) {
        Claim claim = accepted.claim();
        LocalDate basis = accepted.basis();
        String owner = accepted.owner();
        // 구조화 로그에서 실행 하나를 찾게 실행 번호를 로그 문맥에 넣고, 걸린 시간·결과를 지표로 남긴다(관측 R5)
        MDC.put("runId", Long.toString(claim.runId()));
        long started = System.nanoTime();
        String result = "FAILED";
        log.info("daily_run_start job={} attempt={} resumeAfterCustomer={}", job.key(), claim.attemptNo(), claim.lastCustomerId());
        try {
            Run run = attempt(job, organizationId, actorUserId, basis, owner, claim);
            result = run.errorCode() == null ? run.status() : run.errorCode();
            return run;
        } finally {
            Duration took = Duration.ofNanos(System.nanoTime() - started);
            log.info("daily_run_end job={} attempt={} result={} tookMs={}", job.key(), claim.attemptNo(), result, took.toMillis());
            CrmMeters.jobRun(job.key(), result, claim.attemptNo(), took);
            MDC.remove("runId");
            try {
                job.end(organizationId, claim.runId());
            } catch (RuntimeException failure) {
                log.warn("Daily run {} end hook failed", claim.runId(), failure);
            }
        }
    }

    private Run attempt(Job job, long organizationId, long actorUserId, LocalDate basis, String owner, Claim claim) {
        try {
            transaction.executeWithoutResult(tx -> job.begin(organizationId, claim.runId(), basis));
        } catch (RuntimeException failure) {
            log.error("Daily run {} could not begin", claim.runId(), failure);
            finish(organizationId, claim, owner, claim.lastCustomerId(), claim.processed(), "FAILED", "BEGIN_FAILED", null);
            return load(organizationId, claim.runId(), claim.attemptNo(), false, "BEGIN_FAILED");
        }

        Long last = claim.lastCustomerId();
        int processed = claim.processed();
        while (true) {
            List<Long> customers = job.candidates(organizationId, basis, last == null ? 0L : last, BATCH);
            if (customers.isEmpty()) break;
            for (Long customer : customers) {
                try {
                    job.evaluateInRun(organizationId, customer, actorUserId, claim.runId(), basis);
                } catch (RuntimeException failure) {
                    log.error("Daily run {} failed at customer {}; resume continues after {}", claim.runId(), customer, last, failure);
                    finish(organizationId, claim, owner, last, processed, "FAILED", "CUSTOMER_EVALUATION_FAILED", null);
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
        try {
            finish(organizationId, claim, owner, last, processed, "SUCCEEDED", null, () -> job.publish(organizationId, claim.runId(), basis));
        } catch (RuntimeException failure) {
            log.error("Daily run {} could not publish; resume publishes again", claim.runId(), failure);
            finish(organizationId, claim, owner, last, processed, "FAILED", "PUBLISH_FAILED", null);
            return load(organizationId, claim.runId(), claim.attemptNo(), false, "PUBLISH_FAILED");
        }
        return load(organizationId, claim.runId(), claim.attemptNo(), false, null);
    }

    /**
     * 실행 행을 처음 만들 때 기준 시각(as_of_at), 원천 사건 경계(input_event_seq = 그 회사의 커밋된 committed_input_seq),
     * 참고용 주문 ID 상한(input_watermark)을 정하고, 재개(같은 행)에서는 바꾸지 않는다(부록 B-2 입력 고정, B-8 "주문 원천 사건과 재구매 선정 입력 경계").
     * 커서 행을 잠그지 않고 읽으므로 아직 커밋되지 않은 쓰기의 번호는 경계에 들어오지 않는다.
     */
    private Object claim(String jobKey, long organizationId, LocalDate basis, Instant now, String owner, long actorUserId) {
        db.update("""
                INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at, input_watermark, input_event_seq)
                VALUES (?, ?, ?, 'SCHEDULED', 0, ?, (SELECT COALESCE(max(id), 0) FROM orders WHERE organization_id = ?),
                        (SELECT COALESCE(max(committed_input_seq), 0) FROM crm_tenant_cursors WHERE organization_id = ?))
                ON CONFLICT (organization_id, job_key, basis_date, purpose, revision) DO NOTHING""",
                organizationId, jobKey, Date.valueOf(basis), Timestamp.from(now), organizationId, organizationId);
        Map<String, Object> run = db.queryForMap("""
                SELECT id, status, lease_until, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id FROM job_runs
                WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED' AND revision = 0 FOR UPDATE""",
                organizationId, jobKey, Date.valueOf(basis));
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
                organizationId, runId, attempts + 1, actorUserId == SYSTEM ? null : actorUserId);
        Long last = run.get("last_customer_id") == null ? null : ((Number) run.get("last_customer_id")).longValue();
        return new Claim(runId, attempts + 1, owner, last, ((Number) run.get("processed_count")).intValue());
    }

    private boolean checkpoint(long organizationId, Claim claim, String owner, Long last, int processed) {
        return db.update("""
                UPDATE job_runs SET cursor = jsonb_build_object('lastCustomerId', ?::bigint), processed_count = ?, heartbeat_at = now(), lease_until = ?
                WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                last, processed, Timestamp.from(clock.instant().plus(LEASE)), organizationId, claim.runId(), owner) == 1;
    }

    private void finish(long organizationId, Claim claim, String owner, Long last, int processed, String status, String errorCode, Runnable publish) {
        transaction.executeWithoutResult(tx -> {
            int updated = db.update("""
                    UPDATE job_runs SET status = ?, cursor = jsonb_build_object('lastCustomerId', ?::bigint), processed_count = ?, heartbeat_at = now(),
                        lease_owner = NULL, lease_until = NULL, finished_at = now()
                    WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                    status, last, processed, organizationId, claim.runId(), owner);
            if (updated == 1 && publish != null) publish.run(); // 실패하면 이 트랜잭션 전체가 되돌려진다
            endAttempt(organizationId, claim, updated == 1 ? status : "LEASE_LOST", updated == 1 ? errorCode : "LEASE_LOST");
        });
    }

    private void endAttempt(long organizationId, Claim claim, String result, String errorCode) {
        db.update("""
                UPDATE job_attempts SET ended_at = now(), result = ?, error_code = ?
                WHERE organization_id = ? AND job_run_id = ? AND attempt_no = ? AND ended_at IS NULL""",
                result, errorCode, organizationId, claim.runId(), claim.attemptNo());
    }

    public record Attempt(int attemptNo, Instant startedAt, Instant endedAt, String result, String errorCode) {}

    /** 실행 상태 조회용. leaseExpired면 실행자가 사라진 것(서버 재시작 등)이라 같은 요청으로 이어 갈 수 있다. */
    public record Status(long id, String jobKey, LocalDate basisDate, String purpose, int revision, String status, int processedCount, Long lastCustomerId,
                         Instant heartbeatAt, Instant leaseUntil, boolean leaseExpired, Instant finishedAt, List<Attempt> attempts) {}

    public Optional<Status> status(long organizationId, long runId) {
        Instant now = clock.instant();
        return db.queryForList("""
                SELECT id, job_key, basis_date, purpose, revision, status, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id,
                       heartbeat_at, lease_until, finished_at FROM job_runs WHERE organization_id = ? AND id = ?""", organizationId, runId).stream()
                .findFirst().map(row -> {
                    Instant lease = instant(row.get("lease_until"));
                    List<Attempt> attempts = db.query("""
                            SELECT attempt_no, started_at, ended_at, result, error_code FROM job_attempts WHERE organization_id = ? AND job_run_id = ?
                            ORDER BY attempt_no""", (rs, n) -> new Attempt(rs.getInt("attempt_no"), rs.getTimestamp("started_at").toInstant(),
                            rs.getTimestamp("ended_at") == null ? null : rs.getTimestamp("ended_at").toInstant(), rs.getString("result"),
                            rs.getString("error_code")), organizationId, runId);
                    return new Status(runId, (String) row.get("job_key"), ((Date) row.get("basis_date")).toLocalDate(), (String) row.get("purpose"),
                            ((Number) row.get("revision")).intValue(), (String) row.get("status"), ((Number) row.get("processed_count")).intValue(),
                            row.get("last_customer_id") == null ? null : ((Number) row.get("last_customer_id")).longValue(), instant(row.get("heartbeat_at")),
                            lease, "RUNNING".equals(row.get("status")) && lease != null && !lease.isAfter(now), instant(row.get("finished_at")), attempts);
                });
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((Timestamp) value).toInstant();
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
