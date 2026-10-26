package com.relayops.crm.synthetic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 합성 설정이 실제 회사 DB·원격 AI 주소에서 뜨지 않게 막는 검사(부록 B-8 "CRM 합성 통합 검증 설정"). */
class SyntheticEnvironmentGuardTest {
    static final List<String> SYNTHETIC = List.of("RelayOps Demo", "F0 시험 회사 A", "F0 시험 회사 B");

    @Test
    void startsOnlyWithAcknowledgementSyntheticCompaniesAndALoopbackPython() {
        assertThatCode(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://127.0.0.1:8000")).doesNotThrowAnyException();
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, null, "http://localhost:8000")).hasMessageContaining("acknowledged");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(List.of("F0 시험 회사 A", "진짜 쇼핑몰"), "true", "http://localhost:8000"))
                .hasMessageContaining("합성");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "https://ai.example.com")).hasMessageContaining("loopback");
    }
}
