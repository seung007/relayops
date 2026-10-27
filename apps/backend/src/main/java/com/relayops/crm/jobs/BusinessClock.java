package com.relayops.crm.jobs;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

/**
 * CRM 하루 실행·흐름 판단이 쓰는 업무 시각. 운영은 늘 실제 시각(UTC)이다.
 * 격리된 합성 환경(crm-synthetic)에서만 기동 설정 `relayops.crm.synthetic.business-clock-offset`(예: P2D)으로 실제 시각에서 일정하게 떨어진
 * 업무 시각을 쓸 수 있다(무료 배포 최종 보강 R2: 흐름을 켠 뒤에 유효 대상이 생기는 장면을 실제 대기 없이 만든다). 바꾸는 주소는 없고 기동 때만 정한다.
 */
@Component
public class BusinessClock {
    public static final String OFFSET = "relayops.crm.synthetic.business-clock-offset";
    private final Clock clock;
    private final Duration offset;

    @org.springframework.beans.factory.annotation.Autowired
    public BusinessClock(Environment environment) {
        this(offset(environment));
    }

    BusinessClock(Duration offset) {
        this.offset = offset;
        this.clock = offset.isZero() ? Clock.systemUTC() : Clock.offset(Clock.systemUTC(), offset);
    }

    private static Duration offset(Environment environment) {
        String value = environment.getProperty(OFFSET, "");
        if (value.isBlank()) return Duration.ZERO;
        if (!Arrays.asList(environment.getActiveProfiles()).contains("crm-synthetic")) {
            throw new IllegalStateException(OFFSET + "은 crm-synthetic 설정에서만 쓸 수 있습니다.");
        }
        return Duration.parse(value);
    }

    public Instant now() {
        return clock.instant();
    }

    public Clock clock() {
        return clock;
    }

    public Duration offset() {
        return offset;
    }
}
