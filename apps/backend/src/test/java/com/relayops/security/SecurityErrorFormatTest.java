package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 보안 필터·컨트롤러에서 나는 401·403(CSRF·차단·소속 아님)·429가 모두 {code,message,requestId,details} JSON이고
 * requestId가 응답 머리글 X-Request-Id와 같은지, 차단 주소와 허용 변경 요청의 판정 순서가 고정인지 본다(F0 준비 문서 3-6절).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class SecurityErrorFormatTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    HttpProbe http;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        http = new HttpProbe(port);
    }

    private static JsonNode assertErrorShape(HttpProbe.Reply reply, int status, String code) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(status);
        assertThat(reply.header("Content-Type")).startsWith("application/json");
        JsonNode body = reply.json();
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("code", "message", "requestId", "details");
        assertThat(body.get("code").asText()).isEqualTo(code);
        assertThat(body.get("message").asText()).isNotBlank();
        assertThat(body.get("details").isObject()).isTrue();
        assertThat(body.get("requestId").asText()).isNotBlank().isEqualTo(reply.header("X-Request-Id"));
        return body;
    }

    @Test
    void every401And403And429HasTheSameShapeAndMatchingRequestId() {
        assertErrorShape(http.get("/api/console/me"), 401, "UNAUTHENTICATED");
        assertErrorShape(http.post("/api/console/auth/login", Map.of("email", AGENT, "password", PASSWORD)), 403, "CSRF_INVALID");
        assertErrorShape(login(http, AGENT, "wrong"), 401, "INVALID_CREDENTIALS");
        assertErrorShape(http.get("/api/console/queues"), 401, "UNAUTHENTICATED");

        String token = signedIn(http, AGENT);
        assertErrorShape(http.get("/api/console/queues"), 403, "FEATURE_NOT_ENABLED");
        assertErrorShape(select(http, token, organizationId(db, F0SyntheticSeed.ORGANIZATION_B)), 403, "ORGANIZATION_FORBIDDEN");
        assertErrorShape(http.post("/api/console/auth/logout", null), 403, "CSRF_INVALID");
        assertErrorShape(http.post("/api/console/auth/organization", "{not json", CSRF_HEADER, token), 400, "INVALID_REQUEST");

        HttpProbe limitedClient = new HttpProbe(port);
        for (int i = 0; i < 5; i++) login(limitedClient, PLANNER, "wrong-" + i);
        HttpProbe.Reply limited = login(limitedClient, PLANNER, PASSWORD);
        assertErrorShape(limited, 429, "LOGIN_RATE_LIMITED");
        assertThat(limited.header("Retry-After")).isNotNull();
    }

    @Test
    void successfulResponsesAlsoCarryRequestIdHeader() {
        HttpProbe.Reply csrf = http.get("/api/console/auth/csrf");
        assertThat(csrf.header("X-Request-Id")).isNotBlank();
        assertThat(http.get("/actuator/health").header("X-Request-Id")).isNotBlank();
    }

    @Test
    void blockedPathsAreJudgedBeforeCsrf() {
        // 세션 없음 + CSRF 없음 → 401(CSRF 403이 아님)
        assertErrorShape(http.post("/api/console/conversations/1/messages", Map.of("body", "x")), 401, "UNAUTHENTICATED");
        // 로그인 전 세션만 있음(CSRF 토큰만 받음) → 아직 로그인 안 함 → 401
        csrf(http);
        assertErrorShape(http.post("/api/console/conversations/1/messages", Map.of("body", "x")), 401, "UNAUTHENTICATED");
        // 로그인 세션 + CSRF 없음 → 403 FEATURE_NOT_ENABLED(CSRF_INVALID가 아님)
        signedIn(http, AGENT);
        assertErrorShape(http.post("/api/console/conversations/1/messages", Map.of("body", "x")), 403, "FEATURE_NOT_ENABLED");
        assertErrorShape(http.send("PATCH", "/api/console/conversations/1/status", Map.of("status", "RESOLVED")), 403, "FEATURE_NOT_ENABLED");
    }

    @Test
    void allowedChangeRequestsAreJudgedCsrfThenLimitThenAuthenticationThenMembership() {
        // CSRF가 먼저: 제한에 걸린 상태여도 토큰이 없으면 403 CSRF_INVALID
        for (int i = 0; i < 5; i++) login(http, PLANNER, "wrong-" + i);
        assertErrorShape(http.post("/api/console/auth/login", Map.of("email", PLANNER, "password", "wrong")), 403, "CSRF_INVALID");
        // 제한이 인증보다 먼저: 틀린 비밀번호여도 401이 아니라 429
        assertErrorShape(login(http, PLANNER, "still-wrong"), 429, "LOGIN_RATE_LIMITED");
        db.update("DELETE FROM login_attempts");

        // 인증이 소속보다 먼저: 로그인 전 세션(토큰 있음)으로 회사 선택 → 401
        HttpProbe preLogin = new HttpProbe(port);
        String token = csrf(preLogin);
        assertErrorShape(select(preLogin, token, organizationId(db, F0SyntheticSeed.ORGANIZATION_A)), 401, "UNAUTHENTICATED");
        assertErrorShape(preLogin.post("/api/console/auth/logout", null, CSRF_HEADER, token), 401, "UNAUTHENTICATED");
        // 로그인 뒤 소속 아닌 회사 → 403 ORGANIZATION_FORBIDDEN
        String after = signedIn(preLogin, AGENT);
        assertErrorShape(select(preLogin, after, organizationId(db, F0SyntheticSeed.ORGANIZATION_B)), 403, "ORGANIZATION_FORBIDDEN");
    }
}
