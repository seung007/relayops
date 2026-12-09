package com.relayops.ax.queue;

import com.relayops.ax.AiOrchestrationService;
import com.relayops.runtime.OnAiWorkerRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * 대기열 워커(2026-11-05 결정 기록 "대기열 워커"). cs_ai_jobs에서 AI 분석할 일을 꺼내 트랜잭션 밖에서 분석을 부르고, 실행 번호가 같을 때만 끝낸다.
 * 빈 자리만큼만 꺼내므로 꺼내 놓고 실행권을 날리지 않는다. 역할 ALL(Compose)과 AI_WORKER에서만 돌고, 예약·스캔은 하지 않아 여러 개로 늘려도 겹치지 않는다.
 * AI 호출 실패(시간 초과, 오류 응답)는 AiOrchestrationService가 지금처럼 상담사 이관으로 처리한다. 여기서 다시 미루는 것은 DB 오류처럼 예상하지 못한 실패뿐이다.
 */
@Component
@Conditional(OnAiWorkerRole.class)
@ConditionalOnProperty(name = "relayops.cs.ai-queue.enabled", havingValue = "true")
class CsAiJobWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(CsAiJobWorker.class);
    /** 다시 미루는 간격: 5초, 15초, 45초에 무작위 0~50%를 더해 한꺼번에 몰리지 않게 한다 */
    private static final long[] BACKOFF_MS = {5_000, 15_000, 45_000};

    private final CsAiJobs jobs;
    private final AiOrchestrationService ai;
    private final int concurrency;
    private final Duration poll;
    private final Duration lease;
    private final int maxAttempts;
    private final String owner;
    private final Semaphore slots;
    private final MeterRegistry meters;
    private final Timer duration;
    private ScheduledExecutorService poller;
    private ExecutorService runners;

    CsAiJobWorker(CsAiJobs jobs, AiOrchestrationService ai, MeterRegistry meters,
                  @Value("${relayops.cs.ai-queue.concurrency:4}") int concurrency,
                  @Value("${relayops.cs.ai-queue.poll:PT0.2S}") Duration poll,
                  @Value("${relayops.cs.ai-queue.lease:PT60S}") Duration lease,
                  @Value("${relayops.cs.ai-queue.max-attempts:3}") int maxAttempts,
                  @Value("${relayops.pod-name:${HOSTNAME:local}}") String podName) {
        this.jobs = jobs;
        this.ai = ai;
        this.meters = meters;
        this.concurrency = Math.max(1, concurrency);
        this.poll = poll;
        this.lease = lease;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.owner = "cs-ai:" + podName + ":" + UUID.randomUUID().toString().substring(0, 8);
        this.slots = new Semaphore(this.concurrency);
        this.duration = Timer.builder("relayops.cs.ai.job.duration").description("AI 분석 할 일 한 건 처리 시간(꺼낸 뒤부터)").register(meters);
        Gauge.builder("relayops.cs.ai.queue.ready", jobs, CsAiJobs::readyCount).description("시작 전인 AI 분석 할 일 수").register(meters);
        Gauge.builder("relayops.cs.ai.queue.oldest.seconds", jobs, CsAiJobs::oldestReadySeconds).description("가장 오래 기다린 할 일의 대기 시간").register(meters);
        Gauge.builder("relayops.cs.ai.worker.busy", slots, s -> this.concurrency - s.availablePermits()).register(meters);
    }

    @Override
    public synchronized void start() {
        runners = Executors.newFixedThreadPool(concurrency, r -> new Thread(r, "cs-ai-job"));
        poller = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "cs-ai-job-poller"));
        poller.scheduleWithFixedDelay(this::poll, poll.toMillis(), poll.toMillis(), TimeUnit.MILLISECONDS);
        log.info("cs ai job worker started owner={} concurrency={} lease={}", owner, concurrency, lease);
    }

    @Override
    public synchronized void stop() {
        // 새로 꺼내기만 멈춘다. 처리 중인 일은 끝나거나, 실행권이 지나면 다른 워커가 이어받는다
        if (poller != null) poller.shutdownNow();
        if (runners != null) runners.shutdown();
        poller = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return poller != null;
    }

    void poll() {
        int free = slots.availablePermits();
        if (free == 0) return;
        List<CsAiJobs.Job> taken;
        try {
            taken = jobs.claim(owner, free, lease);
        } catch (RuntimeException failure) {
            log.warn("cs ai job claim failed", failure);
            return;
        }
        for (CsAiJobs.Job job : taken) {
            slots.acquireUninterruptibly();
            try {
                runners.execute(() -> run(job));
            } catch (RuntimeException rejected) {
                slots.release();
                log.warn("cs ai job {} not started; lease will expire and another worker takes it", job.id(), rejected);
            }
        }
    }

    void run(CsAiJobs.Job job) {
        Timer.Sample sample = Timer.start(meters);
        try {
            ai.analyzeLatest(job.organizationId(), job.conversationId());
            count(jobs.complete(job) ? "done" : "lost");
        } catch (RuntimeException failure) {
            long base = BACKOFF_MS[Math.min(job.attempts(), BACKOFF_MS.length) - 1];
            long delay = base + ThreadLocalRandom.current().nextLong(base / 2 + 1);
            CsAiJobs.Outcome outcome = jobs.retryLater(job, Duration.ofMillis(delay), maxAttempts, failure.toString());
            count(outcome.name().toLowerCase());
            log.warn("cs ai job {} case={} attempt={} {}", job.id(), job.conversationId(), job.attempts(), outcome, failure);
        } finally {
            sample.stop(duration);
            slots.release();
        }
    }

    private void count(String result) {
        Counter.builder("relayops.cs.ai.jobs").tag("result", result).register(meters).increment();
    }
}
