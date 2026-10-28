package com.relayops.runtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 같은 이미지의 실행 역할(설계서 6부 3장 "Kubernetes 확장"). 기본 ALL은 지금 Compose와 같다: 요청을 받고, 긴 작업을 같은 프로세스에서 돌리고,
 * 예약·스캔·기동 보정도 한다. API는 요청만 받고 긴 작업은 실행권을 넘겨 두며(queued), WORKER는 넘겨 둔 작업과 예약·스캔·기동 보정만 한다.
 */
@Component
public class RuntimeRole {
    public static final String PROPERTY = "relayops.runtime.role";

    public enum Role { ALL, API, WORKER }

    private final Role role;

    public RuntimeRole(@Value("${" + PROPERTY + ":all}") String value) {
        this.role = parse(value);
    }

    public static Role parse(String value) {
        try {
            return Role.valueOf((value == null || value.isBlank() ? "all" : value.trim()).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException wrong) {
            // 잘못 적은 역할로 예약 작업이 두 곳에서 도는 일을 막는다: 시작을 멈춘다
            throw new IllegalStateException(PROPERTY + " must be all, api or worker: " + value, wrong);
        }
    }

    public Role role() {
        return role;
    }

    /** 직원이 시작한 긴 작업을 이 프로세스에서 돌리지 않고 작업자에게 넘긴다. */
    public boolean handsOffRuns() {
        return role == Role.API;
    }

    /** 넘겨 둔 긴 작업을 가져와 돌린다. */
    public boolean takesQueuedRuns() {
        return role == Role.WORKER;
    }
}
