package com.relayops.crm.state;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 직원용 고객 상태 조회가 읽는 발행 결과(부록 B-8 "고객 상태 조회의 발행 결과 읽기"). 요청 기준일 이하에서 가장 최근 활성 결과 하나를 읽고,
 * 활성 포인터·실행 행·고객 값을 한 SQL 문으로 읽어 상태·이유·근거가 같은 run/revision에서 온다. 읽기 전용 트랜잭션이라 조회가 재계산·발행·저장을 하지 못한다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class PublishedCustomerStates {
    public enum Status { CURRENT, PREVIOUS, NOT_IN_RUN, NOT_PUBLISHED }

    /** 결과 행의 근거: STORED, 또는 V42 이전 행이라 저장하지 않은 NOT_RETAINED. 새 실행은 근거가 빠지면 발행하지 않는다. */
    public enum Evidence { STORED, NOT_RETAINED }

    public record Published(long stateRunId, LocalDate basisDate, String purpose, int revision, Instant asOfAt, Instant publishedAt,
                            long settingsVersion, long inputWatermark, Long inputEventSeq, String resultHash, boolean inRun, String stage, String reasonCode,
                            String cycleSource, String explanation) {}

    /** requestedRunStatus: 요청 기준일의 정기(SCHEDULED·revision 0) 실행 상태. 행이 없으면 NOT_STARTED. */
    public record Read(Status status, LocalDate requestedBasisDate, String requestedRunStatus, Published published) {
        /** 결과 행이 없으면(NOT_IN_RUN·NOT_PUBLISHED) null. */
        public Evidence evidence() {
            if (published == null || !published.inRun()) return null;
            return published.explanation() == null ? Evidence.NOT_RETAINED : Evidence.STORED;
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate readOnly;

    PublishedCustomerStates(JdbcTemplate db, PlatformTransactionManager transactions) {
        this.db = db;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Read read(long organizationId, long customerId, LocalDate basis) {
        return readOnly.execute(tx -> {
            Published published = db.query("""
                    SELECT r.id, r.basis_date, r.purpose, r.revision, r.as_of_at, r.published_at, r.settings_version_id, r.input_watermark, r.input_event_seq, r.result_hash,
                           v.customer_id IS NOT NULL AS in_run, v.stage, v.reason_code, v.cycle_source, v.explanation::text AS explanation
                    FROM crm_state_active_runs a
                    JOIN customer_state_runs r ON r.organization_id = a.organization_id AND r.id = a.state_run_id
                    LEFT JOIN customer_state_values v ON v.organization_id = r.organization_id AND v.state_run_id = r.id AND v.customer_id = ?
                    WHERE a.organization_id = ? AND a.basis_date <= ?
                    ORDER BY a.basis_date DESC LIMIT 1""", (rs, n) -> new Published(rs.getLong("id"), rs.getObject("basis_date", LocalDate.class),
                    rs.getString("purpose"), rs.getInt("revision"), rs.getTimestamp("as_of_at").toInstant(),
                    rs.getTimestamp("published_at") == null ? null : rs.getTimestamp("published_at").toInstant(), rs.getLong("settings_version_id"),
                    rs.getLong("input_watermark"), (Long) rs.getObject("input_event_seq", Long.class), rs.getString("result_hash"), rs.getBoolean("in_run"), rs.getString("stage"),
                    rs.getString("reason_code"), rs.getString("cycle_source"), rs.getString("explanation")),
                    customerId, organizationId, Date.valueOf(basis)).stream().findFirst().orElse(null);
            String requestedRun = db.queryForList("""
                    SELECT status FROM job_runs WHERE organization_id = ? AND job_key = ? AND basis_date = ? AND purpose = 'SCHEDULED' AND revision = 0""",
                    String.class, organizationId, CustomerStateDailyRun.KEY, Date.valueOf(basis)).stream().findFirst().orElse("NOT_STARTED");
            Status status = published == null ? Status.NOT_PUBLISHED
                    : !published.inRun() ? Status.NOT_IN_RUN
                    : published.basisDate().equals(basis) ? Status.CURRENT : Status.PREVIOUS;
            return new Read(status, basis, requestedRun, published);
        });
    }
}
