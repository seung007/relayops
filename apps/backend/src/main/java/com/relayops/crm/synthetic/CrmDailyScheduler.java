package com.relayops.crm.synthetic;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CustomerStateDailyRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/**
 * 합성 설정의 하루 실행 예약(부록 B-8 "CRM 합성 통합 검증 설정"). 예약 호출도 손 호출과 같은 job_run(회사·작업·기준일 하나)을 쓰므로
 * 같은 날 두 번째부터는 건너뛰고, 실패·실행권 만료는 같은 run으로 이어 간다. 순수 f0와 f0+crm에서는 이 빈이 생기지 않는다.
 */
@Configuration
@Profile(CrmSynthetic.WITH_F0_CRM)
@EnableScheduling
@ConditionalOnProperty(name = "relayops.crm.synthetic.scheduler-enabled", havingValue = "true")
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
public class CrmDailyScheduler {
    private static final Logger log = LoggerFactory.getLogger(CrmDailyScheduler.class);
    private final DailyCustomerRuns runs;
    private final List<DailyCustomerRuns.Job> jobs;
    private final JdbcTemplate db;
    private final ShadowClassifications shadow;

    public CrmDailyScheduler(DailyCustomerRuns runs, List<DailyCustomerRuns.Job> jobs, JdbcTemplate db, SyntheticEnvironmentGuard guard,
                             ShadowClassifications shadow) {
        this.runs = runs;
        // 상태 실행을 먼저: 흐름 진입은 오늘 상태 실행이 SUCCEEDED인 뒤에만 시작한다(작업 정의의 선행 조건으로도 막음)
        this.jobs = jobs.stream().sorted(java.util.Comparator.comparing(job -> !CustomerStateDailyRun.KEY.equals(job.key()))).toList();
        this.db = db;
        this.shadow = shadow;
    }

    @Scheduled(cron = "${relayops.crm.synthetic.scheduler-cron:0 10 0 * * *}", zone = "Asia/Seoul")
    public void tick() {
        for (Long organization : db.queryForList("SELECT id FROM organizations ORDER BY id", Long.class)) {
            // 사람 전용 고객사(설계서 2부 10장)는 상태·흐름·발송 하루 실행에서 빼고 그림자 유형 제안만 남긴다
            boolean humanOnly = Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM human_only_tenants WHERE organization_id = ?)", Boolean.class, organization));
            for (DailyCustomerRuns.Job job : humanOnly ? List.<DailyCustomerRuns.Job>of() : jobs) {
                // 자정을 넘겨 끊긴 지난 실행은 그 실행의 기준일·입력 경계로 먼저 끝낸다(오늘 실행과 섞지 않음)
                try {
                    for (Long earlier : runs.unfinishedBefore(job.key(), organization, runs.today(organization))) {
                        log.info("daily run {} org {} resume earlier run {} → {}", job.key(), organization, earlier,
                                runs.resumeNow(job, organization, earlier, DailyCustomerRuns.SYSTEM).map(DailyCustomerRuns.Run::status).orElse("NOT_FOUND"));
                    }
                } catch (RuntimeException failure) {
                    log.error("daily run {} org {} earlier resume failed", job.key(), organization, failure);
                }
                try {
                    DailyCustomerRuns.Run run = runs.runToday(job, organization, DailyCustomerRuns.SYSTEM);
                    log.info("daily run {} org {} → {} skipped={} busy={}", job.key(), organization, run.status(), run.skipped(), run.busy());
                } catch (RuntimeException failure) {
                    log.error("daily run {} org {} failed before claim", job.key(), organization, failure);
                }
            }
            try {
                log.info("type shadow run org {} → {}", organization, shadow.runOnce(organization));
            } catch (RuntimeException failure) {
                log.error("type shadow run org {} failed", organization, failure);
            }
        }
    }
}
