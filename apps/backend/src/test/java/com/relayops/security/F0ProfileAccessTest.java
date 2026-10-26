package com.relayops.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * F0 검증 설정의 허용 목록(F0 준비 문서 3-3절)을 실제 HTTP로 확인한다.
 * 앱에 등록된 모든 컨트롤러 주소를 꺼내 인증 주소 5개를 뺀 나머지(직원·고객·내부)와 actuator 기타 주소에
 * 세션 없이 401 UNAUTHENTICATED, 로그인 세션으로 403 FEATURE_NOT_ENABLED가 나오고 컨트롤러가 한 번도 실행되지 않는지 본다.
 * 상태 확인 주소 health·liveness·readiness는 세션 없이 통과한다. 이는 검증 환경 규칙이며 실제 고객 인증 정책이 아니다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class F0ProfileAccessTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final List<String> HANDLED = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class ControllerCounter implements WebMvcConfigurer {
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(new HandlerInterceptor() {
                @Override
                public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                    HANDLED.add(request.getMethod() + " " + request.getRequestURI());
                    return true;
                }
            });
        }
    }

    record Target(String method, String path) {}

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        HANDLED.clear();
    }

    /** 등록된 컨트롤러 주소 전부. 경로 변수는 1로 채운다. */
    List<Target> blockedControllerTargets() {
        List<Target> targets = new ArrayList<>();
        for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                String path = pattern.replaceAll("\\{[^}]+}", "1");
                for (RequestMethod method : methods.isEmpty() ? Set.of(RequestMethod.GET) : methods) {
                    Target target = new Target(method.name(), path);
                    if (!F0AccessFilter.ALLOWED.contains(target.method() + " " + target.path())) targets.add(target);
                }
            }
        }
        return targets;
    }

    static final List<Target> OTHER_TARGETS = List.of(
            new Target("GET", "/actuator"),
            new Target("GET", "/actuator/info"),
            new Target("GET", "/actuator/env"),
            new Target("GET", "/actuator/health/db"),
            new Target("POST", "/actuator/health"),
            new Target("GET", "/api/console/auth/login"),
            new Target("DELETE", "/api/console/me"),
            new Target("GET", "/api/internal/conversations/1/ax-route"),
            new Target("GET", "/"));

    private HttpProbe.Reply call(HttpProbe http, Target target, String... headers) {
        Object body = Set.of("GET", "DELETE").contains(target.method()) ? null : Map.of();
        return http.send(target.method(), target.path(), body, headers);
    }

    @Test
    void everyControllerAddressIsDiscoveredIncludingCustomerAndInternal() {
        List<Target> targets = blockedControllerTargets();
        assertThat(targets).extracting(Target::path).anyMatch(path -> path.startsWith("/api/console/"));
        assertThat(targets).extracting(Target::path).anyMatch(path -> path.startsWith("/api/customer/"));
        assertThat(targets).extracting(Target::path).anyMatch(path -> path.startsWith("/api/internal/"));
        assertThat(targets.stream().filter(t -> t.path().startsWith("/api/console/")).count()).isGreaterThanOrEqualTo(70);
    }

    @Test
    void withoutSessionEveryBlockedAddressIs401AndNoControllerRuns() {
        long conversations = db.queryForObject("SELECT count(*) FROM conversations", Long.class);
        HttpProbe http = new HttpProbe(port);
        List<Target> targets = new ArrayList<>(blockedControllerTargets());
        targets.addAll(OTHER_TARGETS);
        for (Target target : targets) {
            HttpProbe.Reply reply = call(http, target, "X-Organization-Id", "1", "X-Actor-Id", "1", "X-Customer-Id", "1");
            assertThat(reply.status()).as(target.toString()).isEqualTo(401);
            assertThat(reply.json().get("code").asText()).as(target.toString()).isEqualTo("UNAUTHENTICATED");
        }
        assertThat(HANDLED).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM conversations", Long.class)).isEqualTo(conversations);
    }

    @Test
    void withLoggedInSessionEveryBlockedAddressIs403FeatureNotEnabledAndNoControllerRuns() {
        long conversations = db.queryForObject("SELECT count(*) FROM conversations", Long.class);
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, OWNER);
        HANDLED.clear();
        List<Target> targets = new ArrayList<>(blockedControllerTargets());
        targets.addAll(OTHER_TARGETS);
        for (Target target : targets) {
            // CSRF 토큰이 있어도 없어도 같은 판정: 차단은 CSRF보다 먼저다.
            HttpProbe.Reply reply = call(http, target, CSRF_HEADER, token, "X-Organization-Id", "1", "X-Actor-Id", "1");
            assertThat(reply.status()).as(target.toString()).isEqualTo(403);
            assertThat(reply.json().get("code").asText()).as(target.toString()).isEqualTo("FEATURE_NOT_ENABLED");
            assertThat(call(http, target).json().get("code").asText()).as(target.toString()).isEqualTo("FEATURE_NOT_ENABLED");
        }
        assertThat(HANDLED).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM conversations", Long.class)).isEqualTo(conversations);

        // 허용 주소는 컨트롤러까지 간다(계수기가 실제로 동작함을 확인).
        assertThat(http.get("/api/console/me").status()).isEqualTo(200);
        assertThat(HANDLED).contains("GET /api/console/me");
    }

    @Test
    void customerAndInternalAddressesFollowTheSameRule() {
        HttpProbe anonymous = new HttpProbe(port);
        assertThat(anonymous.get("/api/customer/conversations/bootstrap", "X-Organization-Id", "1", "X-Customer-Id", "1").json().get("code").asText())
                .isEqualTo("UNAUTHENTICATED");
        assertThat(anonymous.post("/api/customer/conversations", Map.of("subject", "s", "message", "m"), "X-Organization-Id", "1", "X-Customer-Id", "1").status())
                .isEqualTo(401);
        assertThat(anonymous.post("/api/internal/conversations/1/ax-route", Map.of(), "X-Organization-Id", "1").status()).isEqualTo(401);

        assertThat(HANDLED).isEmpty();

        HttpProbe staff = new HttpProbe(port);
        signedIn(staff, AGENT);
        HANDLED.clear();
        assertThat(staff.get("/api/customer/conversations/bootstrap", "X-Organization-Id", "1", "X-Customer-Id", "1").json().get("code").asText())
                .isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(staff.post("/api/internal/conversations/1/ax-route", Map.of(), "X-Organization-Id", "1").json().get("code").asText())
                .isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(HANDLED).isEmpty();
    }

    @Test
    void healthLivenessAndReadinessAreOpenWithoutSession() {
        HttpProbe http = new HttpProbe(port);
        for (String path : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
            HttpProbe.Reply reply = http.get(path);
            assertThat(reply.status()).as(path).isEqualTo(200);
            assertThat(reply.json().get("status").asText()).as(path).isEqualTo("UP");
        }
    }
}
