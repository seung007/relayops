package com.relayops.observability;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 관리 포트(관측, 무료 배포 최종 보강 R5). 지표(prometheus)는 업무 포트와 다른 내부 관리 포트에서만 연다.
 * 시작할 때 막는 것: 업무 포트에 지표 열기, health·prometheus 밖의 관리 주소 열기(env·beans 같은 주소는 내부 정보를 드러낸다).
 * f0 허용 목록은 {@link #isManagementRequest}가 참인 요청에만 지표 주소를 연다. 업무 포트로 온 같은 주소는 그대로 막힌다.
 */
@Component
public class ManagementPort implements ApplicationListener<WebServerInitializedEvent> {
    static final Set<String> ALLOWED_EXPOSURE = Set.of("health", "prometheus");
    private final boolean separate;
    private volatile int port;

    public ManagementPort(Environment environment) {
        Integer server = environment.getProperty("server.port", Integer.class);
        Integer management = environment.getProperty("management.server.port", Integer.class);
        // Spring Boot의 판정과 같다: 값이 없거나 업무 포트와 같으면 같은 포트, 0이면 따로 고른 빈 포트(시험용)
        this.separate = management != null && management >= 0
                && !(server == null && management == 8080) && !(management != 0 && management.equals(server));
        this.port = separate && management > 0 ? management : -1;
        Set<String> exposed = Arrays.stream(environment.getProperty("management.endpoints.web.exposure.include", "health").split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).collect(Collectors.toSet());
        for (String endpoint : exposed) {
            if (!ALLOWED_EXPOSURE.contains(endpoint)) {
                throw new IllegalStateException("관리 주소는 health·prometheus만 열 수 있다: " + endpoint);
            }
        }
        if (exposed.contains("prometheus") && !separate) {
            throw new IllegalStateException("지표(prometheus)는 업무 포트와 다른 관리 포트(MANAGEMENT_SERVER_PORT)에서만 연다");
        }
    }

    /** 관리 포트를 0(빈 포트)으로 준 경우 실제로 열린 포트를 받는다. */
    @Override
    public void onApplicationEvent(WebServerInitializedEvent event) {
        if (separate && "management".equals(event.getApplicationContext().getServerNamespace())) port = event.getWebServer().getPort();
    }

    /** 이 요청이 별도 관리 포트로 들어왔는가. 같은 포트 설정이면 늘 거짓. */
    public boolean isManagementRequest(HttpServletRequest request) {
        return separate && port > 0 && request.getLocalPort() == port;
    }
}
