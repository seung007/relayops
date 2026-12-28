package com.relayops.crm.recovery;

import java.time.LocalDate;

/** 시험이 배정 군을 고르게 하는 도우미. 배정 식을 베끼지 않고 실제 식({@link RecoveryService#bucket})을 그대로 부른다. */
public final class RecoveryGroups {
    private RecoveryGroups() {}

    public static boolean isControl(long organizationId, long customerId, LocalDate episodeStart, int controlPercent) {
        return RecoveryService.bucket(organizationId, customerId, episodeStart) < controlPercent;
    }
}
