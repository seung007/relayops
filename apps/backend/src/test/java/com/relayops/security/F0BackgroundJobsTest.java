package com.relayops.security;

import com.relayops.RelayOpsBackendApplication;
import com.relayops.ax.AiOrchestrationService;
import com.relayops.commerce.CancellationWorker;
import com.relayops.conversation.GraceClosureWorker;
import com.relayops.improvement.DraftAnalyzer;
import com.relayops.summary.SummaryAnalyzer;
import com.relayops.voc.VocAnalyzer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F0 설정의 예약 작업과 AI 호출(F0 준비 문서 3-5절, 사용자 지시 [우선 적용] 1).
 * 두 작업자는 설정값이 없으면 켜지고(matchIfMissing=true) 환경 변수가 YAML보다 우선하므로, YAML의 false만으로는 보장하지 않는다.
 * 그래서 환경 변수·-D 시스템 속성·실행 인자로 강제로 켠 채 f0으로 띄워 작업자 빈 0, 예약 작업 0, AI 서버 호출 0을 본다.
 * 같은 강제 설정으로 기본 설정을 띄우면 작업자가 생기고 AI 호출이 실제로 나가는지도 확인해, 계수기가 호출을 잡는다는 것을 증명한다.
 */
@Testcontainers
class F0BackgroundJobsTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static HttpServer aiStub;
    static final AtomicInteger AI_REQUESTS = new AtomicInteger();

    @BeforeAll
    static void startAiStub() throws Exception {
        aiStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        aiStub.createContext("/", exchange -> {
            AI_REQUESTS.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        aiStub.start();
    }

    @AfterAll
    static void stopAiStub() {
        aiStub.stop(0);
    }

    @BeforeEach
    void reset() {
        AI_REQUESTS.set(0);
    }

    String aiUrl() {
        return "http://127.0.0.1:" + aiStub.getAddress().getPort();
    }

    /**
     * 운영체제 환경 변수와 같은 이름 규칙(RELAYOPS_COMMERCE_WORKERENABLED 등)으로 읽히는 속성 원천을 시스템 환경 변수 바로 뒤, 설정 파일보다 앞에 넣는다.
     * 이름이 "-systemEnvironment"로 끝나야 Spring Boot가 환경 변수 이름 규칙을 적용한다.
     */
    ConfigurableApplicationContext start(Map<String, Object> fakeEnvironmentVariables, String... extraArgs) {
        SpringApplication app = new SpringApplication(RelayOpsBackendApplication.class);
        app.addInitializers(context -> context.getEnvironment().getPropertySources().addAfter(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource("forced-" + StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, fakeEnvironmentVariables)));
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        args.addAll(List.of(extraArgs));
        return app.run(args.toArray(String[]::new));
    }

    static void assertNoWorkersNoSchedulesNoAiCalls(ConfigurableApplicationContext context) {
        assertThat(context.getEnvironment().getActiveProfiles()).contains(F0Profile.NAME);
        assertThat(context.getBeanNamesForType(CancellationWorker.class)).isEmpty();
        assertThat(context.getBeanNamesForType(GraceClosureWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(ScheduledTaskHolder.class).values())
                .allSatisfy(holder -> assertThat(holder.getScheduledTasks()).isEmpty());

        assertThat(context.getBean(SummaryAnalyzer.class).summarize(Map.of("customerId", "1")).failureCode()).isEqualTo("PROVIDER_DISABLED");
        assertThat(context.getBean(DraftAnalyzer.class).draft(Map.of("issueId", "1")).failureCode()).isEqualTo("PROVIDER_DISABLED");
        assertThat(context.getBean(VocAnalyzer.class).analyze(Map.of("text", "x")).failureCode()).isEqualTo("PROVIDER_DISABLED");
        assertThat(context.getBean(AiOrchestrationService.class).analyzeLatest(1, 999_999)).isNull();
        assertThat(AI_REQUESTS.get()).isZero();
    }

    @Test
    void f0IgnoresWorkersAndAiForcedOnByEnvironmentVariables() {
        try (ConfigurableApplicationContext context = start(Map.of(
                "RELAYOPS_COMMERCE_WORKERENABLED", "true",
                "RELAYOPS_CLOSURE_WORKERENABLED", "true",
                "RELAYOPS_AI_ENABLED", "true",
                "RELAYOPS_AI_BASEURL", aiUrl()), "--spring.profiles.active=f0")) {
            // 강제 값이 YAML(false)보다 우선해 실제로 true로 읽히는 상태에서도 막히는지 본다.
            assertThat(context.getEnvironment().getProperty("relayops.commerce.worker-enabled")).isEqualTo("true");
            assertThat(context.getEnvironment().getProperty("relayops.closure.worker-enabled")).isEqualTo("true");
            assertThat(context.getEnvironment().getProperty("relayops.ai.enabled")).isEqualTo("true");
            assertNoWorkersNoSchedulesNoAiCalls(context);
        }
    }

    @Test
    void f0AndCrmWithoutTheSyntheticProfileStayAtZeroEvenWithTheSchedulerForcedOn() {
        // CRM 합성 설정(crm-synthetic)이 없으면 예약을 강제로 켜도 예약기 빈이 생기지 않는다(부록 B-8 "CRM 합성 통합 검증 설정").
        try (ConfigurableApplicationContext context = start(Map.of(
                "RELAYOPS_CRM_SYNTHETIC_SCHEDULERENABLED", "true",
                "RELAYOPS_CRM_SYNTHETIC_ACKNOWLEDGED", "true",
                "RELAYOPS_AI_ENABLED", "true",
                "RELAYOPS_AI_BASEURL", aiUrl()), "--spring.profiles.active=f0,crm")) {
            assertThat(context.getEnvironment().getProperty("relayops.crm.synthetic.scheduler-enabled")).isEqualTo("true");
            assertThat(context.getBeanNamesForType(com.relayops.crm.synthetic.CrmDailyScheduler.class)).isEmpty();
            assertNoWorkersNoSchedulesNoAiCalls(context);
        }
    }

    @Test
    void f0IgnoresWorkersAndAiForcedOnBySystemProperties() {
        Map<String, String> forced = Map.of(
                "relayops.commerce.worker-enabled", "true",
                "relayops.closure.worker-enabled", "true",
                "relayops.ai.enabled", "true",
                "relayops.ai.base-url", aiUrl());
        forced.forEach(System::setProperty);
        try (ConfigurableApplicationContext context = start(Map.of(), "--spring.profiles.active=f0")) {
            assertThat(context.getEnvironment().getProperty("relayops.ai.enabled")).isEqualTo("true");
            assertNoWorkersNoSchedulesNoAiCalls(context);
        } finally {
            forced.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void f0IgnoresWorkersAndAiForcedOnByCommandLineArguments() {
        try (ConfigurableApplicationContext context = start(Map.of(), "--spring.profiles.active=f0",
                "--relayops.commerce.worker-enabled=true", "--relayops.closure.worker-enabled=true",
                "--relayops.ai.enabled=true", "--relayops.ai.base-url=" + aiUrl())) {
            assertThat(context.getEnvironment().getProperty("relayops.commerce.worker-enabled")).isEqualTo("true");
            assertNoWorkersNoSchedulesNoAiCalls(context);
        }
    }

    @Test
    void defaultProfileStillHonoursTheSameSettingsSoTheCounterIsReal() {
        try (ConfigurableApplicationContext context = start(Map.of(
                "RELAYOPS_COMMERCE_WORKERENABLED", "true",
                "RELAYOPS_CLOSURE_WORKERENABLED", "true",
                "RELAYOPS_AI_ENABLED", "true",
                "RELAYOPS_AI_BASEURL", aiUrl()))) {
            assertThat(context.getEnvironment().getActiveProfiles()).doesNotContain(F0Profile.NAME);
            assertThat(context.getBeanNamesForType(CancellationWorker.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(GraceClosureWorker.class)).hasSize(1);
            assertThat(context.getBean(SummaryAnalyzer.class).summarize(Map.of("customerId", "1")).failureCode()).isNull();
            assertThat(AI_REQUESTS.get()).isEqualTo(1);
        }
    }
}
