package com.relayops.observability;

import com.relayops.crm.state.CrmProfile;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CRM 작업·발송·회복 지표(관측 R5). 이름표는 작업 키(job_key, Prometheus의 job과 겹치지 않게)·상태·응답 코드처럼 정해진 값만 쓴다. 회사·고객·주문·실행 번호는 이름표에 넣지 않는다.
 * 원장 표에서 읽는 값(발송 상태별 건수, 작업 마지막 성공 경과, 만료된 실행권)은 30초에 한 번만 다시 센다(수집 주기와 같음).
 * 예약 실행·발송 스캔이 켜졌는지도 지표로 내서, 꺼진 환경에서 "마지막 성공이 오래됨" 알림이 울리지 않게 한다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
public class CrmMeters implements MeterBinder {
    private static final Logger log = LoggerFactory.getLogger(CrmMeters.class);
    static final Set<String> ATTEMPT_STATUSES = Set.of("SCHEDULED", "ACCEPTED", "UNKNOWN", "FAILED", "SKIPPED", "EXPIRED", "BLOCKED");
    static final List<String> ATTEMPT_STATUSES_WITH_OTHER = List.of("SCHEDULED", "ACCEPTED", "UNKNOWN", "FAILED", "SKIPPED", "EXPIRED", "BLOCKED", "OTHER");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,47}");
    private static final Pattern JOB = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    static final Duration REFRESH = Duration.ofSeconds(30);

    private final JdbcTemplate db;
    private final boolean schedulerEnabled;
    private final boolean dispatchScanEnabled;
    private final Map<String, Long> attemptCounts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Double> policyValues = new java.util.concurrent.ConcurrentHashMap<>();
    private MultiGauge lastSuccessAge;
    private MultiGauge staleRuns;
    private volatile long refreshedAt;
    private volatile double lastRefreshFailed;

    public CrmMeters(JdbcTemplate db, @Value("${relayops.crm.synthetic.scheduler-enabled:false}") boolean schedulerEnabled,
                     @Value("${relayops.crm.flow-dispatch.scan-enabled:false}") boolean dispatchScanEnabled) {
        this.db = db;
        this.schedulerEnabled = schedulerEnabled;
        this.dispatchScanEnabled = dispatchScanEnabled;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("relayops.crm.scheduler.enabled", () -> schedulerEnabled ? 1 : 0).description("하루 예약 실행이 켜졌는가").register(registry);
        Gauge.builder("relayops.crm.dispatch.scan.enabled", () -> dispatchScanEnabled ? 1 : 0).description("흐름 메시지 발송 스캔이 켜졌는가").register(registry);
        // 상태 목록이 정해져 있어 처음 수집부터 모든 상태가 나오게 상태마다 게이지를 둔다(값은 30초마다 다시 센 것)
        for (String status : ATTEMPT_STATUSES_WITH_OTHER) {
            Gauge.builder("relayops.crm.message.attempts", this, meters -> meters.attempts(status))
                    .tag("status", status).description("흐름 메시지 시도 상태별 건수(전 회사 합)").register(registry);
        }
        lastSuccessAge = MultiGauge.builder("relayops.job.last.success.age").baseUnit("seconds").description("작업별 마지막 성공 뒤 지난 시간").register(registry);
        staleRuns = MultiGauge.builder("relayops.job.runs.stale").description("실행권이 만료됐는데 RUNNING으로 남은 실행 수").register(registry);
        Gauge.builder("relayops.policy.index.active.companies", this, meters -> meters.policy("companies"))
                .description("사용 중 정책 색인 판이 있는 회사 수").register(registry);
        Gauge.builder("relayops.policy.index.last.switch.age", this, meters -> meters.policy("age")).baseUnit("seconds")
                .description("가장 최근 정책 색인 판 전환 뒤 지난 시간").register(registry);
        // 수집 요청이 올 때 30초가 지났으면 다시 센다. 실패해도 수집은 막지 않고 직전 값을 둔다.
        Gauge.builder("relayops.crm.meters.refresh.failed", this, CrmMeters::refreshIfDue).description("원장 지표 다시 세기 실패(1)").register(registry);
    }

    double policy(String key) {
        refreshIfDue();
        return policyValues.getOrDefault(key, Double.NaN);
    }

    double attempts(String status) {
        refreshIfDue();
        return attemptCounts.getOrDefault(status, 0L);
    }

    synchronized double refreshIfDue() {
        long now = System.currentTimeMillis();
        if (now - refreshedAt < REFRESH.toMillis()) return lastRefreshFailed;
        refreshedAt = now;
        try {
            Map<String, Long> counts = new java.util.HashMap<>();
            for (String status : ATTEMPT_STATUSES_WITH_OTHER) counts.put(status, 0L);
            db.query("SELECT status, count(*) AS n FROM crm_message_attempts GROUP BY status", rs -> {
                String status = ATTEMPT_STATUSES.contains(rs.getString("status")) ? rs.getString("status") : "OTHER";
                counts.merge(status, rs.getLong("n"), Long::sum);
            });
            attemptCounts.putAll(counts);

            List<MultiGauge.Row<?>> ages = new ArrayList<>();
            List<MultiGauge.Row<?>> stale = new ArrayList<>();
            db.query("""
                    SELECT job_key,
                           EXTRACT(EPOCH FROM now() - max(finished_at) FILTER (WHERE status = 'SUCCEEDED')) AS age,
                           count(*) FILTER (WHERE status = 'RUNNING' AND lease_until < now()) AS stale
                    FROM job_runs GROUP BY job_key""", rs -> {
                String job = rs.getString("job_key");
                if (!JOB.matcher(job).matches()) return;
                double age = rs.getDouble("age");
                if (!rs.wasNull()) ages.add(MultiGauge.Row.of(Tags.of("job_key", job), age));
                stale.add(MultiGauge.Row.of(Tags.of("job_key", job), rs.getLong("stale")));
            });
            db.query("SELECT count(*) AS n, EXTRACT(EPOCH FROM now() - max(switched_at)) AS age FROM policy_index_active", rs -> {
                policyValues.put("companies", (double) rs.getLong("n"));
                double age = rs.getDouble("age");
                if (rs.wasNull()) policyValues.remove("age"); else policyValues.put("age", age);
            });
            lastSuccessAge.register(ages, true);
            staleRuns.register(stale, true);
            return lastRefreshFailed = 0;
        } catch (RuntimeException failure) {
            log.warn("crm meters refresh failed: {}", failure.getClass().getSimpleName());
            return lastRefreshFailed = 1;
        }
    }

    /** FAKE 대행사 호출 응답(ACCEPTED·HTTP_429·TIMEOUT_NOT_ACCEPTED 등). */
    public static void fakeCall(String response) {
        Metrics.counter("relayops.fake.channel.calls", "response", code(response)).increment();
    }

    /** 발송 진행에서 생긴 일: RETRY_SCHEDULED, RETRY_EXHAUSTED, BUDGET_DEFERRED, AD_CAP, STEP_VALIDITY_PASSED, RECONCILED_ACCEPTED 등. */
    public static void dispatch(String outcome) {
        Metrics.counter("relayops.flow.dispatch.events", "event", code(outcome)).increment();
    }

    /** 하루 실행 한 번(시도 하나)의 걸린 시간과 결과. 이어서 한 시도(attempt 2 이상)는 따로 센다. */
    public static void jobRun(String job, String result, int attemptNo, Duration took) {
        String key = job != null && JOB.matcher(job).matches() ? job : "other";
        Timer.builder("relayops.job.run").tags("job_key", key, "result", code(result)).register(Metrics.globalRegistry).record(took);
        if (attemptNo > 1) Counter.builder("relayops.job.resumes").tags("job_key", key).register(Metrics.globalRegistry).increment();
    }

    static String code(String value) {
        return value != null && CODE.matcher(value).matches() ? value : "OTHER";
    }
}
