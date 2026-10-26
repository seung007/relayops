package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 이메일 후부여 경로(F0 인수 보강 검토 1-2절 "함께 찾은 빈틈"): 기존 CX_MANAGER 소속이 있는 직원(시연 직원 3번)에게
 * 나중에 로그인 정보를 줘도 로그인 회사 목록·회사 선택·/me에 CX_MANAGER가 나오지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class CxManagerLoginExclusionTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final String LEGACY = "legacy-cx3@f0.relayops.test";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;

    @Test
    void credentialsGivenLaterToALegacyCxManagerDoNotExposeThatRole() {
        db.update("DELETE FROM login_attempts");
        assertThat(db.queryForObject("SELECT role FROM organization_members WHERE organization_id=1 AND user_id=3", String.class))
                .isEqualTo("CX_MANAGER");
        db.update("UPDATE users SET email_normalized=?, password_hash=? WHERE id=3", LEGACY, passwords.encode(PASSWORD));
        try {
            HttpProbe http = new HttpProbe(port);
            HttpProbe.Reply login = login(http, LEGACY, PASSWORD);
            assertThat(login.status()).isEqualTo(200);
            assertThat(login.json().get("organizations")).isEmpty();
            assertThat(login.json().get("selectedOrganization").isNull()).isTrue();
            assertThat(login.body()).doesNotContain("CX_MANAGER");

            String token = csrf(http);
            HttpProbe.Reply select = select(http, token, "1");
            assertThat(select.status()).isEqualTo(403);
            assertThat(select.json().get("code").asText()).isEqualTo("ORGANIZATION_FORBIDDEN");
            assertThat(select.body()).doesNotContain("CX_MANAGER");

            HttpProbe.Reply me = http.get("/api/console/me");
            JsonNode body = me.json();
            assertThat(body.get("organization").isNull()).isTrue();
            assertThat(body.get("role").isNull()).isTrue();
            assertThat(body.get("capabilities")).isEmpty();
            assertThat(me.body()).doesNotContain("CX_MANAGER");
        } finally {
            db.update("UPDATE users SET email_normalized=NULL, password_hash=NULL WHERE id=3");
        }
        // 로그인 정보를 줘도 소속 행은 그대로(역할 변경·새 행 없음).
        assertThat(db.queryForObject("SELECT count(*) FROM organization_members WHERE user_id=3", Integer.class)).isEqualTo(1);
    }
}
