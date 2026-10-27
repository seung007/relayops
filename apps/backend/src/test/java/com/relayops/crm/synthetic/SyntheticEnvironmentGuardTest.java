package com.relayops.crm.synthetic;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Function;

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

    static Function<String, InetAddress[]> resolvesTo(String ip) {
        return host -> {
            try {
                return new InetAddress[]{InetAddress.getByName(ip)};
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    void aContainerHostNeedsTheAllowListAPrivateAddressAndAServiceToken() {
        String token = "compose-synthetic-token-0001";
        assertThatCode(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai:8000", "ai", token, resolvesTo("172.20.0.5")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai:8000", "", token, resolvesTo("172.20.0.5")))
                .as("허용 목록 없음").hasMessageContaining("internal-ai-hosts");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai:8000", "ai", token, resolvesTo("93.184.216.34")))
                .as("공인 주소로 풀림").hasMessageContaining("사설");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai:8000", "ai", token, host -> new InetAddress[0]))
                .as("풀리지 않음").hasMessageContaining("사설");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai:8000", "ai", "short", resolvesTo("10.0.0.7")))
                .as("토큰 짧음").hasMessageContaining("토큰");
        assertThatThrownBy(() -> SyntheticEnvironmentGuard.check(SYNTHETIC, "true", "http://ai.example.com:8000", "ai", token, resolvesTo("10.0.0.7")))
                .as("목록에 없는 이름").hasMessageContaining("internal-ai-hosts");
    }
}
