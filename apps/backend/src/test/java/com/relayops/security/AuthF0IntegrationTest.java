package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** F0 준비 문서 4-2절 AuthF0IntegrationTest의 8개 시나리오. f0 설정으로 띄운 서버에 실제 HTTP로 요청한다. */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class AuthF0IntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired AuthRecorder recorder;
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
    void s1_correctPasswordSucceedsWrongFailsAndSessionIdRotates() {
        csrf(http);
        String before = http.sessionCookie();
        assertThat(before).isNotNull();

        HttpProbe.Reply wrong = http.post("/api/console/auth/login", Map.of("email", AGENT, "password", "wrong-password"),
                CSRF_HEADER, http.get("/api/console/auth/csrf").json().get("token").asText());
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.json().get("code").asText()).isEqualTo("INVALID_CREDENTIALS");

        HttpProbe.Reply ok = login(http, "  F0-Agent@F0.RelayOps.TEST ", PASSWORD);
        assertThat(ok.status()).isEqualTo(200);
        String after = http.sessionCookie();
        assertThat(after).isNotNull().isNotEqualTo(before);
        assertThat(ok.json().get("user").get("email").asText()).isEqualTo(AGENT);

        // 로그인 전 세션 ID로는 로그인한 상태를 쓸 수 없다.
        HttpProbe stale = new HttpProbe(port);
        stale.putCookie(HttpProbe.SESSION_COOKIE, before);
        assertThat(stale.get("/api/console/me").status()).isEqualTo(401);
        assertThat(http.get("/api/console/me").status()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM auth_events WHERE event_type='LOGIN_SUCCEEDED' AND user_id=?", Integer.class,
                userId(db, AGENT))).isPositive();
        assertThat(db.queryForObject("SELECT count(*) FROM auth_events WHERE event_type='LOGIN_FAILED'", Integer.class)).isPositive();
    }

    @Test
    void s2_meWithoutSessionIs401AndBeforeOrganizationChoiceHasNoCapabilities() {
        HttpProbe.Reply anonymous = http.get("/api/console/me");
        assertThat(anonymous.status()).isEqualTo(401);
        assertThat(anonymous.json().get("code").asText()).isEqualTo("UNAUTHENTICATED");

        HttpProbe.Reply login = login(http, MANAGER, PASSWORD);
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.json().get("organizations")).hasSize(2);
        assertThat(login.json().get("selectedOrganization").isNull()).isTrue();

        JsonNode me = http.get("/api/console/me").json();
        assertThat(me.get("organization").isNull()).isTrue();
        assertThat(me.get("role").isNull()).isTrue();
        assertThat(me.get("capabilities")).isEmpty();

        // 소속이 하나면 자동 선택되지만 F0에서는 허용 기능이 여전히 비어 있다.
        HttpProbe single = new HttpProbe(port);
        HttpProbe.Reply agent = login(single, AGENT, PASSWORD);
        assertThat(agent.json().get("selectedOrganization").get("id").asText()).isEqualTo(orgA);
        assertThat(single.get("/api/console/me").json().get("capabilities")).isEmpty();
    }

    @Test
    void s3_memberOfOnlyAChoosingBGets403WithoutBInformation() {
        String token = signedIn(http, AGENT);
        HttpProbe.Reply denied = select(http, token, orgB);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.json().get("code").asText()).isEqualTo("ORGANIZATION_FORBIDDEN");
        assertThat(denied.body()).doesNotContain(F0SyntheticSeed.ORGANIZATION_B).doesNotContain("\"" + orgB + "\"").doesNotContain("OWNER");
        assertThat(denied.json().get("details")).isEmpty();

        HttpProbe.Reply missing = select(http, token, "999999");
        assertThat(missing.status()).isEqualTo(403);
        assertThat(missing.json().get("code").asText()).isEqualTo("ORGANIZATION_FORBIDDEN");

        JsonNode me = http.get("/api/console/me").json();
        assertThat(me.get("organization").get("id").asText()).isEqualTo(orgA);
        assertThat(me.get("role").asText()).isEqualTo("AGENT");
    }

    @Test
    void s4_switchingCompanyGivesOnlyThatRoleAndForgedHeadersOrBodyAreIgnored() {
        String token = signedIn(http, MANAGER);
        HttpProbe.Reply a = select(http, token, orgA);
        assertThat(a.status()).isEqualTo(200);
        assertThat(a.json().get("role").asText()).isEqualTo("MANAGER");

        HttpProbe.Reply b = http.post("/api/console/auth/organization",
                Map.of("organizationId", orgB, "role", "OWNER", "userId", Long.toString(userId(db, B_OWNER))), CSRF_HEADER, token);
        assertThat(b.status()).isEqualTo(200);
        assertThat(b.json().get("organization").get("id").asText()).isEqualTo(orgB);
        assertThat(b.json().get("role").asText()).isEqualTo("AGENT");

        HttpProbe.Reply forged = http.get("/api/console/me", "X-Organization-Id", orgA, "X-Actor-Id", Long.toString(userId(db, OWNER)),
                "X-Role", "OWNER");
        assertThat(forged.json().get("organization").get("id").asText()).isEqualTo(orgB);
        assertThat(forged.json().get("role").asText()).isEqualTo("AGENT");
        assertThat(forged.json().get("user").get("email").asText()).isEqualTo(MANAGER);
        assertThat(db.queryForObject("SELECT count(*) FROM auth_events WHERE event_type='ORGANIZATION_SELECTED' AND user_id=?", Integer.class,
                userId(db, MANAGER))).isGreaterThanOrEqualTo(2);
    }

    @Test
    void s5_sixRoleSeedIsExactAndAdminIsNotOwner() {
        List<Map<String, Object>> seeded = db.queryForList("""
                SELECT u.email_normalized AS email, o.name AS organization, m.role AS role
                FROM users u JOIN organization_members m ON m.user_id=u.id JOIN organizations o ON o.id=m.organization_id
                WHERE u.email_normalized LIKE '%@f0.relayops.test' ORDER BY u.email_normalized, o.name""");
        assertThat(seeded).extracting(row -> row.get("email") + "|" + row.get("organization") + "|" + row.get("role"))
                .containsExactlyInAnyOrder(
                        ADMIN + "|" + F0SyntheticSeed.ORGANIZATION_A + "|ADMIN",
                        AGENT + "|" + F0SyntheticSeed.ORGANIZATION_A + "|AGENT",
                        B_OWNER + "|" + F0SyntheticSeed.ORGANIZATION_B + "|OWNER",
                        MANAGER + "|" + F0SyntheticSeed.ORGANIZATION_A + "|MANAGER",
                        MANAGER + "|" + F0SyntheticSeed.ORGANIZATION_B + "|AGENT",
                        MARKETER + "|" + F0SyntheticSeed.ORGANIZATION_A + "|MARKETER",
                        OWNER + "|" + F0SyntheticSeed.ORGANIZATION_A + "|OWNER",
                        PLANNER + "|" + F0SyntheticSeed.ORGANIZATION_A + "|PLANNER");
        assertThat(seeded).extracting(row -> row.get("role")).doesNotContain("CX_MANAGER");

        Map<String, String> expected = Map.of(OWNER, "OWNER", ADMIN, "ADMIN", AGENT, "AGENT", MARKETER, "MARKETER", PLANNER, "PLANNER");
        expected.forEach((email, role) -> {
            HttpProbe client = new HttpProbe(port);
            assertThat(login(client, email, PASSWORD).status()).isEqualTo(200);
            assertThat(client.get("/api/console/me").json().get("role").asText()).as(email).isEqualTo(role);
        });
        HttpProbe manager = new HttpProbe(port);
        assertThat(select(manager, signedIn(manager, MANAGER), orgA).json().get("role").asText()).isEqualTo("MANAGER");

        // 기존 시연 직원 1~4는 바뀌지 않았고 로그인 정보가 없다.
        assertThat(db.queryForList("SELECT user_id, role FROM organization_members WHERE organization_id=1 AND user_id<=4 ORDER BY user_id"))
                .extracting(row -> row.get("user_id") + ":" + row.get("role"))
                .containsExactly("1:MANAGER", "2:AGENT", "3:CX_MANAGER", "4:PLANNER");
        assertThat(db.queryForObject("SELECT count(*) FROM users WHERE id<=4 AND email_normalized IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    void s6_oldSessionLosesOldPowersAfterLogoutExpiryRevocationRoleChangeAndCredentialChange() {
        // 로그아웃
        String token = signedIn(http, AGENT);
        String cookie = http.sessionCookie();
        HttpProbe.Reply logout = http.post("/api/console/auth/logout", null, CSRF_HEADER, token);
        assertThat(logout.status()).isEqualTo(204);
        assertThat(http.sessionCookie()).isNull();
        HttpProbe replay = new HttpProbe(port);
        replay.putCookie(HttpProbe.SESSION_COOKIE, cookie);
        assertThat(replay.get("/api/console/me").status()).isEqualTo(401);

        // 유휴 만료: 마지막 요청이 31분 전(유휴 한도 30분, 세션 표의 한도 값도 확인)
        HttpProbe idle = new HttpProbe(port);
        signedIn(idle, AGENT);
        String idleSession = new String(java.util.Base64.getDecoder().decode(idle.sessionCookie()));
        assertThat(db.queryForObject("SELECT max_inactive_interval FROM spring_session WHERE session_id=?", Integer.class, idleSession))
                .isEqualTo(1800);
        long thirtyOneMinutesAgo = System.currentTimeMillis() - Duration.ofMinutes(31).toMillis();
        db.update("UPDATE spring_session SET last_access_time=?, expiry_time=? WHERE session_id=?",
                thirtyOneMinutesAgo, thirtyOneMinutesAgo + 1_800_000L, idleSession);
        assertThat(idle.get("/api/console/me").status()).isEqualTo(401);

        // 절대 만료(로그인 뒤 8시간)
        HttpProbe absolute = new HttpProbe(port);
        signedIn(absolute, AGENT);
        overwriteSessionAttribute(db, absolute.sessionCookie(), StaffSessions.AUTHENTICATED_AT,
                System.currentTimeMillis() - Duration.ofHours(8).plusMinutes(1).toMillis());
        assertThat(absolute.get("/api/console/me").status()).isEqualTo(401);

        // 멤버십 해제 → 다음 요청부터 회사·역할 없음, 다시 고를 수 없음
        long manager = userId(db, MANAGER);
        HttpProbe revoked = new HttpProbe(port);
        String revokedToken = signedIn(revoked, MANAGER);
        assertThat(select(revoked, revokedToken, orgB).status()).isEqualTo(200);
        db.update("UPDATE organization_members SET enabled=FALSE WHERE user_id=? AND organization_id=?", manager, Long.parseLong(orgB));
        try {
            JsonNode me = revoked.get("/api/console/me").json();
            assertThat(me.get("organization").isNull()).isTrue();
            assertThat(me.get("role").isNull()).isTrue();
            assertThat(select(revoked, revokedToken, orgB).status()).isEqualTo(403);
        } finally {
            db.update("UPDATE organization_members SET enabled=TRUE WHERE user_id=? AND organization_id=?", manager, Long.parseLong(orgB));
        }

        // 역할 변경 → 다음 요청부터 새 역할
        assertThat(select(revoked, revokedToken, orgA).json().get("role").asText()).isEqualTo("MANAGER");
        db.update("UPDATE organization_members SET role='PLANNER' WHERE user_id=? AND organization_id=?", manager, Long.parseLong(orgA));
        try {
            assertThat(revoked.get("/api/console/me").json().get("role").asText()).isEqualTo("PLANNER");
        } finally {
            db.update("UPDATE organization_members SET role='MANAGER' WHERE user_id=? AND organization_id=?", manager, Long.parseLong(orgA));
        }

        // 로그인 정보 변경·직원 사용 중지 → 옛 세션 폐기
        HttpProbe changed = new HttpProbe(port);
        signedIn(changed, PLANNER);
        db.update("UPDATE users SET credentials_changed_at=now() + interval '1 second' WHERE email_normalized=?", PLANNER);
        try {
            assertThat(changed.get("/api/console/me").status()).isEqualTo(401);
        } finally {
            db.update("UPDATE users SET credentials_changed_at=NULL WHERE email_normalized=?", PLANNER);
        }
        HttpProbe disabled = new HttpProbe(port);
        signedIn(disabled, MARKETER);
        db.update("UPDATE users SET enabled=FALSE WHERE email_normalized=?", MARKETER);
        try {
            assertThat(disabled.get("/api/console/me").status()).isEqualTo(401);
            assertThat(login(new HttpProbe(port), MARKETER, PASSWORD).status()).isEqualTo(401);
        } finally {
            db.update("UPDATE users SET enabled=TRUE WHERE email_normalized=?", MARKETER);
        }
    }

    @Test
    void s7_changeRequestsWithoutCsrfAre403AndFailuresAreLimitedFiveInFifteenMinutes() {
        HttpProbe noToken = new HttpProbe(port);
        HttpProbe.Reply login = noToken.post("/api/console/auth/login", Map.of("email", AGENT, "password", PASSWORD));
        assertThat(login.status()).isEqualTo(403);
        assertThat(login.json().get("code").asText()).isEqualTo("CSRF_INVALID");
        signedIn(noToken, AGENT);
        assertThat(noToken.post("/api/console/auth/logout", null).json().get("code").asText()).isEqualTo("CSRF_INVALID");
        assertThat(select(noToken, "not-a-token", orgA).json().get("code").asText()).isEqualTo("CSRF_INVALID");

        // 계정 기준: 같은 계정 5회 실패 뒤에는 맞는 비밀번호도 429
        db.update("DELETE FROM login_attempts");
        for (int i = 0; i < 5; i++) assertThat(login(http, PLANNER, "wrong-" + i).status()).isEqualTo(401);
        HttpProbe.Reply limited = login(http, PLANNER, PASSWORD);
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().get("code").asText()).isEqualTo("LOGIN_RATE_LIMITED");
        long retryAfter = Long.parseLong(limited.header("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 900L);

        // IP 기준: 서로 다른 계정 5회 실패 뒤 같은 IP의 다른 계정도 429
        db.update("DELETE FROM login_attempts");
        for (int i = 0; i < 5; i++) assertThat(login(http, "nobody" + i + "@f0.relayops.test", "x").status()).isEqualTo(401);
        assertThat(login(http, OWNER, PASSWORD).status()).isEqualTo(429);

        // 계정만 기준을 넘음(다른 IP에서의 실패): 이 IP는 깨끗해도 그 계정은 429
        db.update("DELETE FROM login_attempts");
        String accountKey = recorder.accountKey(ADMIN);
        for (int i = 0; i < 5; i++) {
            db.update("INSERT INTO login_attempts(scope, key_hash, succeeded) VALUES ('ACCOUNT', ?, FALSE)", accountKey);
        }
        assertThat(login(http, ADMIN, PASSWORD).status()).isEqualTo(429);
        assertThat(login(http, OWNER, PASSWORD).status()).isEqualTo(200);

        // 15분이 지난 실패는 세지 않는다.
        db.update("UPDATE login_attempts SET attempted_at = attempted_at - interval '16 minutes'");
        assertThat(login(new HttpProbe(port), ADMIN, PASSWORD).status()).isEqualTo(200);

        // 4회까지는 제한하지 않는다.
        db.update("DELETE FROM login_attempts");
        for (int i = 0; i < 4; i++) assertThat(login(http, PLANNER, "wrong-" + i).status()).isEqualTo(401);
        assertThat(login(http, PLANNER, PASSWORD).status()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM auth_events WHERE event_type='LOGIN_RATE_LIMITED'", Integer.class)).isPositive();
    }

    @Test
    void s8_responsesCarryNoCustomerValueConversationTextOrSecrets(CapturedOutput output) {
        List<HttpProbe.Reply> replies = new ArrayList<>();
        HttpProbe.Reply login = login(http, MANAGER, PASSWORD);
        replies.add(login);
        String token = csrf(http);
        replies.add(select(http, token, orgA));
        replies.add(http.get("/api/console/me"));
        String cookie = http.sessionCookie();

        assertThat(fieldNames(login.json())).containsExactly("user", "organizations", "selectedOrganization", "capabilities");
        assertThat(fieldNames(login.json().get("user"))).containsExactly("id", "displayName", "email");
        assertThat(login.json().get("user").get("id").isTextual()).isTrue();
        assertThat(login.json().get("organizations").get(0).get("id").isTextual()).isTrue();
        assertThat(fieldNames(replies.get(2).json())).containsExactly("user", "organization", "role", "capabilities");

        String passwordHash = db.queryForObject("SELECT password_hash FROM users WHERE email_normalized=?", String.class, MANAGER);
        for (HttpProbe.Reply reply : replies) {
            assertThat(reply.body())
                    .doesNotContain(PASSWORD).doesNotContain(passwordHash).doesNotContain("argon2")
                    .doesNotContain(cookie).doesNotContain(token)
                    .doesNotContainIgnoringCase("lifetime").doesNotContainIgnoringCase("vip")
                    .doesNotContainIgnoringCase("grade").doesNotContainIgnoringCase("value")
                    .doesNotContainIgnoringCase("message").doesNotContainIgnoringCase("conversation");
        }
        http.post("/api/console/auth/logout", null, CSRF_HEADER, token);
        // 비밀번호·토큰·세션 ID는 로그에 남기지 않는다.
        assertThat(output.getAll()).doesNotContain(PASSWORD).doesNotContain(token).doesNotContain(cookie)
                .doesNotContain(new String(java.util.Base64.getDecoder().decode(cookie)));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
