package com.relayops.security;

import com.relayops.RelayOpsBackendApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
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
 * 로그인 실패 제한의 동시 요청 시험(F0 인수 보강 검토 2-2절). 기대값은 단계 1에서 확인한 N(LIMIT_N)을 쓴다.
 * 동시 시험은 매번 20회 반복한다. 모든 대기는 시간 제한이 있는 동기화(barrier·future 타임아웃)로 반드시 끝난다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "relayops.auth.reservation-ttl=PT10S")
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class LoginLimitConcurrencyTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final int PARALLEL = 20;
    static final int REPEAT = 20;
    static ConfigurableApplicationContext second;

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void clean() {
        db.update("DELETE FROM login_attempts");
    }

    @AfterAll
    static void closeSecondServer() {
        if (second != null) second.close();
    }

    /** 같은 DB를 쓰는 두 번째 서버(자기 연결 풀). 여러 서버 시험에서만 띄운다. */
    static int secondServerPort() {
        if (second == null) {
            second = new SpringApplicationBuilder(RelayOpsBackendApplication.class).profiles(F0Profile.NAME)
                    // application.yml이 RELAYOPS_DB_URL 기본값을 두므로 기본 속성이 아닌 실행 인자로 시험 DB를 넘긴다.
                    .run("--server.port=0", "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                            "--spring.datasource.username=" + POSTGRES.getUsername(), "--spring.datasource.password=" + POSTGRES.getPassword(),
                            "--relayops.auth.reservation-ttl=PT10S");
        }
        return ((WebServerApplicationContext) second).getWebServer().getPort();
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

    static List<String[]> same(String email, String password, int times) {
        List<String[]> list = new ArrayList<>();
        for (int i = 0; i < times; i++) list.add(new String[]{email, password});
        return list;
    }

    int rows(String scope, String status) {
        return db.queryForObject("SELECT count(*) FROM login_attempts WHERE scope=? AND status=?", Integer.class, scope, status);
    }

    void report(String name, List<HttpProbe.Reply> replies) {
        System.out.println("[F0-LIMIT] " + name + " → 200 " + count(replies, 200) + ", 401 " + count(replies, 401) + ", 429 " + count(replies, 429)
                + " | 계정 FAILED " + rows("ACCOUNT", "FAILED") + ", IP FAILED " + rows("IP", "FAILED")
                + ", PENDING " + (rows("ACCOUNT", "PENDING") + rows("IP", "PENDING")));
    }

    void noReservationLeft() {
        assertThat(rows("ACCOUNT", "PENDING") + rows("IP", "PENDING")).as("남은 예약").isZero();
    }

    @RepeatedTest(REPEAT)
    void concurrentFailuresOnOneAccountAndIpReachPasswordCheckExactlyNTimes() throws Exception {
        List<String[]> wrong = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) wrong.add(new String[]{AGENT, "wrong-" + i});
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), wrong);

        report("같은 계정·같은 IP 동시 실패 " + PARALLEL + "건", replies);
        assertThat(count(replies, 401)).isEqualTo(LIMIT_N);
        assertThat(count(replies, 429)).isEqualTo(PARALLEL - LIMIT_N);
        assertThat(rows("ACCOUNT", "FAILED")).isEqualTo(LIMIT_N);
        noReservationLeft();
    }

    @RepeatedTest(REPEAT)
    void afterNMinusOneFailuresOnlyOneConcurrentAttemptReachesPasswordCheck() throws Exception {
        HttpProbe http = new HttpProbe(port);
        for (int i = 0; i < LIMIT_N - 1; i++) assertThat(login(http, PLANNER, "wrong-" + i).status()).isEqualTo(401);
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), same(PLANNER, "wrong-again", PARALLEL));

        report("실패 N-1회 뒤 동시 실패 " + PARALLEL + "건", replies);
        assertThat(count(replies, 401)).isEqualTo(1);
        assertThat(count(replies, 429)).isEqualTo(PARALLEL - 1);
        assertThat(rows("ACCOUNT", "FAILED")).isEqualTo(LIMIT_N);
        noReservationLeft();
    }

    @RepeatedTest(REPEAT)
    void concurrentFailuresOnDifferentAccountsFromOneIpReachPasswordCheckExactlyNTimes() throws Exception {
        List<String[]> wrong = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) wrong.add(new String[]{"nobody-" + i + "@f0.relayops.test", "wrong"});
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), wrong);

        report("같은 IP·다른 계정 동시 실패 " + PARALLEL + "건", replies);
        assertThat(count(replies, 401)).isEqualTo(LIMIT_N);
        assertThat(rows("IP", "FAILED")).isEqualTo(LIMIT_N);
        noReservationLeft();
    }

    @RepeatedTest(REPEAT)
    void concurrentSuccessesLeaveNoFailureNoReservationAndNoLock() throws Exception {
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), same(OWNER, PASSWORD, LIMIT_N - 1));

        report("같은 계정 동시 성공 " + (LIMIT_N - 1) + "건", replies);
        assertThat(count(replies, 200)).isEqualTo(LIMIT_N - 1);
        assertThat(rows("ACCOUNT", "FAILED") + rows("IP", "FAILED")).isZero();
        assertThat(rows("ACCOUNT", "SUCCEEDED")).isEqualTo(LIMIT_N - 1);
        noReservationLeft();
        assertThat(login(new HttpProbe(port), OWNER, PASSWORD).status()).isEqualTo(200);
    }

    @RepeatedTest(REPEAT)
    void mixedConcurrentAttemptsCountOnlyCheckedWrongPasswordsAsFailures() throws Exception {
        List<String[]> mixed = new ArrayList<>();
        for (int i = 0; i < 12; i++) mixed.add(new String[]{MANAGER, i % 3 == 0 ? PASSWORD : "wrong-" + i});
        long eventsBefore = db.queryForObject("SELECT COALESCE(max(id), 0) FROM auth_events", Long.class);
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port), mixed);

        report("같은 계정 성공 4·실패 8 혼합 동시", replies);
        assertThat(rows("ACCOUNT", "FAILED")).as("확정 실패 = 확인까지 간 틀린 요청").isEqualTo((int) count(replies, 401));
        assertThat(rows("ACCOUNT", "SUCCEEDED")).as("성공은 실패로 세지 않음").isEqualTo((int) count(replies, 200));
        assertThat(count(replies, 401)).isLessThanOrEqualTo(LIMIT_N);
        assertThat(count(replies, 200) + count(replies, 401) + count(replies, 429)).isEqualTo(mixed.size());
        noReservationLeft();
        // 예약이 차서 거절된 요청은 실패로 남지 않고 Retry-After가 짧다(1~2초).
        int busy = db.queryForObject("SELECT count(*) FROM auth_events WHERE reason='RESERVATIONS_FULL' AND id > ?", Integer.class, eventsBefore);
        int limited = db.queryForObject("SELECT count(*) FROM auth_events WHERE reason='RATE_LIMITED' AND id > ?", Integer.class, eventsBefore);
        assertThat(busy + limited).isEqualTo((int) count(replies, 429));
        long shortRetry = replies.stream().filter(reply -> reply.status() == 429)
                .filter(reply -> Long.parseLong(reply.header("Retry-After")) <= 2).count();
        assertThat(shortRetry).as("예약이 차서 거절된 요청의 Retry-After ≤ 2초").isGreaterThanOrEqualTo(busy);
        replies.stream().filter(reply -> reply.status() == 429)
                .forEach(reply -> assertThat(reply.json().get("code").asText()).isEqualTo("LOGIN_RATE_LIMITED"));
    }

    @RepeatedTest(REPEAT)
    void twoServersOnOneDatabaseShareTheLimit() throws Exception {
        int other = secondServerPort();
        List<String[]> wrong = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) wrong.add(new String[]{ADMIN, "wrong-" + i});
        List<HttpProbe.Reply> replies = loginAtOnce(List.of(port, other), wrong);

        report("서버 2대·같은 DB 동시 실패 " + PARALLEL + "건", replies);
        assertThat(count(replies, 401)).isEqualTo(LIMIT_N);
        assertThat(rows("ACCOUNT", "FAILED")).isEqualTo(LIMIT_N);
        noReservationLeft();
    }
}
