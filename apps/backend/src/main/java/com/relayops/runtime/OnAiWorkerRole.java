package com.relayops.runtime;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** CS 문의의 AI 분석 대기열을 처리하는 역할. ALL(Compose 한 프로세스)이나 AI_WORKER일 때만 빈을 만든다. */
public class OnAiWorkerRole implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        RuntimeRole.Role role = RuntimeRole.parse(context.getEnvironment().getProperty(RuntimeRole.PROPERTY, "all"));
        return role == RuntimeRole.Role.ALL || role == RuntimeRole.Role.AI_WORKER;
    }
}
