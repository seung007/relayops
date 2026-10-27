package com.relayops.security;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 로그인 실패 제한의 클라이언트 주소: 신뢰한 프록시에서 온 X-Forwarded-For만 읽고, 위조 머리글은 무시한다. */
class ClientAddressTest {
    @Test
    void withoutTrustedProxiesTheConnectionAddressIsUsedAndForwardedHeadersAreIgnored() {
        ClientAddress none = new ClientAddress("");
        assertThat(none.resolve("172.20.0.4", List.of("203.0.113.9"))).isEqualTo("172.20.0.4");
    }

    @Test
    void trustedProxiesPassTheRightmostUntrustedHop() {
        ClientAddress chain = new ClientAddress("172.20.0.0/16, 127.0.0.1");
        assertThat(chain.resolve("172.20.0.4", List.of("198.51.100.7, 172.20.0.2"))).as("Caddy → Next → Java").isEqualTo("198.51.100.7");
        assertThat(chain.resolve("172.20.0.4", List.of("1.2.3.4, 198.51.100.7, 172.20.0.2")))
                .as("고객이 앞에 넣은 위조 값은 건너뜀").isEqualTo("198.51.100.7");
        assertThat(chain.resolve("172.20.0.4", List.of("198.51.100.8", "172.20.0.2"))).as("머리글 여러 줄").isEqualTo("198.51.100.8");
        assertThat(chain.resolve("203.0.113.50", List.of("198.51.100.7"))).as("신뢰 대역 밖 연결이면 머리글 무시").isEqualTo("203.0.113.50");
        assertThat(chain.resolve("172.20.0.4", List.of("unknown, 172.20.0.2"))).as("주소가 아닌 값").isEqualTo("172.20.0.4");
        assertThat(chain.resolve("172.20.0.4", List.of())).isEqualTo("172.20.0.4");
        assertThat(new ClientAddress("::1/128").resolve("::1", List.of("2001:db8::5"))).isEqualTo("2001:db8:0:0:0:0:0:5");
    }

    @Test
    void misconfiguredProxyListsFailAtStart() {
        assertThatThrownBy(() -> new ClientAddress("proxy.internal")).hasMessageContaining("주소가 아닌");
        assertThatThrownBy(() -> new ClientAddress("10.0.0.0/40")).hasMessageContaining("대역");
    }
}
