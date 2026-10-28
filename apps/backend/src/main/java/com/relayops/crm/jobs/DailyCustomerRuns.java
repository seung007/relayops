package com.relayops.crm.jobs;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.observability.CrmMeters;
import com.relayops.runtime.RuntimeRole;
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
    /** API 역할이 실행권을 작업자에게 넘겨 둘 때 실행자 자리에 붙이는 앞머리. 작업자가 이 행을 잡으면 자기 실행자 값으로 바꾼다. */
    public static final String QUEUED = "queued:";
    private static final Logger log = LoggerFactory.getLogger(DailyCustomerRuns.class);

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final Clock clock;
    private final RuntimeRole role;

    DailyCustomerRuns(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, BusinessClock clock, RuntimeRole role) {
        this.db = db;
        this.role = role;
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
        return submit(job, organizationId, actorUserId, executor, start(job, organizationId, actorUserId));
    }

    /**
     * 정해진 실행 하나를 이어 간다(명시 재개). 오늘 날짜를 다시 계산하지 않고 그 실행 행의 기준일·기준 시각·원천 사건 경계·설정 복사본을 그대로 쓴다.
     * 자정을 넘겨 끊긴 어제 실행은 이 주소로만 이어 가고, 시작 요청은 늘 "오늘 실행"이다(설계서 부록 B-9 "실행 식별·재개").
     */
    public Optional<Run> resume(Job job, long organizationId, long runId, long actorUserId, Executor executor) {
        List<Date> found = db.queryForList("""
                SELECT basis_date FROM job_runs WHERE organization_id = ? AND id = ? AND job_key = ? AND purpose = 'SCHEDULED' AND revision = 0""",
                Date.class, organizationId, runId, job.key());
        if (found.isEmpty()) return Optional.empty();
        LocalDate basis = found.get(0).toLocalDate();
        String blocked = job.precondition(organizationId, basis);
        if (blocked != null) return Optional.of(new Run(runId, basis, "BLOCKED", 0, 0, null, false, false, blocked));
        Instant now = clock.instant();
        String owner = UUID.randomUUID().toString();
        Object claimed = transaction.execute(status -> claimExisting(job.key(), organizationId, runId, now, owner, actorUserId));
        if (claimed instanceof Run decided) return Optional.of(decided);
        return Optional.of(submit(job, organizationId, actorUserId, executor, new Started((Claim) claimed, basis, owner)));
    }

    /** 예약 실행용: 같은 스레드에서 끝까지 이어 간다. */
    public Optional<Run> resumeNow(Job job, long organizationId, long runId, long actorUserId) {
        Optional<Run> accepted = resume(job, organizationId, runId, actorUserId, Runnable::run);
        return accepted.map(run -> "RUNNING".equals(run.status()) && !run.busy() ? load(organizationId, runId, run.attemptNo(), false, null) : run);
    }

    /** 그 회사 시간대의 오늘(업무 시계). */
    public LocalDate today(long organizationId) {
        return LocalDate.ofInstant(clock.instant(), states.settings(organizationId).zone());
    }

    /** 오늘 이전에 끝나지 않은 실행(실패했거나 실행자가 사라짐). 예약 실행과 화면이 오늘 실행과 따로 이어 가게 알린다. */
    public List<Long> unfinishedBefore(String jobKey, long organizationId, LocalDate today) {
        return db.queryForList("""
                SELECT id FROM job_runs WHERE organization_id = ? AND job_key = ? AND purpose = 'SCHEDULED' AND revision = 0 AND basis_date < ?
                  AND (status = 'FAILED' OR (status = 'RUNNING' AND lease_until <= ?)) ORDER BY basis_date""", Long.class,
                organizationId, jobKey, Date.valueOf(today), Timestamp.from(clock.instant()));
    }

    private Run submit(Job job, long organizationId, long actorUserId, Executor executor, Object started) {
        if (started instanceof Run decided) return decided;
        Started run = (Started) started;
        Claim claim = run.claim();
        if (role.handsOffRuns()) return handOff(organizationId, run);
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

    /**
     * API 역할: 이 요청이 잡은 실행권(시도 행 포함)을 그대로 두고 실행자 값만 "queued:"로 바꿔 커밋한다. 작업자가 실행권이 살아 있는 동안 가져가고,
     * 아무도 가져가지 않으면 실행권이 만료돼 지금처럼 같은 요청(또는 이어 가기)으로 다시 넘긴다. 응답은 지금과 같은 202 RUNNING.
     */
    private Run handOff(long organizationId, Started run) {
        Claim claim = run.claim();
        int moved = db.update("""
                UPDATE job_runs SET lease_owner = ? WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                QUEUED + run.owner(), organizationId, claim.runId(), run.owner());
        log.info("daily_run_queued run={} attempt={} moved={}", claim.runId(), claim.attemptNo(), moved);
        return new Run(claim.runId(), run.basis(), "RUNNING", claim.attemptNo(), claim.processed(), claim.lastCustomerId(), false, false, null);
    }

    private record Taken(String jobKey, long organizationId, long actorUserId, Started started) {}

    /**
     * 작업자 역할: 넘겨 둔 실행 하나를 잡는다. 여러 작업자가 동시에 불러도 SKIP LOCKED와 실행자 값 비교로 하나만 잡고, 실행권이 이미 만료된 행은
     * 잡지 않는다(직원의 명시 이어 가기로만 다시 넘어옴). 잡으면 실행자 값을 이 작업자의 것으로 바꾸고 실행권을 새로 늘린 뒤 실행할 일을 돌려준다.
     */
    public Optional<Runnable> takeQueued(List<Job> jobs) {
        String owner = UUID.randomUUID().toString();
        Instant now = clock.instant();
        Taken taken = transaction.execute(tx -> {
            // NO KEY UPDATE: 처리 중인 작업자가 외래 키로 이 행에 쥔 KEY SHARE와 충돌하지 않게 한다(멈춘 작업자 때문에 넘긴 작업을 건너뛰지 않음)
            List<Map<String, Object>> rows = db.queryForList("""
                    SELECT id, organization_id, job_key, basis_date, lease_owner, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id
                    FROM job_runs WHERE purpose = 'SCHEDULED' AND status = 'RUNNING' AND lease_owner LIKE 'queued:%' AND lease_until > ?
                    ORDER BY id LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED""", Timestamp.from(now));
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.get(0);
            long organizationId = ((Number) row.get("organization_id")).longValue();
            long runId = ((Number) row.get("id")).longValue();
            if (db.update("""
                    UPDATE job_runs SET lease_owner = ?, lease_until = ?, heartbeat_at = now() WHERE organization_id = ? AND id = ? AND lease_owner = ?""",
                    owner, Timestamp.from(now.plus(LEASE)), organizationId, runId, row.get("lease_owner")) != 1) return null;
            Map<String, Object> attempt = db.queryForMap("""
                    SELECT attempt_no, started_by FROM job_attempts WHERE organization_id = ? AND job_run_id = ? ORDER BY attempt_no DESC LIMIT 1""",
                    organizationId, runId);
            Long last = row.get("last_customer_id") == null ? null : ((Number) row.get("last_customer_id")).longValue();
            long actor = attempt.get("started_by") == null ? SYSTEM : ((Number) attempt.get("started_by")).longValue();
            Claim claim = new Claim(runId, ((Number) attempt.get("attempt_no")).intValue(), owner, last, ((Number) row.get("processed_count")).intValue());
            return new Taken((String) row.get("job_key"), organizationId, actor, new Started(claim, ((Date) row.get("basis_date")).toLocalDate(), owner));
        });
        if (taken == null) return Optional.empty();
        Claim claim = taken.started().claim();
        Optional<Job> job = jobs.stream().filter(j -> j.key().equals(taken.jobKey())).findFirst();
        if (job.isEmpty()) {
            // 이 이미지가 모르는 작업: 넘겨 받은 실행권으로 실패를 남겨 화면에 드러나게 한다(조용히 붙잡고 있지 않음)
            finish(taken.organizationId(), claim, owner, claim.lastCustomerId(), claim.processed(), "FAILED", "UNKNOWN_JOB", null);
            return Optional.empty();
        }
        log.info("daily_run_taken run={} attempt={} job={}", claim.runId(), claim.attemptNo(), taken.jobKey());
        return Optional.of(() -> execute(job.get(), taken.organizationId(), taken.actorUserId(), taken.started()));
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
        boolean began = false;
        try {
            // 시작 울타리: 실행기 대기열에서 기다리는 동안 실행권이 만료되고 다른 실행자가 잡았으면, 준비·평가를 하나도 하지 않고 멈춘다
            if (!fence(organizationId, claim, owner)) {
                endAttempt(organizationId, claim, "LEASE_LOST", "LEASE_EXPIRED_BEFORE_START");
                result = "LEASE_EXPIRED_BEFORE_START";
                return load(organizationId, claim.runId(), claim.attemptNo(), false, "LEASE_EXPIRED_BEFORE_START");
            }
            began = true;
            Run run = attempt(job, organizationId, actorUserId, basis, owner, claim);
            result = run.errorCode() == null ? run.status() : run.errorCode();
            return run;
        } finally {
            Duration took = Duration.ofNanos(System.nanoTime() - started);
            log.info("daily_run_end job={} attempt={} result={} tookMs={}", job.key(), claim.attemptNo(), result, took.toMillis());
            CrmMeters.jobRun(job.key(), result, claim.attemptNo(), took);
            MDC.remove("runId");
            // 끝 정리는 이 시도가 시작했고 다른 실행자가 이 실행을 잡고 있지 않을 때만(새 실행자의 공유 상태를 건드리지 않음)
            if (began && !takenOver(organizationId, claim.runId(), owner)) {
                try {
                    job.end(organizationId, claim.runId());
                } catch (RuntimeException failure) {
                    log.warn("Daily run {} end hook failed", claim.runId(), failure);
                }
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
            if (!fence(organizationId, claim, owner)) {
                endAttempt(organizationId, claim, "LEASE_LOST", "LEASE_LOST");
                return load(organizationId, claim.runId(), claim.attemptNo(), false, "LEASE_LOST");
            }
            for (Long customer : customers) {
                // 고객 한 명을 쓰기 전마다 아직 이 실행자의 실행권인지 본다(실행권을 잃은 뒤에는 한 명도 더 쓰지 않음)
                if (!owns(organizationId, claim, owner)) {
                    endAttempt(organizationId, claim, "LEASE_LOST", "LEASE_LOST");
                    return load(organizationId, claim.runId(), claim.attemptNo(), false, "LEASE_LOST");
                }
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
        return claimLocked(organizationId, run, basis, now, owner, actorUserId);
    }

    private Object claimLocked(long organizationId, Map<String, Object> run, LocalDate basis, Instant now, String owner, long actorUserId) {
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

    /** 명시 재개용: 실행 번호로 그 행을 잠그고 같은 규칙(끝났으면 그대로, 살아 있는 실행자가 있으면 409)으로 새 시도를 연다. */
    private Object claimExisting(String jobKey, long organizationId, long runId, Instant now, String owner, long actorUserId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT id, basis_date, status, lease_until, processed_count, (cursor->>'lastCustomerId')::bigint AS last_customer_id FROM job_runs
                WHERE organization_id = ? AND id = ? AND job_key = ? AND purpose = 'SCHEDULED' AND revision = 0 FOR UPDATE""",
                organizationId, runId, jobKey);
        if (rows.isEmpty()) throw new IllegalStateException("job run disappeared " + runId);
        return claimLocked(organizationId, rows.get(0), ((Date) rows.get(0).get("basis_date")).toLocalDate(), now, owner, actorUserId);
    }

    /** 실행권이 아직 이 실행자의 것이면 늘리고 true. 만료됐거나 다른 실행자가 잡았으면 false(아무것도 바꾸지 않음). */
    private boolean fence(long organizationId, Claim claim, String owner) {
        Instant now = clock.instant();
        return db.update("""
                UPDATE job_runs SET lease_until = ?, heartbeat_at = now() WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?
                  AND lease_until > ?""", Timestamp.from(now.plus(LEASE)), organizationId, claim.runId(), owner, Timestamp.from(now)) == 1;
    }

    /** 읽기만 하는 소유 확인. 실행권이 절반 넘게 지났으면 그때만 늘린다(고객마다 행을 고쳐 쓰지 않음). */
    private boolean owns(long organizationId, Claim claim, String owner) {
        Instant now = clock.instant();
        List<Timestamp> lease = db.queryForList("""
                SELECT lease_until FROM job_runs WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ? AND lease_until > ?""",
                Timestamp.class, organizationId, claim.runId(), owner, Timestamp.from(now));
        if (lease.isEmpty()) return false;
        return lease.get(0).toInstant().isAfter(now.plus(LEASE.dividedBy(2))) || fence(organizationId, claim, owner);
    }

    private boolean takenOver(long organizationId, long runId, String owner) {
        return db.queryForObject("SELECT count(*) FROM job_runs WHERE organization_id = ? AND id = ? AND lease_owner IS NOT NULL AND lease_owner <> ?",
                Integer.class, organizationId, runId, owner) > 0;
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
