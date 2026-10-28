package com.relayops.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kubernetes 안에서도 프록시 머리글은 앱의 신뢰 프록시 규칙으로만 읽는다(K02). Spring Boot는 Kubernetes를 알아채면 forward-headers-strategy를
 * native로 바꿔 Tomcat이 원격 주소를 X-Forwarded-For로 덮어쓰는데, 그러면 신뢰한 입구가 붙인 공개 HTTPS 표시를 보고도 Secure를 붙이지 못한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.main.cloud-platform=kubernetes", "relayops.auth.trusted-proxies=127.0.0.1/32"})
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class KubernetesForwardHeadersTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;

    String sessionCookie(String publicHttps, String forwardedProto) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/console/auth/csrf"))
                .header("X-Forwarded-For", "203.0.113.5");
        if (publicHttps != null) request.header(PublicHttpsCookieSerializer.PUBLIC_HTTPS_HEADER, publicHttps);
        if (forwardedProto != null) request.header("X-Forwarded-Proto", forwardedProto);
        HttpResponse<Void> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.discarding());
        return response.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("RELAYOPS_SESSION=")).findFirst().orElse("");
    }

    @Test
    void trustedGatewayMarkStillGivesSecureCookieOnKubernetes() throws Exception {
        assertThat(sessionCookie("1", null)).as("신뢰한 입구의 공개 HTTPS 표시 → Secure").contains("Secure").contains("HttpOnly").contains("SameSite=Lax");
        assertThat(sessionCookie(null, null)).as("표시 없음 → Secure 없음").doesNotContain("Secure");
        assertThat(sessionCookie(null, "https")).as("X-Forwarded-Proto는 믿지 않음").doesNotContain("Secure");
    }
}
