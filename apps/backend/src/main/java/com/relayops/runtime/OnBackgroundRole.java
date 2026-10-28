package com.relayops.runtime;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 예약 실행·발송 스캔·정책 색인 발행·기동 보정·합성 시드처럼 한 곳에서만 돌아야 하는 일. 역할이 ALL(기본, Compose)이나 WORKER일 때만 빈을 만든다.
 * API 복제본 여러 개가 같은 예약·스캔을 겹쳐 시작하지 않게 한다.
 */
public class OnBackgroundRole implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return RuntimeRole.parse(context.getEnvironment().getProperty(RuntimeRole.PROPERTY, "all")) != RuntimeRole.Role.API;
    }
}
