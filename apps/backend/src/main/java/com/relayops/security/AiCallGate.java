package com.relayops.security;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * AI 서버 호출을 켤지 정한다. 기본 설정은 지금처럼 relayops.ai.enabled 값을 그대로 따른다.
 * f0 설정에서는 환경 변수·실행 인자로 relayops.ai.enabled=true를 넣어도 언제나 끈다(F0 준비 문서 3-5절).
 * 예외는 CS 상담 분석 하나다. 상담 대기열(relayops.cs.ai-queue.enabled)을 켠 경우에만 f0에서도
 * 클러스터 안쪽 AI 서버 호출을 허용한다. 고객 의견·요약·초안 분석은 f0에서 계속 끈다.
 * 호출하는 쪽 빈은 그대로 두고 호출만 막아서, 그 빈에 기대는 다른 서비스의 의존성이 깨지지 않는다.
 */
@Component
public class AiCallGate {
    private final boolean f0;
    private final boolean csQueue;

    public AiCallGate(Environment environment) {
        this.f0 = environment.acceptsProfiles(Profiles.of(F0Profile.NAME));
        this.csQueue = environment.getProperty("relayops.cs.ai-queue.enabled", Boolean.class, false);
    }

    public boolean permits(boolean configured) {
        return configured && !f0;
    }

    /** CS 상담 분석 전용. f0이어도 상담 대기열을 켰으면 허용한다. */
    public boolean permitsCsAnalysis(boolean configured) {
        return configured && (!f0 || csQueue);
    }
}
