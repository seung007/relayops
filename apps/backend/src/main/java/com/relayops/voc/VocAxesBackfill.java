package com.relayops.voc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import com.relayops.runtime.OnBackgroundRole;
import org.springframework.context.annotation.Conditional;

/** 기동 때 빠진 파생 축 행(설계 v6 D22)과 안전 표현 기록(D21)을 채운다. 결정론이라 몇 번 돌려도 결과가 같다. */
@Component
@Conditional(OnBackgroundRole.class) // API 역할 복제본에서는 만들지 않음(한 곳에서만 돈다)
class VocAxesBackfill {
    private static final Logger log = LoggerFactory.getLogger(VocAxesBackfill.class);
    private final VocService service;
    private final SafetyFlagRecorder safetyFlags;

    VocAxesBackfill(VocService service, SafetyFlagRecorder safetyFlags) {
        this.service = service;
        this.safetyFlags = safetyFlags;
    }

    @EventListener(ApplicationReadyEvent.class)
    void fill() {
        int filled = service.backfillAxes();
        if (filled > 0) log.info("VOC 파생 축 {}건 채움", filled);
        int flags = safetyFlags.backfill();
        if (flags > 0) log.info("안전 표현 기록 {}건 채움", flags);
    }
}
