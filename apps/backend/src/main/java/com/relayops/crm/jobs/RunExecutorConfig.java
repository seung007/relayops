package com.relayops.crm.jobs;

import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 직원이 시작한 긴 작업(하루 실행·과거 날짜 정정)을 돌리는 정해진 크기의 실행기. 두 개를 동시에 돌리고 네 개까지 기다리게 하며, 그 이상은
 * 거절해 요청이 EXECUTOR_BUSY로 바로 끝난다(무한정 쌓지 않음). 서버를 끌 때 기다리지 않는다: 실행권이 만료되면 같은 요청이 커서 다음부터 이어 간다.
 */
@Configuration
@Profile(CrmProfile.WITH_F0)
class RunExecutorConfig {
    static final String NAME = "crmRunExecutor";

    @Bean(NAME)
    ThreadPoolTaskExecutor crmRunExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(4);
        executor.setThreadNamePrefix("crm-run-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }
}
