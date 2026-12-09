package com.relayops.runtime;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 예약 실행·발송 스캔·정책 색인 발행·기동 보정·합성 시드처럼 한 곳에서만 돌아야 하는 일. 역할이 ALL(기본, Compose)이나 WORKER일 때만 빈을 만든다
 * (API와 AI_WORKER는 제외).
 * API 복제본 여러 개가 같은 예약·스캔을 겹쳐 시작하지 않게 한다.
 */
public class OnBackgroundRole implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        RuntimeRole.Role role = RuntimeRole.parse(context.getEnvironment().getProperty(RuntimeRole.PROPERTY, "all"));
        // AI_WORKER는 AI 분석 대기열만 처리한다. 예약·스캔을 맡기면 늘린 개수만큼 겹쳐 돈다
        return role == RuntimeRole.Role.ALL || role == RuntimeRole.Role.WORKER;
    }
}
