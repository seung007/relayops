package com.relayops.crm.flow;

import com.relayops.crm.jobs.BusinessClock;
import com.relayops.crm.state.CrmProfile;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/**
 * 흐름 메시지 발송 스캔(부록 B-9 실행 순서 4·5): 1초마다 회사별로 예약 시각이 된 메시지를 최대 100건 진행하고, 결과 미상은 5분마다 같은 키 조회로 대사한다.
 * 회사 발송 한도(기본 분당 60건)는 보내는 쪽({@link ConsumableFlowService})이 지킨다. 켜야만 돈다(`relayops.crm.flow-dispatch.scan-enabled=true`).
 * 일꾼 여럿은 진입 번호로 나눠 같은 진입을 겹쳐 잡지 않고, 같은 고객은 고객 게이트 잠금으로 차례가 된다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
@EnableScheduling
@ConditionalOnProperty(name = "relayops.crm.flow-dispatch.scan-enabled", havingValue = "true")
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
class FlowDispatchScanner {
    private static final Logger log = LoggerFactory.getLogger(FlowDispatchScanner.class);
    static final Duration RECONCILE_EVERY = Duration.ofMinutes(5);

    private final JdbcTemplate db;
    private final ConsumableFlowService flows;
    private final BusinessClock clock;
    private final int perTick;
    private final int workers;
    private final ExecutorService pool;
    private Instant lastReconcile = Instant.EPOCH;

    FlowDispatchScanner(JdbcTemplate db, ConsumableFlowService flows, BusinessClock clock,
                        @Value("${relayops.crm.flow-dispatch.per-tick:100}") int perTick,
                        @Value("${relayops.crm.flow-dispatch.workers:1}") int workers) {
        this.db = db;
        this.flows = flows;
        this.clock = clock;
        this.perTick = perTick;
        this.workers = Math.max(1, workers);
        this.pool = Executors.newFixedThreadPool(this.workers);
    }

    @Scheduled(fixedDelayString = "${relayops.crm.flow-dispatch.scan-interval:PT1S}")
    void scan() {
        Instant now = clock.now();
        boolean reconcile = !now.isBefore(lastReconcile.plus(RECONCILE_EVERY));
        // 긴급 멈춤 회사는 건너뛴다(멈춘 동안 예약이 쌓여도 스캔이 같은 행을 계속 잡지 않게)
        for (Long org : db.queryForList("SELECT organization_id FROM crm_flows WHERE flow_key = ? AND NOT emergency_paused", Long.class,
                ConsumableFlowService.FLOW)) {
            try {
                if (reconcile) flows.reconcileUnknown(org, now, perTick);
                List<Future<Integer>> parts = new ArrayList<>();
                for (int i = 0; i < workers; i++) {
                    int worker = i;
                    parts.add(pool.submit(() -> flows.dispatchDue(org, now, Math.max(1, perTick / workers), worker, workers)));
                }
                for (Future<Integer> part : parts) part.get();
            } catch (Exception failure) {
                log.error("Flow dispatch scan failed for organization {}", org, failure);
            }
        }
        if (reconcile) lastReconcile = now;
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
    }
}
