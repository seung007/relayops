package com.relayops.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * 로그인 실패 제한과 인증 사건 기록. 계정·IP 각각 15분 안 실패 5회부터 15분 제한한다(설계서 부록 B-4).
 * 판정은 DB 표로 해서 서버가 여러 대여도 같다. 이메일·IP는 서버 비밀 키로 만든 해시로만 저장한다. 비밀번호·토큰·세션 ID는 남기지 않는다.
 *
 * <p>판정과 기록은 "예약 → 확정"으로 나눈다(F0 인수 보강). 비밀번호 확인 전에 짧은 트랜잭션에서 계정 → IP 순서로 advisory 잠금을 잡고,
 * 확정 실패 수와 만료 전 예약 수를 세어 한도 안이면 예약(PENDING) 행을 넣는다. 확인 뒤에는 예약 행만 FAILED·SUCCEEDED·ABANDONED로
 * 한 번 확정한다. 그래서 동시에 비밀번호 확인까지 가는 요청은 확정 실패 + 예약이 한도를 넘지 않는다.
 * 15분 제한은 확정 실패로만 생긴다. 예약이 한도를 채운 순간의 요청은 reservation-wait 동안 짧게 다시 판정하고, 그래도 차 있으면
 * 짧은 Retry-After(1~2초)로 거절하며 실패로 기록하지 않는다.
 */
@Component
@Profile(F0Profile.NAME)
public class AuthRecorder {
    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);
    private static final int ACCOUNT_LOCK = 0x5241_0001;
    private static final int IP_LOCK = 0x5241_0002;
    private static final long RETRY_POLL_MILLIS = 50;
    private static final Logger log = LoggerFactory.getLogger(AuthRecorder.class);

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final byte[] hashKey;
    private final Duration reservationTtl;
    private final Duration reservationWait;

    public AuthRecorder(JdbcTemplate db, TransactionTemplate transaction,
                        @Value("${relayops.auth.key-hash-secret}") String hashSecret,
                        @Value("${relayops.auth.reservation-ttl:PT30S}") Duration reservationTtl,
                        @Value("${relayops.auth.reservation-wait:PT2S}") Duration reservationWait) {
        this.db = db;
        this.transaction = transaction;
        this.hashKey = hashSecret.getBytes(StandardCharsets.UTF_8);
        this.reservationTtl = reservationTtl;
        this.reservationWait = reservationWait;
    }

    public enum Verdict { RESERVED, LIMITED, BUSY }

    public enum Outcome { FAILED, SUCCEEDED, ABANDONED }

    /** 예약 결과. RESERVED면 두 예약 행 ID를, LIMITED·BUSY면 Retry-After 초를 담는다. */
    public record Gate(Verdict verdict, long retryAfterSeconds, long accountAttemptId, long ipAttemptId) {}

    public String accountKey(String emailNormalized) {
        return hmac("account:" + emailNormalized);
    }

    public String ipKey(String remoteAddress) {
        return hmac("ip:" + remoteAddress);
    }

    /** 예약을 시도한다. 예약이 한도를 채워 BUSY면 reservation-wait 동안 짧게 다시 판정한다. */
    public Gate reserve(String accountKey, String ipKey) {
        long deadline = System.nanoTime() + reservationWait.toNanos();
        while (true) {
            Gate gate = transaction.execute(status -> reserveOnce(accountKey, ipKey));
            long remaining = deadline - System.nanoTime();
            if (gate.verdict() != Verdict.BUSY || remaining <= 0) return gate;
            try {
                Thread.sleep(Math.min(RETRY_POLL_MILLIS, Math.max(1, remaining / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return gate;
            }
        }
    }

    private Gate reserveOnce(String accountKey, String ipKey) {
        // 계정 → IP 고정 순서. 모든 요청이 같은 순서로 잡으므로 서로 기다리다 멈추는 일이 없다.
        db.queryForList("SELECT pg_advisory_xact_lock(?, hashtext(?))", ACCOUNT_LOCK, accountKey);
        db.queryForList("SELECT pg_advisory_xact_lock(?, hashtext(?))", IP_LOCK, ipKey);
        Usage account = usage("ACCOUNT", accountKey, true);
        Usage ip = usage("IP", ipKey, false);

        long limitedWait = Math.max(account.limitedWait(), ip.limitedWait());
        if (limitedWait > 0) return new Gate(Verdict.LIMITED, limitedWait, 0, 0);
        if (account.full() || ip.full()) {
            long untilExpiry = Math.max(account.busyWait(), ip.busyWait());
            return new Gate(Verdict.BUSY, Math.max(1, Math.min(2, untilExpiry)), 0, 0);
        }
        long accountId = pending("ACCOUNT", accountKey);
        long ipId = pending("IP", ipKey);
        return new Gate(Verdict.RESERVED, 0, accountId, ipId);
    }

    private record Usage(long failures, long pending, long secondsUntilUnlock, long secondsUntilExpiry) {
        long limitedWait() {
            return failures >= MAX_FAILURES ? Math.max(1, secondsUntilUnlock) : 0;
        }

        boolean full() {
            return failures + pending >= MAX_FAILURES;
        }

        long busyWait() {
            return full() ? secondsUntilExpiry : 0;
        }
    }

    /** 계정 실패는 그 계정의 마지막 성공 뒤만 센다. IP 실패는 성공과 관계없이 센다(여러 계정을 돌려 찍는 시도). 만료된 예약은 세지 않는다. */
    private Usage usage(String scope, String key, boolean resetOnSuccess) {
        String sinceSuccess = resetOnSuccess
                ? " AND attempted_at > COALESCE((SELECT max(attempted_at) FROM login_attempts WHERE scope = ? AND key_hash = ? AND status = 'SUCCEEDED'), '-infinity')"
                : "";
        String sql = """
                SELECT count(*) FILTER (WHERE status = 'FAILED') AS failures,
                       count(*) FILTER (WHERE status = 'PENDING' AND expires_at > clock_timestamp()) AS pending,
                       CEIL(EXTRACT(EPOCH FROM (max(attempted_at) FILTER (WHERE status = 'FAILED') + make_interval(secs => ?) - clock_timestamp()))) AS unlock,
                       CEIL(EXTRACT(EPOCH FROM (min(expires_at) FILTER (WHERE status = 'PENDING' AND expires_at > clock_timestamp()) - clock_timestamp()))) AS expiry
                FROM login_attempts
                WHERE scope = ? AND key_hash = ?
                  AND attempted_at > clock_timestamp() - make_interval(secs => ?)""" + sinceSuccess;
        Object[] args = resetOnSuccess
                ? new Object[]{WINDOW.toSeconds(), scope, key, WINDOW.toSeconds(), scope, key}
                : new Object[]{WINDOW.toSeconds(), scope, key, WINDOW.toSeconds()};
        return db.queryForObject(sql, (rs, n) -> new Usage(rs.getLong("failures"), rs.getLong("pending"),
                rs.getLong("unlock"), rs.getLong("expiry")), args);
    }

    private long pending(String scope, String key) {
        return db.queryForObject("""
                INSERT INTO login_attempts(scope, key_hash, status, attempted_at, expires_at)
                VALUES (?, ?, 'PENDING', clock_timestamp(), clock_timestamp() + make_interval(secs => ?)) RETURNING id""",
                Long.class, scope, key, reservationTtl.toMillis() / 1000.0);
    }

    /**
     * 예약 행을 결과로 확정한다. PENDING일 때만 한 번 바꾼다(중복 확정 없음). 예약 유효 시간이 지난 뒤 끝난 확인도
     * 아직 PENDING이면 결과대로 확정한다. 바뀐 행 수를 돌려준다.
     */
    public int settle(Gate gate, Outcome outcome) {
        int updated = db.update("UPDATE login_attempts SET status = ?, decided_at = clock_timestamp() WHERE id IN (?, ?) AND status = 'PENDING'",
                outcome.name(), gate.accountAttemptId(), gate.ipAttemptId());
        if (updated != 2) log.warn("login attempt reservation settled partially: outcome={}, rows={}", outcome, updated);
        return updated;
    }

    public void event(String type, Long userId, Long organizationId, String accountKey, String ipKey, String reason, String requestId) {
        db.update("""
                INSERT INTO auth_events(event_type, user_id, organization_id, account_key_hash, ip_hash, reason, request_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", type, userId, organizationId, accountKey, ipKey, reason, requestId);
    }

    private String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
