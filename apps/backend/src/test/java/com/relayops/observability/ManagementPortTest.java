package com.relayops.observability;

import com.relayops.security.F0Profile;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 관측(R5): 지표는 별도 관리 포트에서만, f0 허용 목록과 회사 격리는 그대로. 업무 포트의 지표 주소·관리 포트의 업무 주소·그 밖의 관리 주소는 열리지 않는다.
 * 요청 시간 지표는 p95를 계산할 수 있는 구간(_bucket)으로 나오고, 이름표에 원래 주소·요청 번호가 들어가지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "management.endpoints.web.exposure.include=health,prometheus"})
@ActiveProfiles({F0Profile.NAME, "crm"})
@AutoConfigureObservability(tracing = false)
@Testcontainers
class ManagementPortTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> get(int target, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + target + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void metricsOnlyOnTheManagementPort() throws Exception {
        ListAppender<ILoggingEvent> access = new ListAppender<>();
        access.start();
        ((Logger) LoggerFactory.getLogger("relayops.access")).addAppender(access);
        assertThat(managementPort).isNotEqualTo(port);
        // 업무 요청 몇 개(거절 포함)를 만든 뒤 지표를 읽는다
        assertThat(get(port, "/api/console/me").statusCode()).isEqualTo(401);
        assertThat(get(port, "/api/console/customers/123456789/timeline").statusCode()).isEqualTo(401);
        // 상태 확인도 관리 포트로 옮겨 간다(배포 구성의 컨테이너 상태 확인은 관리 포트를 부른다)
        assertThat(get(port, "/actuator/health/readiness").statusCode()).isNotEqualTo(200);

        HttpResponse<String> metrics = get(managementPort, "/actuator/prometheus");
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body())
                .contains("http_server_requests_seconds_bucket")
                .contains("le=\"0.1\"")
                .contains("relayops_api_errors_total{application=\"relayops-backend\",code=\"UNAUTHENTICATED\"}")
                .contains("relayops_crm_scheduler_enabled")
                .contains("relayops_crm_message_attempts{application=\"relayops-backend\",status=\"UNKNOWN\"}")
                .contains("hikaricp_connections_pending")
                .contains("jvm_gc_pause_seconds")
                .doesNotContain("123456789")
                .doesNotContain("requestId");
        assertThat(get(managementPort, "/actuator/health/readiness").statusCode()).isEqualTo(200);
        // 접근 로그: 요청 번호(MDC)와 함께 경로 틀·상태만, 원래 주소의 번호는 없음
        assertThat(access.list).extracting(ILoggingEvent::getFormattedMessage).anyMatch(line -> line.startsWith("http_request GET /api/console/customers/{id}/timeline 401"))
                .noneMatch(line -> line.contains("123456789"));
        assertThat(access.list).allMatch(event -> event.getMDCPropertyMap().get("requestId") != null);

        // 업무 포트의 지표 주소는 f0 목록 밖(401), 관리 포트에는 업무 주소·다른 관리 주소가 없다
        assertThat(get(port, "/actuator/prometheus").statusCode()).isEqualTo(401);
        assertThat(get(managementPort, "/api/console/me").statusCode()).isNotEqualTo(200);
        for (String hidden : new String[]{"/actuator/env", "/actuator/beans", "/actuator/heapdump", "/actuator/loggers", "/actuator/metrics"}) {
            assertThat(get(managementPort, hidden).statusCode()).as(hidden).isNotEqualTo(200);
            assertThat(get(port, hidden).statusCode()).as(hidden).isNotEqualTo(200);
        }
    }

    @Test
    void startupRefusesMetricsOnTheBusinessPortAndExtraEndpoints() {
        assertThatThrownBy(() -> new ManagementPort(new MockEnvironment()
                .withProperty("management.endpoints.web.exposure.include", "health,prometheus")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("관리 포트");
        assertThatThrownBy(() -> new ManagementPort(new MockEnvironment().withProperty("server.port", "8080")
                .withProperty("management.server.port", "8080").withProperty("management.endpoints.web.exposure.include", "prometheus")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ManagementPort(new MockEnvironment().withProperty("management.server.port", "9464")
                .withProperty("management.endpoints.web.exposure.include", "health,prometheus,env")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("env");
        assertThatThrownBy(() -> new ManagementPort(new MockEnvironment().withProperty("management.server.port", "9464")
                .withProperty("management.endpoints.web.exposure.include", "*")))
                .isInstanceOf(IllegalStateException.class);
        new ManagementPort(new MockEnvironment().withProperty("management.server.port", "9464")
                .withProperty("management.endpoints.web.exposure.include", "health,prometheus"));
        new ManagementPort(new MockEnvironment());
    }
}
