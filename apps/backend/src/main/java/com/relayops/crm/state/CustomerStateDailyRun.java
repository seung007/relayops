package com.relayops.crm.state;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.lifecycle.LifecycleModel;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 회사 전체 상태 정기 발행(부록 B-8 "회사 전체 상태 정기 발행 첫 구현"). 하루 실행 틀의 작업 하나로, SCHEDULED·revision 0 실행마다
 * customer_state_runs 행 하나를 만들고 고객별 상태 값·단계 이동을 쓰고, SUCCEEDED가 되는 트랜잭션에서 기준일 활성 결과를 바꾼다.
 * 정정(revision 1 이상)이 이미 활성이면 덮지 않는다. 발송·작업·진입은 만들지 않는다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
public class CustomerStateDailyRun implements DailyCustomerRuns.Job {
    public static final String KEY = CustomerStateCorrections.JOB_KEY;

    private final JdbcTemplate db;
    private final CustomerStateService states;

    CustomerStateDailyRun(JdbcTemplate db, CustomerStateService states) {
        this.db = db;
        this.states = states;
    }

    @Override
    public String key() {
        return KEY;
    }

    @Override
    public List<Long> candidates(long organizationId, LocalDate basis, long after, int limit) {
        // 대상 고객은 상태 실행 행이 처음 시작할 때의 고객 ID 상한 이하(실행 중 생긴 고객은 이 결과에 넣지 않음, 조회는 NOT_IN_RUN)
        return db.queryForList("""
                SELECT id FROM customers WHERE organization_id = ? AND id > ?
                  AND id <= COALESCE((SELECT r.customer_id_watermark FROM customer_state_runs r JOIN job_runs j ON j.id = r.job_run_id
                                      WHERE r.organization_id = ? AND j.job_key = ? AND j.basis_date = ? AND j.purpose = 'SCHEDULED' AND j.revision = 0),
                                     9223372036854775807)
                ORDER BY id LIMIT ?""", Long.class, organizationId, after, organizationId, KEY, Date.valueOf(basis), limit);
    }

    @Override
    public void evaluate(long organizationId, long customerId, long actorUserId) {
        throw new UnsupportedOperationException("상태 정기 발행은 실행 안에서만 계산한다");
    }

    @Override
    public void begin(long organizationId, long jobRunId, LocalDate basis) {
        // 기준 시각·사건 경계·주문 ID 참고값은 하루 실행 행이 소유(처음 만들 때 고정). 처음 시작할 때 그 값과 그때 설정·고객 ID 상한을 복사하고,
        // 재개(같은 행)에서는 ON CONFLICT로 처음 값을 그대로 둔다(부록 B-8 "상태 계산·상점 주기·복귀·정정의 사건 경계").
        CustomerStateService.CompanySettings company = states.settings(organizationId);
        Map<String, Object> job = db.queryForMap("SELECT as_of_at, input_watermark, input_event_seq FROM job_runs WHERE organization_id = ? AND id = ?",
                organizationId, jobRunId);
        db.update("""
                INSERT INTO customer_state_runs(organization_id, job_run_id, basis_date, purpose, revision, settings_version_id, input_watermark, as_of_at,
                    input_event_seq, settings_snapshot, customer_id_watermark)
                VALUES (?, ?, ?, 'SCHEDULED', 0, ?, ?, ?, ?, ?::jsonb, (SELECT COALESCE(max(id), 0) FROM customers WHERE organization_id = ?))
                ON CONFLICT (job_run_id) DO NOTHING""",
                organizationId, jobRunId, Date.valueOf(basis), company.settings().version(), job.get("input_watermark"), job.get("as_of_at"),
                job.get("input_event_seq"), CustomerStateService.settingsSnapshot(company), organizationId);
    }

    @Override
    public void evaluateInRun(long organizationId, long customerId, long actorUserId, long jobRunId, LocalDate basis) {
        long runId = stateRun(organizationId, jobRunId);
        CustomerStateService.State state = states.state(organizationId, customerId, basis, states.runInput(organizationId, runId));
        LifecycleModel.Result result = state.result();
        String stage = state.contactOnly() || result.stage() == null ? null : result.stage().name();
        String reason = state.contactOnly() ? "CONTACT_NOT_IDENTIFIED" : result.reasonCode();
        // 실패 뒤 재개는 마지막 checkpoint 다음부터라 같은 고객을 다시 계산할 수 있다 → 덮어써서 같은 결과
        db.update("""
                INSERT INTO customer_state_values(organization_id, state_run_id, customer_id, stage, reason_code, order_count, last_purchase_date, cycle_days,
                    cycle_source, explanation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (organization_id, state_run_id, customer_id) DO UPDATE SET stage = EXCLUDED.stage, reason_code = EXCLUDED.reason_code,
                    order_count = EXCLUDED.order_count, last_purchase_date = EXCLUDED.last_purchase_date, cycle_days = EXCLUDED.cycle_days,
                    cycle_source = EXCLUDED.cycle_source, explanation = EXCLUDED.explanation""", organizationId, runId, customerId, stage, reason,
                result.facts().orderCount(), result.facts().lastPurchaseDate() == null ? null : Date.valueOf(result.facts().lastPurchaseDate()),
                result.facts().storeCycleDays(), result.storeCycle().source().name(), CustomerStateService.explanation(state));
        // 근거가 저장되지 않았으면 이 고객에서 실패한다(재개 때 이 고객부터 다시 계산). 발행 직전에도 한 번 더 막는다.
        if (Boolean.TRUE.equals(db.queryForObject("SELECT explanation IS NULL FROM customer_state_values WHERE organization_id = ? AND state_run_id = ? AND customer_id = ?",
                Boolean.class, organizationId, runId, customerId))) {
            throw new IllegalStateException("state value without evidence for customer " + customerId);
        }
        Long previousRun = db.queryForList("SELECT state_run_id FROM crm_state_active_runs WHERE organization_id = ? AND basis_date = ?", Long.class,
                organizationId, Date.valueOf(basis.minusDays(1))).stream().findFirst().orElse(null);
        List<String> before = previousRun == null ? List.of() : db.queryForList(
                "SELECT stage FROM customer_state_values WHERE organization_id = ? AND state_run_id = ? AND customer_id = ?", String.class,
                organizationId, previousRun, customerId);
        db.update("DELETE FROM customer_stage_transitions WHERE organization_id = ? AND state_run_id = ? AND customer_id = ?", organizationId, runId, customerId);
        if (before.isEmpty() || !Objects.equals(before.get(0), stage)) {
            db.update("""
                    INSERT INTO customer_stage_transitions(organization_id, state_run_id, customer_id, previous_stage, next_stage, previous_run_id, basis_date)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""", organizationId, runId, customerId, before.isEmpty() ? null : before.get(0), stage,
                    before.isEmpty() ? null : previousRun, Date.valueOf(basis));
        }
    }

    @Override
    public void publish(long organizationId, long jobRunId, LocalDate basis) {
        long runId = stateRun(organizationId, jobRunId);
        CustomerStateService.requireEvidence(db, organizationId, runId);
        StringBuilder hashInput = new StringBuilder();
        db.query("SELECT customer_id, stage, reason_code, order_count FROM customer_state_values WHERE organization_id = ? AND state_run_id = ? ORDER BY customer_id",
                rs -> {
                    hashInput.append(rs.getLong(1)).append('|').append(rs.getString(2)).append('|').append(rs.getString(3)).append('|')
                            .append(rs.getInt(4)).append('\n');
                }, organizationId, runId);
        int rows = db.queryForObject("SELECT count(*) FROM customer_state_values WHERE organization_id = ? AND state_run_id = ?", Integer.class,
                organizationId, runId);
        db.update("UPDATE customer_state_runs SET row_count = ?, result_hash = ?, published_at = now() WHERE id = ?", rows,
                CustomerStateCorrections.sha256(hashInput.toString()), runId);
        // 정기 실행은 기준일마다 하나라 이미 활성 결과가 있으면 그것은 정정(revision 1 이상)이다 → 덮지 않는다
        db.update("""
                INSERT INTO crm_state_active_runs(organization_id, basis_date, state_run_id) VALUES (?, ?, ?)
                ON CONFLICT (organization_id, basis_date) DO NOTHING""", organizationId, Date.valueOf(basis), runId);
    }

    @Override
    public void end(long organizationId, long jobRunId) {
        states.releaseSharedPurchaseDates(organizationId);
    }

    private long stateRun(long organizationId, long jobRunId) {
        return db.queryForObject("SELECT id FROM customer_state_runs WHERE organization_id = ? AND job_run_id = ?", Long.class, organizationId, jobRunId);
    }

    /** 흐름 진입 선행 조건: 그 회사·기준일의 정기 상태 실행이 SUCCEEDED인가(2부 6장). */
    public boolean succeeded(long organizationId, LocalDate basis) {
        return db.queryForObject("""
                SELECT count(*) FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED' AND revision = 0
                  AND status = 'SUCCEEDED'""", Integer.class, organizationId, KEY, Date.valueOf(basis)) > 0;
    }

    public LocalDate today(long organizationId) {
        return states.today(states.settings(organizationId).zone());
    }
}
