package com.relayops.crm.flow;

import com.relayops.crm.state.CrmProfile;
import com.relayops.observability.CrmMeters;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 흐름 메시지의 FAKE 대행사(부록 B-9 "FAKE 어댑터" 시험 계약). 실제 대행사·네트워크 호출은 없고, 받은 호출을 모두 `crm_fake_channel_requests`에 남긴다.
 * 계약: 키별 1접수(같은 키로 다시 부르면 같은 접수 번호), 같은 키 조회, 지연, 명확한 실패·거절, 429(Retry-After), 접수하지 않은 무응답,
 * 접수 뒤 응답 유실, 결과 중복 수신. 기록은 부른 쪽 트랜잭션과 따로 커밋해(바깥 대행사처럼) 부른 쪽이 되돌려도 접수 사실은 남는다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
public class FakeMessageChannel {
    /** 부른 쪽이 보는 응답. NO_RESPONSE는 접수했는지 알 수 없음(타임아웃·응답 유실): 결과 미상으로 두고 조회로만 확정한다. */
    public enum Kind { ACCEPTED, RETRYABLE, RATE_LIMITED, REJECTED, NO_RESPONSE }

    public record Response(Kind kind, String providerRequestId, Duration retryAfter, String code) {}

    private final JdbcTemplate db;
    private final TransactionTemplate outside;
    private final Duration timeout;

    public FakeMessageChannel(JdbcTemplate db, PlatformTransactionManager transactions,
                              @Value("${relayops.crm.fake-channel.timeout:PT2S}") Duration timeout) {
        this.db = db;
        this.outside = new TransactionTemplate(transactions);
        this.outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.timeout = timeout;
    }

    record Behavior(String kind, Integer failTimes, Integer retryAfterSeconds, Integer delayMs) {}

    /** 같은 키 호출은 차례로(키 잠금) 처리한다. now는 부른 쪽 업무 시각. */
    public Response send(long organizationId, long customerId, String key, Instant now) {
        Behavior behavior = behavior(organizationId, customerId);
        if (behavior != null && "DELAYED".equals(behavior.kind()) && behavior.delayMs() != null) sleep(behavior.delayMs());
        return outside.execute(status -> {
            db.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", organizationId + ":" + key);
            int call = 1 + db.queryForObject("SELECT count(*) FROM crm_fake_channel_requests WHERE organization_id = ? AND idempotency_key = ?",
                    Integer.class, organizationId, key);
            Optional<String> accepted = lookup(organizationId, key);
            if (accepted.isPresent()) {
                record(organizationId, key, customerId, call, now, "ACCEPTED_SAME_KEY", accepted.get());
                return new Response(Kind.ACCEPTED, accepted.get(), null, "ACCEPTED_SAME_KEY");
            }
            boolean applies = behavior != null && (behavior.failTimes() == null || call <= behavior.failTimes());
            String kind = applies ? behavior.kind() : "ACCEPT";
            return switch (kind) {
                case "FAILED_RETRYABLE" -> answer(organizationId, key, customerId, call, now, Kind.RETRYABLE, "FAKE_CHANNEL_FAILED", null);
                case "REJECTED" -> answer(organizationId, key, customerId, call, now, Kind.REJECTED, "FAKE_CHANNEL_REJECTED", null);
                case "RATE_LIMITED" -> answer(organizationId, key, customerId, call, now, Kind.RATE_LIMITED, "HTTP_429",
                        Duration.ofSeconds(behavior.retryAfterSeconds() == null ? 0 : behavior.retryAfterSeconds()));
                case "TIMEOUT" -> answer(organizationId, key, customerId, call, now, Kind.NO_RESPONSE, "TIMEOUT_NOT_ACCEPTED", null);
                case "LOST_AFTER_ACCEPT" -> {
                    String id = accept(organizationId, key, now);
                    record(organizationId, key, customerId, call, now, "ACCEPTED_RESPONSE_LOST", id);
                    yield new Response(Kind.NO_RESPONSE, null, null, "RESPONSE_LOST");
                }
                case "DELAYED" -> {
                    String id = accept(organizationId, key, now);
                    boolean late = behavior.delayMs() != null && Duration.ofMillis(behavior.delayMs()).compareTo(timeout) >= 0;
                    record(organizationId, key, customerId, call, now, late ? "ACCEPTED_AFTER_TIMEOUT" : "ACCEPTED_DELAYED", id);
                    yield late ? new Response(Kind.NO_RESPONSE, null, null, "TIMEOUT_AFTER_ACCEPT") : new Response(Kind.ACCEPTED, id, null, "ACCEPTED_DELAYED");
                }
                default -> {
                    String id = accept(organizationId, key, now);
                    record(organizationId, key, customerId, call, now, "ACCEPTED", id);
                    yield new Response(Kind.ACCEPTED, id, null, "ACCEPTED");
                }
            };
        });
    }

    /** 같은 키 조회: 접수했으면 접수 번호. */
    public Optional<String> lookup(long organizationId, String key) {
        return db.queryForList("SELECT provider_request_id FROM crm_fake_channel_accepts WHERE organization_id = ? AND idempotency_key = ?",
                String.class, organizationId, key).stream().findFirst();
    }

    /**
     * 결과 수신(도달). 같은 결과 번호가 다시 오면 무시하고 false. 처음이면 발송 시도의 도달 시각을 한 번만 적는다.
     * 접수하지 않은 키의 결과는 받지 않는다.
     */
    public boolean receiveResult(long organizationId, String key, String resultId, Instant at) {
        if (lookup(organizationId, key).isEmpty()) return false;
        int inserted = db.update("""
                INSERT INTO crm_fake_channel_results(organization_id, idempotency_key, result_id, kind, received_at) VALUES (?, ?, ?, 'DELIVERED', ?)
                ON CONFLICT DO NOTHING""", organizationId, key, resultId, Timestamp.from(at));
        if (inserted == 0) return false;
        db.update("UPDATE crm_message_attempts SET delivered_at = COALESCE(delivered_at, ?), updated_at = now() WHERE organization_id = ? AND idempotency_key = ?",
                Timestamp.from(at), organizationId, key);
        return true;
    }

    /** 회사의 (since, until] 호출 수(발송 한도 계산용). */
    public int callsBetween(long organizationId, Instant since, Instant until) {
        return db.queryForObject("SELECT count(*) FROM crm_fake_channel_requests WHERE organization_id = ? AND called_at > ? AND called_at <= ?",
                Integer.class, organizationId, Timestamp.from(since), Timestamp.from(until));
    }

    private Behavior behavior(long organizationId, long customerId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT behavior, fail_times, retry_after_seconds, delay_ms FROM crm_fake_channel_behaviors WHERE organization_id = ? AND customer_id = ?""",
                organizationId, customerId);
        if (!rows.isEmpty()) {
            Map<String, Object> row = rows.get(0);
            return new Behavior((String) row.get("behavior"), (Integer) row.get("fail_times"), (Integer) row.get("retry_after_seconds"),
                    (Integer) row.get("delay_ms"));
        }
        // 기존 고객별 결과 표(V31): UNKNOWN은 접수 뒤 응답 유실, FAILED는 명확한 미접수(재시도 대상)로 읽는다
        return db.queryForList("SELECT outcome FROM crm_fake_channel_outcomes WHERE organization_id = ? AND customer_id = ?", String.class,
                organizationId, customerId).stream().findFirst().map(outcome -> switch (outcome) {
                    case "UNKNOWN" -> new Behavior("LOST_AFTER_ACCEPT", null, null, null);
                    case "FAILED" -> new Behavior("FAILED_RETRYABLE", null, null, null);
                    default -> null;
                }).orElse(null);
    }

    private Response answer(long organizationId, String key, long customerId, int call, Instant now, Kind kind, String code, Duration retryAfter) {
        record(organizationId, key, customerId, call, now, code, null);
        return new Response(kind, null, retryAfter, code);
    }

    private String accept(long organizationId, String key, Instant now) {
        String id = "fake-" + digest(organizationId + ":" + key);
        db.update("INSERT INTO crm_fake_channel_accepts(organization_id, idempotency_key, provider_request_id, accepted_at) VALUES (?, ?, ?, ?)",
                organizationId, key, id, Timestamp.from(now));
        return id;
    }

    private void record(long organizationId, String key, long customerId, int call, Instant now, String response, String providerId) {
        CrmMeters.fakeCall(response);
        db.update("""
                INSERT INTO crm_fake_channel_requests(organization_id, idempotency_key, customer_id, call_no, called_at, response, provider_request_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", organizationId, key, customerId, call, Timestamp.from(now), response, providerId);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
