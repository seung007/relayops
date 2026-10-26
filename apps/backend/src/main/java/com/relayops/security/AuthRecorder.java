package com.relayops.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * 로그인 실패 제한과 인증 사건 기록. 계정·IP 각각 15분 안 실패 5회부터 15분 제한한다(설계서 부록 B-4).
 * 판정은 DB 표로 해서 서버가 여러 대여도 같다. 이메일·IP는 서버 비밀 키로 만든 해시로만 저장한다. 비밀번호·토큰·세션 ID는 남기지 않는다.
 */
@Component
@Profile(F0Profile.NAME)
public class AuthRecorder {
    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final JdbcTemplate db;
    private final byte[] hashKey;

    public AuthRecorder(JdbcTemplate db, @Value("${relayops.auth.key-hash-secret}") String hashSecret) {
        this.db = db;
        this.hashKey = hashSecret.getBytes(StandardCharsets.UTF_8);
    }

    public record Limit(boolean limited, long retryAfterSeconds) {}

    public String accountKey(String emailNormalized) {
        return hmac("account:" + emailNormalized);
    }

    public String ipKey(String remoteAddress) {
        return hmac("ip:" + remoteAddress);
    }

    /** 계정 실패는 그 계정의 마지막 성공 뒤만 센다. IP 실패는 성공과 관계없이 센다(여러 계정을 돌려 찍는 시도). */
    public Limit limit(String accountKey, String ipKey) {
        long account = waitSeconds("ACCOUNT", accountKey, true);
        long ip = waitSeconds("IP", ipKey, false);
        long wait = Math.max(account, ip);
        return new Limit(wait > 0, wait);
    }

    private long waitSeconds(String scope, String key, boolean resetOnSuccess) {
        String sinceSuccess = resetOnSuccess
                ? " AND attempted_at > COALESCE((SELECT max(attempted_at) FROM login_attempts WHERE scope = ? AND key_hash = ? AND succeeded), '-infinity')"
                : "";
        String sql = """
                SELECT count(*) AS failures,
                       CEIL(EXTRACT(EPOCH FROM (max(attempted_at) + make_interval(secs => ?) - clock_timestamp()))) AS wait
                FROM login_attempts
                WHERE scope = ? AND key_hash = ? AND NOT succeeded
                  AND attempted_at > clock_timestamp() - make_interval(secs => ?)""" + sinceSuccess;
        Object[] args = resetOnSuccess
                ? new Object[]{WINDOW.toSeconds(), scope, key, WINDOW.toSeconds(), scope, key}
                : new Object[]{WINDOW.toSeconds(), scope, key, WINDOW.toSeconds()};
        return db.queryForObject(sql, (rs, n) -> {
            long failures = rs.getLong("failures");
            if (failures < MAX_FAILURES) return 0L;
            return Math.max(1L, rs.getLong("wait"));
        }, args);
    }

    public void attempt(String accountKey, String ipKey, boolean succeeded) {
        db.update("INSERT INTO login_attempts(scope, key_hash, succeeded, attempted_at) VALUES ('ACCOUNT', ?, ?, clock_timestamp()), ('IP', ?, ?, clock_timestamp())",
                accountKey, succeeded, ipKey, succeeded);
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
