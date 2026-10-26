package com.relayops.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;

/** FR-121 유예 종결을 주기적으로 실행한다. 판정은 {@link ConversationService#closeIfExpired}가 Case 잠금 안에서 한다. */
// f0 검증 설정에서는 설정값과 관계없이 만들지 않는다(F0 준비 문서 3-5절). 환경 변수가 YAML보다 우선해도 이 조건은 못 넘는다.
@Configuration
@Profile("!f0")
@EnableScheduling
@ConditionalOnProperty(name = "relayops.closure.worker-enabled", havingValue = "true", matchIfMissing = true)
public class GraceClosureWorker {
    private static final Logger log = LoggerFactory.getLogger(GraceClosureWorker.class);
    private final ConversationService conversations;

    public GraceClosureWorker(ConversationService conversations) {
        this.conversations = conversations;
    }

    @Scheduled(fixedDelayString = "${relayops.closure.poll-ms:60000}", initialDelayString = "${relayops.closure.initial-delay-ms:60000}")
    public void poll() {
        for (long[] candidate : conversations.graceClosureCandidates()) {
            try {
                conversations.closeIfExpired(candidate[0], candidate[1], Instant.now());
            } catch (RuntimeException failure) {
                log.error("Grace closure failed for case {}; will retry next poll", candidate[1], failure);
            }
        }
    }
}
