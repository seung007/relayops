package com.relayops.crm.recovery;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** 실험 배정(설계서 부록 B-8 "회복 진입·확인 작업 첫 구현"): 같은 입력이면 같은 칸, 0~99, 고르게 퍼짐. */
class RecoveryBucketTest {
    @Test
    void bucketsAreDeterministicAndRoughlyUniform() {
        LocalDate start = LocalDate.of(2026, 10, 1);
        assertThat(RecoveryService.bucket(1, 2, start)).isEqualTo(RecoveryService.bucket(1, 2, start));
        int control = 0;
        for (long customer = 1; customer <= 10_000; customer++) {
            int bucket = RecoveryService.bucket(7, customer, start);
            assertThat(bucket).isBetween(0, 99);
            if (bucket < 10) control++;
        }
        assertThat(control).as("10% 대조군 근처").isBetween(850, 1150);
    }
}
