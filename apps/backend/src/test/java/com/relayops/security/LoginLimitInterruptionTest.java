package com.relayops.security;

import com.relayops.RelayOpsBackendApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 비밀번호 확인이 결론 없이 끝난 경우(F0 인수 보강 검토 2-2절 "검증 중단", "중단 후 재시작").
 * 시험용 인코더가 특정 비밀번호에서 예외를 던지거나(중단) 신호를 기다린다(서버가 확인 도중 죽은 상황).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"relayops.auth.reservation-ttl=PT10S", "spring.main.allow-bean-definition-overriding=true"})
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class LoginLimitInterruptionTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final String ABORT = "abort-during-check";
    static final String BLOCK = "block-during-check";
    static final CountDownLatch RELEASE = new CountDownLatch(1);

    /** 실제 Argon2id 인코더를 감싸 두 비밀번호에서만 다르게 움직인다. */
    static final class InterruptingEncoder implements PasswordEncoder {
        private final PasswordEncoder real = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();

        @Override
        public String encode(CharSequence raw) {
            return real.encode(raw);
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            if (ABORT.contentEquals(raw)) throw new IllegalStateException("시험용 확인 중단");
            if (BLOCK.contentEquals(raw)) {
                // 서버가 확인 도중 죽은 상황: 서버를 닫으며 스레드를 깨워도 확인을 끝내지 않는다(최대 60초 뒤 풀림).
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                boolean interrupted = false;
                while (RELEASE.getCount() > 0 && System.nanoTime() < deadline) {
                    try {
                        RELEASE.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
                return false;
            }
            return real.matches(raw, encoded);
        }
    }

    @TestConfiguration
    static class Encoder {
        @Bean @Primary
        PasswordEncoder interruptingEncoder() {
            return new InterruptingEncoder();
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void clean() {
        db.update("DELETE FROM login_attempts");
    }

    int rows(String status) {
        return db.queryForObject("SELECT count(*) FROM login_attempts WHERE status=?", Integer.class, status);
    }

    @Test
    void anExceptionDuringPasswordCheckIsAbandonedNotFailed() {
        HttpProbe.Reply aborted = login(new HttpProbe(port), AGENT, ABORT);
        System.out.println("[F0-LIMIT] 확인 중 예외 → " + aborted.status() + ", ABANDONED " + rows("ABANDONED") + ", FAILED " + rows("FAILED"));
        assertThat(aborted.status()).isGreaterThanOrEqualTo(500);
        assertThat(rows("ABANDONED")).isEqualTo(2);
        assertThat(rows("FAILED")).isZero();
        assertThat(rows("PENDING")).isZero();
        for (int i = 0; i < LIMIT_N + 1; i++) login(new HttpProbe(port), AGENT, ABORT);
        assertThat(login(new HttpProbe(port), AGENT, PASSWORD).status()).as("중단만 쌓여도 잠기지 않음").isEqualTo(200);
    }

    @Test
    void reservationsOfAServerThatStoppedMidCheckStopCountingAfterExpiry() throws Exception {
        ConfigurableApplicationContext serverA = new SpringApplicationBuilder(RelayOpsBackendApplication.class, Encoder.class)
                .profiles(F0Profile.NAME)
                    // application.yml이 RELAYOPS_DB_URL 기본값을 두므로 기본 속성이 아닌 실행 인자로 시험 DB를 넘긴다.
                    .run("--server.port=0", "--server.shutdown=immediate", "--spring.main.allow-bean-definition-overriding=true",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(), "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--relayops.auth.reservation-ttl=PT15S");
        int portA = ((WebServerApplicationContext) serverA).getWebServer().getPort();
        ExecutorService pool = Executors.newFixedThreadPool(LIMIT_N);
        try {
            // A에서 N건이 비밀번호 확인 도중 멈춘다 → 계정·IP 예약이 한도를 채운다.
            List<Future<?>> stuck = new ArrayList<>();
            for (int i = 0; i < LIMIT_N; i++) {
                stuck.add(pool.submit(() -> {
                    HttpProbe http = new HttpProbe(portA);
                    String token = csrf(http);
                    try {
                        http.post("/api/console/auth/login", Map.of("email", MANAGER, "password", BLOCK), CSRF_HEADER, token);
                    } catch (AssertionError ignored) {
                        // A를 닫으면 연결이 끊긴다.
                    }
                }));
            }
            long deadline = System.currentTimeMillis() + 30_000;
            while (rows("PENDING") < LIMIT_N * 2 && System.currentTimeMillis() < deadline) TimeUnit.MILLISECONDS.sleep(50);
            assertThat(rows("PENDING")).isEqualTo(LIMIT_N * 2);

            // A가 확인 도중 죽는다(확정하지 못함).
            serverA.close();
            serverA = null;
            assertThat(rows("PENDING")).as("A의 예약은 확정되지 않은 채 남음").isEqualTo(LIMIT_N * 2);

            // 같은 DB의 서버 B: 예약 유효 시간 안에는 A의 예약이 자리를 차지한다.
            HttpProbe.Reply busy = login(new HttpProbe(port), MANAGER, PASSWORD);
            System.out.println("[F0-LIMIT] A 예약 유효 중 B 로그인 → " + busy.status() + " Retry-After " + busy.header("Retry-After"));
            assertThat(busy.status()).isEqualTo(429);
            assertThat(Long.parseLong(busy.header("Retry-After"))).isBetween(1L, 2L);

            // 만료 뒤에는 세지 않는다.
            long expiryWait = System.currentTimeMillis() + 30_000;
            while (db.queryForObject("SELECT count(*) FROM login_attempts WHERE status='PENDING' AND expires_at > clock_timestamp()", Integer.class) > 0
                    && System.currentTimeMillis() < expiryWait) {
                TimeUnit.MILLISECONDS.sleep(100);
            }
            HttpProbe.Reply after = login(new HttpProbe(port), MANAGER, PASSWORD);
            System.out.println("[F0-LIMIT] A 예약 만료 뒤 B 로그인 → " + after.status() + ", FAILED " + rows("FAILED"));
            assertThat(after.status()).isEqualTo(200);
            assertThat(rows("FAILED")).isZero();
        } finally {
            RELEASE.countDown();
            if (serverA != null) serverA.close();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        // A의 멈춘 확인이 풀린 뒤에도 A는 이미 닫혀 확정하지 못한다. 실패로 남은 행은 없다.
        assertThat(rows("FAILED")).isZero();
    }
}
