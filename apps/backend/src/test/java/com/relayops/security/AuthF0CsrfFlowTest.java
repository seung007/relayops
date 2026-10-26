package com.relayops.security;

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

import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CSRF 절차(F0 준비 문서 3-6절): ① 로그인 전 GET /auth/csrf ② 그 토큰으로 login ③ 로그인 뒤 GET /auth/csrf 다시
 * ④ 새 토큰으로 organization·logout. 로그인 전 토큰을 로그인 뒤에 쓰면 403 CSRF_INVALID. 회사 전환 뒤 토큰 동작도 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class AuthF0CsrfFlowTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    HttpProbe http;
    String orgA;
    String orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        http = new HttpProbe(port);
        orgA = organizationId(db, F0SyntheticSeed.ORGANIZATION_A);
        orgB = organizationId(db, F0SyntheticSeed.ORGANIZATION_B);
    }

    @Test
    void fourStepOrderWorksAndPreLoginTokenIsRejectedAfterLogin() {
        String preLogin = csrf(http);                                                     // ①
        HttpProbe.Reply login = http.post("/api/console/auth/login",
                Map.of("email", MANAGER, "password", PASSWORD), CSRF_HEADER, preLogin);   // ②
        assertThat(login.status()).isEqualTo(200);

        HttpProbe.Reply stale = select(http, preLogin, orgA);
        assertThat(stale.status()).isEqualTo(403);
        assertThat(stale.json().get("code").asText()).isEqualTo("CSRF_INVALID");
        HttpProbe.Reply staleLogout = http.post("/api/console/auth/logout", null, CSRF_HEADER, preLogin);
        assertThat(staleLogout.status()).isEqualTo(403);
        assertThat(staleLogout.json().get("code").asText()).isEqualTo("CSRF_INVALID");
        assertThat(http.get("/api/console/me").status()).isEqualTo(200);                  // 거절된 로그아웃은 세션을 지우지 않음

        String postLogin = csrf(http);                                                    // ③
        assertThat(postLogin).isNotEqualTo(preLogin);
        assertThat(select(http, postLogin, orgA).status()).isEqualTo(200);                // ④
        assertThat(http.post("/api/console/auth/logout", null, CSRF_HEADER, postLogin).status()).isEqualTo(204);
    }

    @Test
    void tokenKeepsWorkingAfterCompanySwitchAndFreshTokenAlsoWorks() {
        String token = signedIn(http, MANAGER);
        String cookieBeforeSwitch = http.sessionCookie();
        assertThat(select(http, token, orgA).json().get("role").asText()).isEqualTo("MANAGER");
        assertThat(http.sessionCookie()).isNotEqualTo(cookieBeforeSwitch);                // 권한 맥락이 바뀌면 세션 ID도 바뀜

        HttpProbe.Reply switched = select(http, token, orgB);                             // 같은 세션의 토큰은 전환 뒤에도 유효
        assertThat(switched.status()).isEqualTo(200);
        assertThat(switched.json().get("role").asText()).isEqualTo("AGENT");

        String fresh = csrf(http);                                                        // 다시 받은 토큰도 유효
        assertThat(select(http, fresh, orgA).status()).isEqualTo(200);
        assertThat(http.post("/api/console/auth/logout", null, CSRF_HEADER, fresh).status()).isEqualTo(204);
    }

    @Test
    void tokenFromAnotherSessionOrNoTokenIsRejected() {
        String foreign = csrf(new HttpProbe(port));
        csrf(http);
        HttpProbe.Reply withForeign = http.post("/api/console/auth/login", Map.of("email", AGENT, "password", PASSWORD), CSRF_HEADER, foreign);
        assertThat(withForeign.status()).isEqualTo(403);
        assertThat(withForeign.json().get("code").asText()).isEqualTo("CSRF_INVALID");

        HttpProbe.Reply withoutSession = new HttpProbe(port).post("/api/console/auth/login",
                Map.of("email", AGENT, "password", PASSWORD), CSRF_HEADER, foreign);
        assertThat(withoutSession.status()).isEqualTo(403);
        assertThat(withoutSession.json().get("code").asText()).isEqualTo("CSRF_INVALID");

        // CSRF 실패는 로그인 시도로 세지 않는다(검사 순서: CSRF → 제한 → 인증).
        assertThat(db.queryForObject("SELECT count(*) FROM login_attempts", Integer.class)).isZero();
    }

    @Test
    void csrfEndpointAlwaysAnswers200() {
        assertThat(http.get("/api/console/auth/csrf").status()).isEqualTo(200);
        signedIn(http, AGENT);
        assertThat(http.get("/api/console/auth/csrf").status()).isEqualTo(200);
        http.dropCookies();
        assertThat(http.get("/api/console/auth/csrf").status()).isEqualTo(200);
    }
}
