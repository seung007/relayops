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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 로그인 실패 제한의 동시 요청 시험(F0 인수 보강 검토 2-2절). 모든 대기는 시간 제한이 있는 동기화로 반드시 끝난다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class LoginLimitConcurrencyTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final int PARALLEL = 20;

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void clean() {
        db.update("DELETE FROM login_attempts");
    }

    /** 요청마다 로그인 전 CSRF를 먼저 받아 두고, 모두 준비되면 같은 순간에 로그인을 보낸다. */
    static List<HttpProbe.Reply> loginAtOnce(List<Integer> ports, List<String[]> credentials) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(credentials.size());
        try {
            CyclicBarrier start = new CyclicBarrier(credentials.size());
            List<Future<HttpProbe.Reply>> replies = new ArrayList<>();
            for (int i = 0; i < credentials.size(); i++) {
                String[] credential = credentials.get(i);
                int port = ports.get(i % ports.size());
                replies.add(pool.submit(() -> {
                    HttpProbe http = new HttpProbe(port);
                    String token = csrf(http);
                    start.await(30, TimeUnit.SECONDS);
                    return http.post("/api/console/auth/login", Map.of("email", credential[0], "password", credential[1]), CSRF_HEADER, token);
                }));
            }
            List<HttpProbe.Reply> done = new ArrayList<>();
            for (Future<HttpProbe.Reply> reply : replies) done.add(reply.get(60, TimeUnit.SECONDS));
            return done;
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    static long count(List<HttpProbe.Reply> replies, int status) {
        return replies.stream().filter(reply -> reply.status() == status).count();
    }

    int confirmedFailures(String scope) {
        return db.queryForObject("SELECT count(*) FROM login_attempts WHERE scope=? AND succeeded = FALSE", Integer.class, scope);
    }

    @Test
    void concurrentFailuresOnOneAccountAndIpReachPasswordCheckExactlyNTimes() throws Exception {
        List<String[]> wrong = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) wrong.add(new String[]{AGENT, "wrong-" + i});
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), wrong);

        System.out.println("[F0-LIMIT] 같은 계정·같은 IP 동시 실패 " + PARALLEL + "건 → 401 " + count(replies, 401)
                + "건, 429 " + count(replies, 429) + "건, 계정 확정 실패 행 " + confirmedFailures("ACCOUNT"));
        assertThat(count(replies, 401)).isEqualTo(LIMIT_N);
        assertThat(count(replies, 429)).isEqualTo(PARALLEL - LIMIT_N);
        assertThat(confirmedFailures("ACCOUNT")).isEqualTo(LIMIT_N);
    }
}
