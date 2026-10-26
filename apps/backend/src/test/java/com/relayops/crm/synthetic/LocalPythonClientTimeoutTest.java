package com.relayops.crm.synthetic;

import com.relayops.crm.cstype.TypeSuggestions;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 로컬 Python이 늦으면 5초 안에 실패로 끝나 부르는 쪽이 기존 경로로 간다(부록 B-8 "CRM 합성 통합 검증 설정"). */
class LocalPythonClientTimeoutTest {
    @Test
    void aSlowLocalPythonFailsWithinTheReadTimeout() throws Exception {
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/", exchange -> {
            try {
                Thread.sleep(8_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        slow.start();
        try {
            LocalPythonClient client = new LocalPythonClient("http://127.0.0.1:" + slow.getAddress().getPort(), "token-for-timeout-test", null);
            long started = System.nanoTime();
            assertThatThrownBy(() -> client.classify(new TypeSuggestions.Request("r", "1", "1", 1, List.of("x"), "t", "cs-route-map-v1", List.of("m"))))
                    .isInstanceOf(RestClientException.class);
            assertThat((System.nanoTime() - started) / 1_000_000).as("응답 제한 5초").isLessThan(7_000);
        } finally {
            slow.stop(0);
        }
    }
}
