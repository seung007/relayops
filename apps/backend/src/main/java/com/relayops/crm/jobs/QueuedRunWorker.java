package com.relayops.crm.jobs;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateCorrections;
import com.relayops.runtime.RuntimeRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 작업자 역할(relayops.runtime.role=worker)에서만 돈다. API 복제본이 넘겨 둔 긴 작업(하루 실행·과거 날짜 정정)을 DB에서 잡아 같은 실행기로 돌린다.
 * 새 메시지 브로커 없이 job_runs·crm_state_corrections의 실행권을 그대로 쓴다: 잡기는 SKIP LOCKED, 쓰기는 기존 실행권 울타리(fencing)로 막는다.
 * 실행기에 빈자리가 있을 때만 잡는다(잡아 놓고 대기열에서 실행권을 날리지 않음). 스프링 예약 기능(@EnableScheduling)을 켜지 않고 자기 스레드 하나로
 * 돈다: 켜면 지금 Compose에서 꺼져 있는 다른 주기 작업까지 함께 깨어나기 때문이다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
@ConditionalOnProperty(name = RuntimeRole.PROPERTY, havingValue = "worker")
class QueuedRunWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(QueuedRunWorker.class);
    private final DailyCustomerRuns runs;
    private final List<DailyCustomerRuns.Job> jobs;
    private final CustomerStateCorrections corrections;
    private final ThreadPoolTaskExecutor executor;
    private final Duration every;
    private ScheduledExecutorService poller;

    QueuedRunWorker(DailyCustomerRuns runs, List<DailyCustomerRuns.Job> jobs, CustomerStateCorrections corrections,
                    @Qualifier(RunExecutorConfig.NAME) ThreadPoolTaskExecutor executor,
                    @Value("${relayops.runtime.worker.poll:PT1S}") Duration every) {
        this.runs = runs;
        this.jobs = jobs;
        this.corrections = corrections;
        this.executor = executor;
        this.every = every;
    }

    @Override
    public synchronized void start() {
        poller = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "queued-run-poller"));
        poller.scheduleWithFixedDelay(this::poll, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
        log.info("queued run worker started, poll every {}", every);
    }

    @Override
    public synchronized void stop() {
        // 새로 잡기만 멈춘다. 돌던 작업은 실행권이 만료되면 다른 작업자나 직원의 이어 가기로 커서 다음부터 이어진다
        if (poller != null) poller.shutdownNow();
        poller = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return poller != null;
    }

    void poll() {
        while (free()) {
            Optional<Runnable> work = take();
            if (work.isEmpty()) return;
            executor.execute(() -> {
                try {
                    work.get().run();
                } catch (RuntimeException failure) {
                    log.error("queued run stopped unexpectedly; resume continues after the saved cursor", failure);
                }
            });
        }
    }

    private Optional<Runnable> take() {
        try {
            Optional<Runnable> daily = runs.takeQueued(jobs);
            return daily.isPresent() ? daily : corrections.takeQueued();
        } catch (RuntimeException failure) {
            log.warn("queued run poll failed", failure);
            return Optional.empty();
        }
    }

    private boolean free() {
        return executor.getActiveCount() < executor.getMaxPoolSize() && executor.getThreadPoolExecutor().getQueue().isEmpty();
    }
}
