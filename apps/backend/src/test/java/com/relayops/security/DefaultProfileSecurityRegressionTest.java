package com.relayops.security;

import com.relayops.commerce.CancellationWorker;
import com.relayops.conversation.GraceClosureWorker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 기본 설정(지금 시연) 회귀 시험. 보안 라이브러리가 들어와도 지금 동작이 그대로인지 실제 HTTP로 확인한다(F0 준비 문서 3-4절, 4-2절).
 * 기존 208개 시험은 보안 라이브러리가 없던 상태를 전제로 해서 이 항목들을 직접 보지 않는다.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class DefaultProfileSecurityRegressionTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired ApplicationContext context;
    @Autowired Environment environment;
    @Autowired JdbcTemplate db;
    HttpProbe http;

    @BeforeEach
    void setUp() {
        http = new HttpProbe(port);
        assertThat(environment.getActiveProfiles()).doesNotContain(F0Profile.NAME);
    }

    @Test
    void existingHeaderRequestsPassWithoutCsrfAndWithoutSessionCookie() {
        var queues = http.get("/api/console/queues", "X-Organization-Id", "1", "X-Actor-Id", "1");
        assertThat(queues.status()).isEqualTo(200);
        assertThat(queues.setCookies()).isEmpty();

        var created = http.post("/api/customer/conversations",
                Map.of("subject", "배송 문의", "message", "언제 도착하나요?"),
                "X-Organization-Id", "1", "X-Customer-Id", "1");
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.setCookies()).isEmpty();
        String conversationId = created.json().path("conversation").get("id").asText();

        var followUp = http.post("/api/customer/conversations/" + conversationId + "/messages",
                Map.of("body", "한 번 더 묻습니다."), "X-Organization-Id", "1", "X-Customer-Id", "1");
        assertThat(followUp.status()).isEqualTo(200);
        assertThat(followUp.setCookies()).isEmpty();

        var detail = http.get("/api/console/conversations/" + conversationId, "X-Organization-Id", "1", "X-Actor-Id", "1");
        assertThat(detail.status()).isEqualTo(200);
        assertThat(detail.setCookies()).isEmpty();
    }

    @Test
    void noSessionIsStoredForExistingRequests() {
        http.get("/api/console/queues", "X-Organization-Id", "1", "X-Actor-Id", "1");
        http.post("/api/customer/conversations", Map.of("subject", "문의", "message", "본문"),
                "X-Organization-Id", "1", "X-Customer-Id", "1");
        Integer tables = db.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name='spring_session'", Integer.class);
        if (tables != null && tables > 0) {
            assertThat(db.queryForObject("SELECT count(*) FROM spring_session", Integer.class)).isZero();
        }
        assertThat(context.getBeanNamesForType(org.springframework.session.SessionRepository.class)).isEmpty();
    }

    @Test
    void noDefaultAccountLoginPageOrHttpBasic(CapturedOutput output) {
        assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
        assertThat(output.getAll()).doesNotContain("Using generated security password");

        var loginPage = http.get("/login");
        assertThat(loginPage.status()).isEqualTo(404);
        assertThat(loginPage.header("WWW-Authenticate")).isNull();

        var basic = http.get("/api/console/queues", "X-Organization-Id", "1", "X-Actor-Id", "1",
                "Authorization", "Basic dXNlcjpwYXNzd29yZA==");
        assertThat(basic.status()).isEqualTo(200);
        assertThat(basic.header("WWW-Authenticate")).isNull();
        assertThat(basic.setCookies()).isEmpty();
    }

    @Test
    void authEndpointsAreNotOpenInDefaultProfile() {
        assertThat(http.get("/api/console/auth/csrf").status()).isEqualTo(404);
        assertThat(http.post("/api/console/auth/login", Map.of("email", "a@b.test", "password", "x")).status()).isEqualTo(404);
        assertThat(http.post("/api/console/auth/organization", Map.of("organizationId", "1")).status()).isEqualTo(404);
        assertThat(http.get("/api/console/me").status()).isEqualTo(404);
        assertThat(http.post("/api/console/auth/logout", null).status()).isEqualTo(404);
    }

    @Test
    void surfaceGuardFilterStillRejectsMismatchedIdentity() {
        var customerPathWithActor = http.get("/api/customer/conversations/bootstrap",
                "X-Organization-Id", "1", "X-Customer-Id", "1", "X-Actor-Id", "1");
        assertThat(customerPathWithActor.status()).isEqualTo(403);
        assertThat(customerPathWithActor.body()).contains("SURFACE_MISMATCH");

        var consolePathWithCustomer = http.get("/api/console/queues",
                "X-Organization-Id", "1", "X-Actor-Id", "1", "X-Customer-Id", "1");
        assertThat(consolePathWithCustomer.status()).isEqualTo(403);
        assertThat(consolePathWithCustomer.body()).contains("SURFACE_MISMATCH");
    }

    @Test
    void backgroundWorkersAndAiSettingStayAsBefore() {
        // 기본 설정은 작업자 설정이 없으면 켜짐(matchIfMissing=true), AI는 설정값 기본 false 그대로다.
        assertThat(context.getBeanNamesForType(CancellationWorker.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(GraceClosureWorker.class)).hasSize(1);
        assertThat(environment.getProperty("relayops.ai.enabled", Boolean.class)).isFalse();
    }
}
