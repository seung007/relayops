package com.relayops.commerce;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

// f0 검증 설정에서는 설정값과 관계없이 만들지 않는다(F0 준비 문서 3-5절). 환경 변수가 YAML보다 우선해도 이 조건은 못 넘는다.
@Configuration
@Profile("!f0")
@EnableScheduling
@ConditionalOnProperty(name="relayops.commerce.worker-enabled",havingValue="true",matchIfMissing=true)
public class CancellationWorker {
    private static final Logger log=LoggerFactory.getLogger(CancellationWorker.class);
    private final CancellationService service;
    public CancellationWorker(CancellationService service) { this.service=service; }

    @Scheduled(fixedDelayString="${relayops.commerce.poll-ms:1000}")
    public void poll() {
        for(var task:service.dueTasks()) {
            long id=CancellationService.number(task,"id");
            try { service.run(CancellationService.number(task,"organization_id"),id,null); }
            catch(RuntimeException failure) { log.error("Cancellation task {} could not be processed; durable state retained",id,failure); }
        }
    }
}
