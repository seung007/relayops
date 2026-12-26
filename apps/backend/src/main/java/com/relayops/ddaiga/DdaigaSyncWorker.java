package com.relayops.ddaiga;

import com.relayops.crm.synthetic.ShadowClassifications;
import com.relayops.runtime.OnBackgroundRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 사이트 연결 차례(설계서 2부 10장). 기본 3분마다 가져오기 → 그림자 유형 제안(로컬 분류기, 합성 설정에서만 빈이 있음) → 돌려보내기 순서로 한 번씩 돈다.
 * `DDAIGA_SYNC_URL`이 없으면 빈 자체를 만들지 않는다(지금 동작 그대로). 비밀값이 없거나 시드 비밀번호가 저장소 기본값이면
 * 실제 문의를 받지 않는다(공개 저장소에 적힌 비밀번호로 실제 문의를 읽을 수 있게 되므로). 한 곳에서만 돌도록 배경 역할에서만 만든다.
 * 스프링 예약 기능(@EnableScheduling)을 켜지 않고 자기 스레드 하나로 돈다: 켜면 PC 묶음에서 꺼져 있는 다른 주기 작업까지 함께 깨어난다.
 */
@Component
@Conditional(OnBackgroundRole.class)
@ConditionalOnExpression("'${relayops.ddaiga.sync-url:}'.trim() != ''")
public class DdaigaSyncWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(DdaigaSyncWorker.class);
    static final String REPO_DEFAULT_SEED_PASSWORD = "f0-synthetic-Passw0rd!";

    private final DdaigaSiteClient site;
    private final DdaigaInbound inbound;
    private final DdaigaOutbound outbound;
    private final DdaigaSyncLog syncLog;
    private final HumanOnlyTenants tenants;
    private final ObjectProvider<ShadowClassifications> shadow;
    private final boolean seedPasswordIsDefault;
    private final ReentrantLock running = new ReentrantLock();
    private volatile boolean refusalLogged;
    private final Duration interval;
    private final Duration initialDelay;
    private ScheduledExecutorService timer;

    public DdaigaSyncWorker(DdaigaSiteClient site, DdaigaInbound inbound, DdaigaOutbound outbound, DdaigaSyncLog syncLog,
                            HumanOnlyTenants tenants, ObjectProvider<ShadowClassifications> shadow,
                            @Value("${relayops.f0.seed-password:}") String seedPassword) {
        this(site, inbound, outbound, syncLog, tenants, shadow, seedPassword, Duration.ofMinutes(3), Duration.ofSeconds(30));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DdaigaSyncWorker(DdaigaSiteClient site, DdaigaInbound inbound, DdaigaOutbound outbound, DdaigaSyncLog syncLog,
                            HumanOnlyTenants tenants, ObjectProvider<ShadowClassifications> shadow,
                            @Value("${relayops.f0.seed-password:}") String seedPassword,
                            @Value("${relayops.ddaiga.interval:PT3M}") Duration interval,
                            @Value("${relayops.ddaiga.initial-delay:PT30S}") Duration initialDelay) {
        this.interval = interval;
        this.initialDelay = initialDelay;
        this.site = site;
        this.inbound = inbound;
        this.outbound = outbound;
        this.syncLog = syncLog;
        this.tenants = tenants;
        this.shadow = shadow;
        this.seedPasswordIsDefault = REPO_DEFAULT_SEED_PASSWORD.equals(seedPassword);
    }

    public boolean enabled() {
        return site.configured() && !seedPasswordIsDefault;
    }

    @Override
    public synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "ddaiga-sync");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::tickSafely, initialDelay.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        log.info("ddaiga sync timer started, every {} (enabled={})", interval, enabled());
    }

    @Override
    public synchronized void stop() {
        if (timer != null) timer.shutdownNow();
        timer = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }

    private void tickSafely() {
        try {
            tick();
        } catch (RuntimeException e) {
            log.error("ddaiga sync tick failed: {}", e.getClass().getSimpleName()); // 예외로 반복이 끊기지 않게
        }
    }

    public void tick() {
        if (!site.configured()) return;
        if (seedPasswordIsDefault) {
            if (!refusalLogged) {
                refusalLogged = true;
                tenants.organizationId(HumanOnlyTenants.DDAIGA).ifPresent(org ->
                        syncLog.append(org, DdaigaSyncLog.Direction.WORKER, 0, "REFUSED_DEFAULT_SEED_PASSWORD", null, 0));
                log.error("ddaiga sync not started: RELAYOPS_F0_SEED_PASSWORD is the repository default. Set a new value first (DEPLOYMENT 17).");
            }
            return;
        }
        runOnce();
    }

    /** 한 차례. 겹쳐 돌지 않는다. 한 단계가 실패해도 다음 단계는 돈다(받은 문의의 제안·이미 쓴 답 보내기를 막지 않게). */
    public void runOnce() {
        if (!running.tryLock()) return;
        try {
            Long org = tenants.organizationId(HumanOnlyTenants.DDAIGA).orElse(null);
            if (org == null) return;
            try {
                inbound.runOnce();
            } catch (RuntimeException e) {
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, "ERROR_" + e.getClass().getSimpleName(), null, 0);
                log.error("ddaiga inbound failed: {}", e.getClass().getSimpleName());
            }
            ShadowClassifications classifier = shadow.getIfAvailable();
            if (classifier != null) {
                try {
                    classifier.runOnce(org);
                } catch (RuntimeException e) {
                    log.warn("ddaiga shadow suggestion failed: {}", e.getClass().getSimpleName());
                }
            }
            try {
                outbound.runOnce();
            } catch (RuntimeException e) {
                syncLog.append(org, DdaigaSyncLog.Direction.REPLY, 0, "ERROR_" + e.getClass().getSimpleName(), null, 0);
                log.error("ddaiga outbound failed: {}", e.getClass().getSimpleName());
            }
        } finally {
            running.unlock();
        }
    }
}
