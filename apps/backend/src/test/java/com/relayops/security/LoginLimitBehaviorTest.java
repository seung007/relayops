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

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 로그인 실패 제한의 순차 동작 기록(F0 인수 보강 단계 1). 보강 전 코드에서 먼저 돌려 지금 동작을 적고, 보강 뒤에도 같은 동작인지 본다.
 * 기록하는 것: 몇 번째 실패부터 429인지(N), 성공 뒤 계정 실패 초기화, IP는 초기화 안 됨, Retry-After 기준 시각,
 * 제한 중 시도는 기록 안 됨, 마지막 실패 + 15분 경계.
 * 계정·IP 해시 행을 직접 넣을 때는 요청 IP(127.0.0.1)와 같은 해시 키를 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(F0Profile.NAME)
@Testcontainers
class LoginLimitBehaviorTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired AuthRecorder recorder;

    @BeforeEach
    void clean() {
        db.update("DELETE FROM login_attempts");
    }

    private HttpProbe.Reply attempt(String email, String password) {
        return login(new HttpProbe(port), email, password);
    }

    private void failure(String scope, String key, String age) {
        db.update("INSERT INTO login_attempts(scope, key_hash, succeeded, attempted_at) VALUES (?, ?, FALSE, clock_timestamp() - ?::interval)",
                scope, key, age);
    }

    private int rows() {
        return db.queryForObject("SELECT count(*) FROM login_attempts", Integer.class);
    }

    @Test
    void theLimitStartsAfterTheNthSequentialFailure() {
        int failures = 0;
        HttpProbe.Reply reply = null;
        for (int i = 0; i < 20; i++) {
            reply = attempt(PLANNER, "wrong-" + i);
            if (reply.status() != 401) break;
            failures++;
        }
        System.out.println("[F0-LIMIT] 순차 실패 " + failures + "회까지 401, 다음 요청 " + reply.status());
        assertThat(reply.status()).isEqualTo(429);
        assertThat(failures).as("계약 문구: 계정·IP 각각 15분 안 실패 5회부터 15분 제한").isEqualTo(LIMIT_N);
        // 제한 중에는 맞는 비밀번호도 429
        assertThat(attempt(PLANNER, PASSWORD).status()).isEqualTo(429);
    }

    @Test
    void successResetsTheAccountCountButNotTheIpCount() {
        String account = recorder.accountKey(PLANNER);
        for (int i = 0; i < LIMIT_N - 1; i++) failure("ACCOUNT", account, "1 minute");
        assertThat(attempt(PLANNER, PASSWORD).status()).isEqualTo(200);
        // 성공 뒤로는 계정 실패를 새로 센다: 초기화가 없다면 2N-2회라 제한됐을 상황에서도 N-1회라 통과
        for (int i = 0; i < LIMIT_N - 1; i++) failure("ACCOUNT", account, "0 seconds");
        assertThat(attempt(PLANNER, PASSWORD).status()).isEqualTo(200);
        // 마지막 성공 뒤 실패가 N회가 되면 제한
        for (int i = 0; i < LIMIT_N; i++) failure("ACCOUNT", account, "0 seconds");
        assertThat(attempt(PLANNER, PASSWORD).status()).isEqualTo(429);

        // IP 실패는 같은 IP의 성공 뒤에도 그대로 센다.
        db.update("DELETE FROM login_attempts");
        String ip = recorder.ipKey("127.0.0.1");
        for (int i = 0; i < LIMIT_N - 1; i++) failure("IP", ip, "1 minute");
        assertThat(attempt(OWNER, PASSWORD).status()).isEqualTo(200);
        failure("IP", ip, "0 seconds");
        assertThat(attempt(OWNER, PASSWORD).status()).isEqualTo(429);
    }

    @Test
    void retryAfterCountsFromTheLastFailureAndLimitedAttemptsAreNotRecorded() {
        String account = recorder.accountKey(ADMIN);
        for (int i = 0; i < LIMIT_N - 1; i++) failure("ACCOUNT", account, "14 minutes");
        failure("ACCOUNT", account, "10 minutes");
        int before = rows();
        HttpProbe.Reply limited = attempt(ADMIN, PASSWORD);
        assertThat(limited.status()).isEqualTo(429);
        long retryAfter = Long.parseLong(limited.header("Retry-After"));
        System.out.println("[F0-LIMIT] 마지막 실패 10분 전, 가장 오래된 실패 14분 전 → Retry-After " + retryAfter);
        assertThat(retryAfter).as("마지막 실패 + 15분까지").isBetween(295L, 301L);
        assertThat(rows()).as("제한 중 시도는 login_attempts에 남지 않음").isEqualTo(before);
    }

    @Test
    void theLimitEndsFifteenMinutesAfterTheLastFailure() {
        String account = recorder.accountKey(MARKETER);
        for (int i = 0; i < LIMIT_N; i++) failure("ACCOUNT", account, "14 minutes 55 seconds");
        HttpProbe.Reply justBefore = attempt(MARKETER, PASSWORD);
        assertThat(justBefore.status()).as("마지막 실패 + 15분 직전").isEqualTo(429);
        assertThat(Long.parseLong(justBefore.header("Retry-After"))).isBetween(1L, 6L);

        db.update("UPDATE login_attempts SET attempted_at = clock_timestamp() - interval '15 minutes 1 second'");
        assertThat(attempt(MARKETER, PASSWORD).status()).as("마지막 실패 + 15분 직후").isEqualTo(200);
    }

    // ── 아래는 보강(V27 예약 → 확정) 뒤 규칙 ──

    @Test
    void expiredReservationsAreNotCountedButLiveOnesAre() {
        String account = recorder.accountKey(AGENT);
        for (int i = 0; i < LIMIT_N; i++) {
            db.update("INSERT INTO login_attempts(scope, key_hash, status, expires_at) VALUES ('ACCOUNT', ?, 'PENDING', clock_timestamp() + interval '1 minute')",
                    account);
        }
        HttpProbe.Reply busy = attempt(AGENT, PASSWORD);
        assertThat(busy.status()).as("만료 전 예약이 한도를 채움").isEqualTo(429);
        assertThat(Long.parseLong(busy.header("Retry-After"))).isBetween(1L, 2L);
        assertThat(db.queryForObject("SELECT count(*) FROM login_attempts WHERE status='FAILED'", Integer.class)).as("짧은 거절은 실패 아님").isZero();
        assertThat(db.queryForObject("SELECT reason FROM auth_events WHERE event_type='LOGIN_RATE_LIMITED' ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("RESERVATIONS_FULL");

        db.update("UPDATE login_attempts SET expires_at = clock_timestamp() - interval '1 second' WHERE status='PENDING'");
        assertThat(attempt(AGENT, PASSWORD).status()).as("만료된 예약은 세지 않음").isEqualTo(200);
    }

    @Test
    void aReservationIsSettledOnceEvenAfterItExpired() {
        AuthRecorder.Gate gate = recorder.reserve(recorder.accountKey(OWNER), recorder.ipKey("198.51.100.7"));
        assertThat(gate.verdict()).isEqualTo(AuthRecorder.Verdict.RESERVED);
        db.update("UPDATE login_attempts SET expires_at = clock_timestamp() - interval '1 second' WHERE status='PENDING'");
        assertThat(recorder.settle(gate, AuthRecorder.Outcome.FAILED)).as("만료 뒤 끝난 확인도 PENDING이면 확정").isEqualTo(2);
        assertThat(recorder.settle(gate, AuthRecorder.Outcome.SUCCEEDED)).as("이미 확정된 예약은 다시 확정하지 않음").isZero();
        assertThat(db.queryForList("SELECT status FROM login_attempts ORDER BY id", String.class)).containsExactly("FAILED", "FAILED");
    }
}
