package com.relayops.crm.state;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.lifecycle.LifecycleModel;
import com.relayops.runtime.RuntimeRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 과거 날짜 정정 실행(설계서 2부 6장 "다시 계산하는 세 가지 경우", 부록 B-8 "과거 날짜 정정 실행 첫 구현").
 * 바뀐 가장 이른 날짜부터 오늘까지 날짜순으로 같은 revision의 CORRECTION 실행을 만든다. 날짜마다 한 트랜잭션에서
 * 상점 주기 새 판 → 고객별 상태 값 → 단계 이동 → 활성 결과 교체를 하고, 실패하면 그 날짜는 아무것도 남기지 않고 다음 호출이 같은 run으로 이어 간다.
 * 흐름 진입·발송 예약·쿠폰·사람 작업·회복 진입은 만들지 않는다(정정과 실제 행동의 경계).
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class CustomerStateCorrections {
    static final String JOB_KEY = "crm.customer-state";
    static final int CONFIRM_OVER_DAYS = 30;
    static final int MAX_DAYS = 365;
    /** 정정 묶음의 실행권. 날짜 하나를 끝낼 때마다 늘리고, 지나면 다른 요청이 이어 받는다(서버가 도중에 꺼진 경우). */
    static final Duration LEASE = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(CustomerStateCorrections.class);

    /** 한 날짜 안에서 실행권을 늘리는 간격(고객 수). 날짜 하나가 실행권(5분)보다 길어도 소유가 이어진다. */
    static final int HEARTBEAT_EVERY = 200;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    /** 날짜 트랜잭션 밖에서 바로 커밋되는 실행권 연장(다른 실행자에게 보이도록). */
    private final TransactionTemplate separate;
    private final CustomerStateService states;

    /** 날짜 계산 도중 다른 실행자가 이 묶음을 이어 받았다. 그 날짜 트랜잭션을 되돌리고 멈춘다(실패로 적지 않음). */
    static final class LeaseLost extends RuntimeException {
        LeaseLost() {
            super("state correction lease lost", null, false, false);
        }
    }

    private final RuntimeRole role;

    CustomerStateCorrections(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, RuntimeRole role) {
        this.db = db;
        this.role = role;
        this.transaction = transaction;
        this.separate = new TransactionTemplate(java.util.Objects.requireNonNull(transaction.getTransactionManager()));
        this.separate.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.states = states;
    }

    public enum Refusal { FROM_DATE_IN_FUTURE, RANGE_TOO_LONG, RANGE_CONFIRMATION_REQUIRED, CORRECTION_RUNNING, EXECUTOR_BUSY }

    /** resumable: 실패했거나 실행자가 사라져 실행권이 지난 묶음. 이어 가기 요청으로 끝난 날짜 다음부터 다시 한다. */
    public record Batch(long id, LocalDate fromDate, LocalDate toDate, int revision, String status, int datesDone, LocalDate failedDate, Refusal refusal,
                        boolean resumable) {}

    private record Claimed(long id, String owner) {}

    /** 기간 정정 묶음을 만들고 같은 스레드에서 끝까지 실행한다(시험·예약용). */
    public Batch start(long organizationId, LocalDate fromDate, String reason, boolean confirmLongRange, long actorUserId) {
        Object opened = open(organizationId, fromDate, reason, confirmLongRange, actorUserId);
        if (opened instanceof Batch refused) return refused;
        Claimed claimed = (Claimed) opened;
        return run(organizationId, claimed.id(), actorUserId, claimed.owner());
    }

    /** 직원 요청: 묶음과 실행권을 커밋한 뒤 정해진 크기의 실행기에 넘기고 RUNNING 묶음을 바로 돌려준다(202). */
    public Batch accept(long organizationId, LocalDate fromDate, String reason, boolean confirmLongRange, long actorUserId, Executor executor) {
        Object opened = open(organizationId, fromDate, reason, confirmLongRange, actorUserId);
        if (opened instanceof Batch refused) return refused;
        return submit(organizationId, (Claimed) opened, actorUserId, executor);
    }

    private Batch submit(long organizationId, Claimed claimed, long actorUserId, Executor executor) {
        if (role.handsOffRuns()) {
            // API 역할: 실행권을 그대로 두고 실행자 값만 "queued:"로 바꿔 작업자에게 넘긴다(하루 실행과 같은 규칙, DailyCustomerRuns.handOff)
            db.update("UPDATE crm_state_corrections SET lease_owner = ? WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?",
                    DailyCustomerRuns.QUEUED + claimed.owner(), organizationId, claimed.id(), claimed.owner());
            log.info("state_correction_queued correction={}", claimed.id());
            return load(organizationId, claimed.id()).orElseThrow();
        }
        try {
            executor.execute(() -> {
                try {
                    run(organizationId, claimed.id(), actorUserId, claimed.owner());
                } catch (RuntimeException failure) {
                    log.error("state correction {} stopped unexpectedly; resume continues after the last finished date", claimed.id(), failure);
                }
            });
        } catch (RejectedExecutionException full) {
            db.update("""
                    UPDATE crm_state_corrections SET status = 'FAILED', finished_at = now(), lease_owner = NULL, lease_until = NULL
                    WHERE organization_id = ? AND id = ? AND lease_owner = ?""", organizationId, claimed.id(), claimed.owner());
            Batch failed = load(organizationId, claimed.id()).orElseThrow();
            return new Batch(failed.id(), failed.fromDate(), failed.toDate(), failed.revision(), failed.status(), failed.datesDone(), failed.failedDate(),
                    Refusal.EXECUTOR_BUSY, true);
        }
        return load(organizationId, claimed.id()).orElseThrow();
    }

    /**
     * 작업자 역할: 넘겨 둔 정정 묶음 하나를 잡는다(SKIP LOCKED + 실행자 값 비교, 실행권이 살아 있는 묶음만). 실행자는 묶음을 요청한 직원으로 남긴다.
     */
    public Optional<Runnable> takeQueued() {
        String owner = UUID.randomUUID().toString();
        long[] taken = transaction.execute(tx -> {
            // NO KEY UPDATE: 처리 중인 작업자가 외래 키로 이 행에 쥔 KEY SHARE와 충돌하지 않게 한다(멈춘 작업자 때문에 넘긴 작업을 건너뛰지 않음)
            List<Map<String, Object>> rows = db.queryForList("""
                    SELECT id, organization_id, requested_by, lease_owner FROM crm_state_corrections
                    WHERE status = 'RUNNING' AND lease_owner LIKE 'queued:%' AND lease_until > now() ORDER BY id LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED""");
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.get(0);
            long organizationId = ((Number) row.get("organization_id")).longValue();
            long id = ((Number) row.get("id")).longValue();
            if (db.update("""
                    UPDATE crm_state_corrections SET lease_owner = ?, lease_until = now() + ?::interval WHERE organization_id = ? AND id = ? AND lease_owner = ?""",
                    owner, LEASE.toSeconds() + " seconds", organizationId, id, row.get("lease_owner")) != 1) return null;
            return new long[]{organizationId, id, ((Number) row.get("requested_by")).longValue()};
        });
        if (taken == null) return Optional.empty();
        log.info("state_correction_taken correction={}", taken[1]);
        return Optional.of(() -> run(taken[0], taken[1], taken[2], owner));
    }

    private Object open(long organizationId, LocalDate fromDate, String reason, boolean confirmLongRange, long actorUserId) {
        String owner = UUID.randomUUID().toString();
        LocalDate today = states.today(states.settings(organizationId).zone());
        if (fromDate.isAfter(today)) return refused(Refusal.FROM_DATE_IN_FUTURE);
        long days = ChronoUnit.DAYS.between(fromDate, today);
        if (days > MAX_DAYS) return refused(Refusal.RANGE_TOO_LONG);
        if (days > CONFIRM_OVER_DAYS && !confirmLongRange) return refused(Refusal.RANGE_CONFIRMATION_REQUIRED);
        Long id = transaction.execute(tx -> {
            db.queryForList("SELECT id FROM organizations WHERE id = ? FOR UPDATE", organizationId);
            if (db.queryForObject("SELECT count(*) FROM crm_state_corrections WHERE organization_id = ? AND status = 'RUNNING'", Integer.class,
                    organizationId) > 0) return null;
            int revision = db.queryForObject("SELECT COALESCE(max(revision), 0) + 1 FROM crm_state_corrections WHERE organization_id = ?",
                    Integer.class, organizationId);
            return db.queryForObject("""
                    INSERT INTO crm_state_corrections(organization_id, from_date, to_date, revision, reason, requested_by, input_event_seq, lease_owner, lease_until)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, now() + ?::interval) RETURNING id""", Long.class, organizationId, Date.valueOf(fromDate), Date.valueOf(today),
                    revision, reason, actorUserId, states.committedInputSeq(organizationId), owner, LEASE.toSeconds() + " seconds");
        });
        if (id == null) return refused(Refusal.CORRECTION_RUNNING);
        return new Claimed(id, owner);
    }

    /** 실패했거나 실행권이 지난 묶음을 이어 간다. 끝난 날짜는 건너뛰고, 실패한 날짜는 같은 run의 새 attempt로 다시 한다. */
    public Optional<Batch> resume(long organizationId, long correctionId, long actorUserId) {
        String owner = claimResume(organizationId, correctionId);
        if (owner == null) return load(organizationId, correctionId);
        return Optional.of(run(organizationId, correctionId, actorUserId, owner));
    }

    /** 비동기 이어 가기. 이어 갈 수 없으면(진행 중·성공) 지금 묶음을 그대로 돌려준다. */
    public Optional<Batch> resumeAccept(long organizationId, long correctionId, long actorUserId, Executor executor) {
        String owner = claimResume(organizationId, correctionId);
        if (owner == null) return load(organizationId, correctionId);
        return Optional.of(submit(organizationId, new Claimed(correctionId, owner), actorUserId, executor));
    }

    private String claimResume(long organizationId, long correctionId) {
        String owner = UUID.randomUUID().toString();
        Integer found = transaction.execute(tx -> db.update("""
                UPDATE crm_state_corrections SET status = 'RUNNING', finished_at = NULL, lease_owner = ?, lease_until = now() + ?::interval
                WHERE organization_id = ? AND id = ?
                  AND (status = 'FAILED' OR (status = 'RUNNING' AND (lease_until IS NULL OR lease_until < now())))""",
                owner, LEASE.toSeconds() + " seconds", organizationId, correctionId));
        return found == null || found == 0 ? null : owner;
    }

    public Optional<Batch> load(long organizationId, long correctionId) {
        return db.queryForList("""
                SELECT *, (lease_until IS NULL OR lease_until < now()) AS lease_expired FROM crm_state_corrections WHERE organization_id = ? AND id = ?""",
                organizationId, correctionId).stream().findFirst().map(row -> batch(organizationId, row, null));
    }

    private Batch run(long organizationId, long correctionId, long actorUserId, String owner) {
        Map<String, Object> batch = db.queryForMap("SELECT * FROM crm_state_corrections WHERE organization_id = ? AND id = ?", organizationId, correctionId);
        LocalDate from = ((Date) batch.get("from_date")).toLocalDate();
        LocalDate to = ((Date) batch.get("to_date")).toLocalDate();
        int revision = ((Number) batch.get("revision")).intValue();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            LocalDate basis = date;
            long jobRunId = transaction.execute(tx -> {
                db.update("""
                        INSERT INTO job_runs(organization_id, job_key, basis_date, purpose, revision, as_of_at)
                        VALUES (?, ?, ?, 'CORRECTION', ?, now()) ON CONFLICT (organization_id, job_key, basis_date, purpose, revision) DO NOTHING""",
                        organizationId, JOB_KEY, Date.valueOf(basis), revision);
                return db.queryForObject("""
                        SELECT id FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'CORRECTION' AND revision = ?""",
                        Long.class, organizationId, JOB_KEY, Date.valueOf(basis), revision);
            });
            try {
                try {
                    transaction.executeWithoutResult(tx -> correctDate(organizationId, correctionId, jobRunId, basis, revision, actorUserId, owner));
                } finally {
                    states.releaseSharedPurchaseDates(organizationId);
                }
            } catch (LeaseLost lost) {
                log.warn("state correction {} lost its lease during {}; another runner continues", correctionId, basis);
                return load(organizationId, correctionId).orElseThrow();
            } catch (RuntimeException failure) {
                log.error("state correction {} failed at {}; resume continues with the same run {}", correctionId, basis, jobRunId, failure);
                transaction.executeWithoutResult(tx -> {
                    // 실패 기록은 아직 이 실행자가 묶음을 가졌을 때만(이미 이어 받은 실행자가 그 날짜를 끝냈으면 덮지 않음)
                    String holder = db.queryForObject("SELECT lease_owner FROM crm_state_corrections WHERE organization_id = ? AND id = ? FOR UPDATE",
                            String.class, organizationId, correctionId);
                    if (!owner.equals(holder)) return;
                    int attempt = nextAttempt(organizationId, jobRunId);
                    db.update("""
                            INSERT INTO job_attempts(organization_id, job_run_id, attempt_no, started_by, ended_at, result, error_code)
                            VALUES (?, ?, ?, ?, now(), 'FAILED', 'STATE_CORRECTION_FAILED')""", organizationId, jobRunId, attempt, actor(actorUserId));
                    db.update("UPDATE job_runs SET status = 'FAILED', finished_at = now() WHERE organization_id = ? AND id = ?", organizationId, jobRunId);
                    db.update("""
                            UPDATE crm_state_corrections SET status = 'FAILED', finished_at = now(), lease_owner = NULL, lease_until = NULL
                            WHERE organization_id = ? AND id = ? AND lease_owner = ?""", organizationId, correctionId, owner);
                });
                return load(organizationId, correctionId).orElseThrow();
            }
            // 날짜 하나가 끝날 때마다 실행권을 늘린다. 이미 다른 요청이 이어 받았으면 여기서 멈춘다(그 날짜는 다음 실행자가 건너뜀)
            if (db.update("""
                    UPDATE crm_state_corrections SET lease_until = now() + ?::interval
                    WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                    LEASE.toSeconds() + " seconds", organizationId, correctionId, owner) == 0) {
                log.warn("state correction {} lost its lease after {}; another runner continues", correctionId, basis);
                return load(organizationId, correctionId).orElseThrow();
            }
        }
        db.update("""
                UPDATE crm_state_corrections SET status = 'SUCCEEDED', finished_at = now(), lease_owner = NULL, lease_until = NULL
                WHERE organization_id = ? AND id = ? AND lease_owner = ?""", organizationId, correctionId, owner);
        return load(organizationId, correctionId).orElseThrow();
    }

    /** 한 날짜. 실행 행을 잠가 두 실행자가 같은 날짜를 동시에 하지 못하게 하고, 이미 끝났으면 건너뛴다. */
    private void correctDate(long organizationId, long correctionId, long jobRunId, LocalDate basis, int revision, long actorUserId, String owner) {
        String status = db.queryForObject("SELECT status FROM job_runs WHERE organization_id = ? AND id = ? FOR UPDATE", String.class, organizationId, jobRunId);
        if ("SUCCEEDED".equals(status)) return;
        heartbeat(organizationId, correctionId, owner);
        int attempt = nextAttempt(organizationId, jobRunId);
        CorrectionInput correction = correctionInput(organizationId, correctionId, basis);
        CustomerStateService.StateInput input = correction.input();
        CustomerStateService.CompanySettings company = input.company();
        db.update("UPDATE job_runs SET input_event_seq = ?, input_watermark = ? WHERE organization_id = ? AND id = ?", input.inputEventSeq(),
                input.orderIdWatermark(), organizationId, jobRunId);
        states.correctStoreCycle(organizationId, basis, revision, jobRunId, input);

        db.update("DELETE FROM customer_stage_transitions WHERE organization_id = ? AND state_run_id IN (SELECT id FROM customer_state_runs WHERE job_run_id = ?)",
                organizationId, jobRunId);
        db.update("DELETE FROM customer_state_values WHERE organization_id = ? AND state_run_id IN (SELECT id FROM customer_state_runs WHERE job_run_id = ?)",
                organizationId, jobRunId);
        db.update("DELETE FROM customer_state_runs WHERE organization_id = ? AND job_run_id = ?", organizationId, jobRunId);
        long runId = db.queryForObject("""
                INSERT INTO customer_state_runs(organization_id, job_run_id, basis_date, purpose, revision, correction_id, settings_version_id, input_watermark, as_of_at,
                    input_event_seq, settings_snapshot, customer_id_watermark)
                VALUES (?, ?, ?, 'CORRECTION', ?, ?, ?, ?, ?, ?, ?::jsonb, (SELECT COALESCE(max(id), 0) FROM customers WHERE organization_id = ?)) RETURNING id""",
                Long.class, organizationId, jobRunId, Date.valueOf(basis), revision, correctionId, company.settings().version(), input.orderIdWatermark(),
                Timestamp.from(input.asOf()), input.inputEventSeq(), correction.snapshot(), organizationId);

        Long previousRun = db.queryForList("SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Long.class,
                organizationId, Date.valueOf(basis.minusDays(1))).stream().findFirst().orElse(null);
        Map<Long, String> previousStages = new HashMap<>();
        if (previousRun != null) {
            db.query("SELECT customer_id, stage FROM customer_state_values WHERE organization_id = ? AND state_run_id = ?",
                    rs -> { previousStages.put(rs.getLong(1), rs.getString(2)); }, organizationId, previousRun);
        }
        StringBuilder hashInput = new StringBuilder();
        List<Long> customers = db.queryForList("SELECT id FROM customers WHERE organization_id = ? ORDER BY id", Long.class, organizationId);
        int done = 0;
        for (Long customer : customers) {
            if (++done % HEARTBEAT_EVERY == 0) heartbeat(organizationId, correctionId, owner);
            CustomerStateService.State state = states.state(organizationId, customer, basis, input);
            LifecycleModel.Result result = state.result();
            String stage = state.contactOnly() || result.stage() == null ? null : result.stage().name();
            String reason = state.contactOnly() ? "CONTACT_NOT_IDENTIFIED" : result.reasonCode();
            db.update("""
                    INSERT INTO customer_state_values(organization_id, state_run_id, customer_id, stage, reason_code, order_count, last_purchase_date,
                        cycle_days, cycle_source, explanation) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""", organizationId, runId, customer, stage, reason,
                    result.facts().orderCount(), result.facts().lastPurchaseDate() == null ? null : Date.valueOf(result.facts().lastPurchaseDate()),
                    result.facts().storeCycleDays(), result.storeCycle().source().name(), CustomerStateService.explanation(state));
            hashInput.append(customer).append('|').append(stage).append('|').append(reason).append('|').append(result.facts().orderCount()).append('\n');
            String before = previousStages.get(customer);
            boolean first = previousRun == null || !previousStages.containsKey(customer);
            if (first || !java.util.Objects.equals(before, stage)) {
                db.update("""
                        INSERT INTO customer_stage_transitions(organization_id, state_run_id, customer_id, previous_stage, next_stage, previous_run_id, basis_date)
                        VALUES (?, ?, ?, ?, ?, ?, ?)""", organizationId, runId, customer, first ? null : before, stage, previousRun, Date.valueOf(basis));
            }
        }
        CustomerStateService.requireEvidence(db, organizationId, runId);
        db.update("UPDATE customer_state_runs SET row_count = ?, result_hash = ?, published_at = now() WHERE id = ?", customers.size(),
                sha256(hashInput.toString()), runId);
        // 활성 결과 교체: 더 높은 revision이 이미 활성이면 덮지 않는다.
        db.update("""
                INSERT INTO crm_state_active_runs(organization_id, basis_date, state_run_id) VALUES (?, ?, ?)
                ON CONFLICT (organization_id, basis_date) DO UPDATE SET state_run_id = EXCLUDED.state_run_id, switched_at = now()
                WHERE (SELECT revision FROM customer_state_runs WHERE id = crm_state_active_runs.state_run_id) < ?""",
                organizationId, Date.valueOf(basis), runId, revision);
        db.update("""
                INSERT INTO job_attempts(organization_id, job_run_id, attempt_no, started_by, ended_at, result) VALUES (?, ?, ?, ?, now(), 'SUCCEEDED')""",
                organizationId, jobRunId, attempt, actor(actorUserId));
        db.update("UPDATE job_runs SET status = 'SUCCEEDED', processed_count = ?, input_watermark = ?, finished_at = now() WHERE organization_id = ? AND id = ?",
                customers.size(), input.orderIdWatermark(), organizationId, jobRunId);
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'STATE_CORRECTION', ?, 'STATE_CORRECTION_DATE_PUBLISHED', ?, ?, ?)""", organizationId, correctionId,
                actorUserId == 0 ? "SYSTEM" : "USER", actor(actorUserId), basis + " revision " + revision);
    }

    /** 따로 커밋해 실행권을 늘린다. 이미 다른 실행자가 가졌으면 LeaseLost로 이 날짜 트랜잭션을 되돌린다. */
    private void heartbeat(long organizationId, long correctionId, String owner) {
        Integer extended = separate.execute(tx -> db.update("""
                UPDATE crm_state_corrections SET lease_until = now() + ?::interval
                WHERE organization_id = ? AND id = ? AND status = 'RUNNING' AND lease_owner = ?""",
                LEASE.toSeconds() + " seconds", organizationId, correctionId, owner));
        if (extended == null || extended == 0) throw new LeaseLost();
    }

    record CorrectionInput(CustomerStateService.StateInput input, String snapshot) {}

    /**
     * 정정 입력(부록 B-2, B-8 "상태 계산·상점 주기·복귀·정정의 사건 경계"): 사건 경계는 묶음을 만들 때 고정한 번호(V45 이전 묶음은 없음 → 지금 원장).
     * 그날의 원래 활성 결과가 있으면 그 기준 시각·설정 복사본을 재사용하고, 없으면 기준일 다음 날 0시와 지금 설정을 쓰며 그 사실을 복사본에 남긴다.
     */
    private CorrectionInput correctionInput(long organizationId, long correctionId, LocalDate basis) {
        Long batchSeq = db.queryForObject("SELECT input_event_seq FROM crm_state_corrections WHERE organization_id = ? AND id = ?", Long.class,
                organizationId, correctionId);
        Map<String, Object> original = db.queryForList("""
                SELECT r.as_of_at, r.settings_snapshot::text AS snapshot FROM crm_state_active_runs a
                JOIN customer_state_runs r ON r.organization_id = a.organization_id AND r.id = a.state_run_id
                WHERE a.organization_id = ? AND a.basis_date = ?""", organizationId, Date.valueOf(basis)).stream().findFirst().orElse(null);
        CustomerStateService.CompanySettings current = states.settings(organizationId);
        String asOfFrom = original == null ? "ORIGINAL_RUN_MISSING" : "ORIGINAL_RUN";
        String settingsFrom = original != null && original.get("snapshot") != null ? "ORIGINAL_SNAPSHOT"
                : original == null ? "ORIGINAL_RUN_MISSING" : "SETTINGS_NOT_SNAPSHOTTED";
        CustomerStateService.CompanySettings company = "ORIGINAL_SNAPSHOT".equals(settingsFrom)
                ? CustomerStateService.fromSnapshot((String) original.get("snapshot")) : current;
        Instant asOf = original != null ? ((Timestamp) original.get("as_of_at")).toInstant()
                : basis.plusDays(1).atStartOfDay(company.zone()).toInstant();
        CustomerStateService.StateInput input = new CustomerStateService.StateInput(asOf, batchSeq, states.maxOrderId(organizationId), company);
        String snapshot;
        try {
            var node = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(CustomerStateService.settingsSnapshot(company));
            node.put("asOfFrom", asOfFrom);
            node.put("settingsFrom", settingsFrom);
            snapshot = node.toString();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return new CorrectionInput(input, snapshot);
    }

    private int nextAttempt(long organizationId, long jobRunId) {
        return db.queryForObject("SELECT COALESCE(max(attempt_no), 0) + 1 FROM job_attempts WHERE organization_id = ? AND job_run_id = ?",
                Integer.class, organizationId, jobRunId);
    }

    private static Long actor(long actorUserId) {
        return actorUserId == 0 ? null : actorUserId;
    }

    private Batch batch(long organizationId, Map<String, Object> row, Refusal refusal) {
        int revision = ((Number) row.get("revision")).intValue();
        int done = db.queryForObject("""
                SELECT count(*) FROM job_runs WHERE organization_id = ? AND job_key = ? AND purpose = 'CORRECTION' AND revision = ? AND status = 'SUCCEEDED'""",
                Integer.class, organizationId, JOB_KEY, revision);
        LocalDate failed = db.queryForList("""
                SELECT basis_date FROM job_runs WHERE organization_id = ? AND job_key = ? AND purpose = 'CORRECTION' AND revision = ? AND status = 'FAILED'
                ORDER BY basis_date LIMIT 1""", Date.class, organizationId, JOB_KEY, revision).stream().findFirst().map(Date::toLocalDate).orElse(null);
        String status = (String) row.get("status");
        boolean resumable = "FAILED".equals(status) || ("RUNNING".equals(status) && Boolean.TRUE.equals(row.get("lease_expired")));
        return new Batch(((Number) row.get("id")).longValue(), ((Date) row.get("from_date")).toLocalDate(), ((Date) row.get("to_date")).toLocalDate(),
                revision, status, done, failed, refusal, resumable);
    }

    private static Batch refused(Refusal refusal) {
        return new Batch(0, null, null, 0, "REFUSED", 0, null, refusal, false);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
