package com.relayops.crm.visitor;

import com.relayops.ax.queue.CsAiJobs;
import com.relayops.crm.state.CrmProfile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 비회원 방문자 문의와 FAKE 주문 증명(설계서 2부 7장, 결정 D34). 방문자는 회사 범위 세션으로 일반 질문을 바로 하고, 주문 정보는 일회용 코드를 통과한
 * 그 주문만 본다. 주문번호·연락처 끝 4자리는 후보를 찾는 보조값일 뿐 본인 확인이 아니다. 후보가 없어도 같은 모양의 도전을 만들어 존재를 드러내지 않는다.
 * 코드 시작 가설: 무작위 8자리, 5분 만료, 1회 사용, 5회 오답이면 도전 폐기·15분 제한, 재전송 최소 60초, 세션·주문번호별 1시간 5회.
 * 코드·연락처 원문은 저장하지 않고 로그에 남기지 않는다. 연동 전이라 발송은 FAKE이며, 합성 환경에서만 FAKE 수신함 값으로 코드를 돌려준다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class VisitorService {
    static final Duration SESSION_TTL = Duration.ofHours(24);
    static final Duration CODE_TTL = Duration.ofMinutes(5);
    static final Duration RESEND_GAP = Duration.ofSeconds(60);
    static final Duration LOCK = Duration.ofMinutes(15);
    static final Duration CHALLENGE_WINDOW = Duration.ofHours(1);
    static final Duration CLAIM_TTL = Duration.ofMinutes(30);
    static final int MAX_FAILED = 5;
    static final int MAX_CHALLENGES_PER_HOUR = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final byte[] secret;
    private final boolean fakeCodeVisible;
    private final CsAiJobs aiJobs;
    private final boolean aiQueue;

    /**
     * aiQueue(relayops.cs.ai-queue.enabled)를 켜면 방문자 문의도 CS 흐름(문의 → AI 상담 → 이관)을 탄다(2026-11-05 결정 기록 "6분 시험", 안 A).
     * 예전에는 확인 안 된 방문자라 상담을 사람 전용(HUMAN_ONLY)으로만 만들었다. 지금은 AI가 먼저 보고, 주문 확인 전이라 주문 정보가 없으면
     * 기존 이관 조건이 상담사에게 넘긴다. 방문자 고객 행의 CRM 자동화 제외(automation_excluded)는 그대로 둔다.
     */
    public VisitorService(JdbcTemplate db, TransactionTemplate transaction,
                          @Value("${relayops.visitor.code-secret:}") String secret,
                          @Value("${relayops.visitor.fake-code-visible:false}") boolean fakeCodeVisible,
                          CsAiJobs aiJobs, @Value("${relayops.cs.ai-queue.enabled:false}") boolean aiQueue) {
        this.db = db;
        this.transaction = transaction;
        this.aiJobs = aiJobs;
        this.aiQueue = aiQueue;
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        this.secret = secret == null || secret.isBlank() ? random : secret.getBytes(StandardCharsets.UTF_8);
        this.fakeCodeVisible = fakeCodeVisible;
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String mac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public record Session(long id, long organizationId, long customerId) {}

    /** 머리글 토큰의 지금 유효한 세션. 없거나 만료·폐기면 빈 값. */
    public Optional<Session> session(String token, Instant now) {
        if (token == null || token.isBlank() || token.length() > 100) return Optional.empty();
        return db.query("""
                SELECT id, organization_id, customer_id FROM visitor_sessions WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > ?""",
                (rs, n) -> new Session(rs.getLong("id"), rs.getLong("organization_id"), rs.getLong("customer_id")), sha256(token), Timestamp.from(now))
                .stream().findFirst();
    }

    public record Started(long conversationId, String token, Instant expiresAt, String failure) {}

    /** 방문자 문의 시작. 토큰이 있으면 같은 방문자(같은 회사만)에게 새 상담을 더하고, 없으면 새 세션과 식별 전 고객 행을 만든다. */
    public Started start(Long organizationId, String token, String subject, String body, Instant now) {
        return transaction.execute(status -> {
            Optional<Session> existing = session(token, now);
            Session session;
            String issued = null;
            Instant expires = null;
            if (existing.isPresent()) {
                session = existing.get();
                if (organizationId != null && organizationId != session.organizationId()) return new Started(0, null, null, "ORGANIZATION_MISMATCH");
            } else {
                // 사람 전용 고객사(설계서 2부 10장)는 사이트 연결로만 문의를 받는다. 공개 방문자 경로로 그 회사에 상담을 만들 수 없다
                if (organizationId == null || !Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM organizations o WHERE o.id = ?
                                       AND NOT EXISTS (SELECT 1 FROM human_only_tenants h WHERE h.organization_id = o.id))""",
                        Boolean.class, organizationId))) {
                    return new Started(0, null, null, "ORGANIZATION_NOT_FOUND");
                }
                long customer = db.queryForObject("""
                        INSERT INTO customers(organization_id, external_key, name, automation_excluded) VALUES (?, ?, '방문자', TRUE) RETURNING id""",
                        Long.class, organizationId, "visitor:" + UUID.randomUUID());
                issued = newToken();
                expires = now.plus(SESSION_TTL);
                long id = db.queryForObject("""
                        INSERT INTO visitor_sessions(organization_id, customer_id, token_hash, created_at, expires_at) VALUES (?, ?, ?, ?, ?) RETURNING id""",
                        Long.class, organizationId, customer, sha256(issued), Timestamp.from(now), Timestamp.from(expires));
                session = new Session(id, organizationId, customer);
            }
            long conversation = db.queryForObject("""
                    INSERT INTO conversations(organization_id, customer_id, subject, automation_mode) VALUES (?, ?, ?, ?) RETURNING id""",
                    Long.class, session.organizationId(), session.customerId(), subject, aiQueue ? "AI_ALLOWED" : "HUMAN_ONLY");
            db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?)",
                    session.organizationId(), conversation, body);
            if (aiQueue) aiJobs.enqueue(session.organizationId(), conversation);
            return new Started(conversation, issued, expires, null);
        });
    }

    /** 이 방문자(같은 고객 행)의 상담인가. */
    boolean owns(Session session, long conversationId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM conversations WHERE organization_id = ? AND id = ? AND customer_id = ?)""",
                Boolean.class, session.organizationId(), conversationId, session.customerId()));
    }

    public Optional<Map<String, Object>> conversation(Session session, long conversationId, Instant now) {
        if (!owns(session, conversationId)) return Optional.empty();
        Map<String, Object> row = db.queryForMap("SELECT id, subject, status, created_at FROM conversations WHERE organization_id = ? AND id = ?",
                session.organizationId(), conversationId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", Long.toString(conversationId));
        out.put("subject", row.get("subject"));
        out.put("status", row.get("status"));
        out.put("createdAt", ((Timestamp) row.get("created_at")).toInstant().toString());
        out.put("messages", db.query("""
                SELECT id, sender_type, body, created_at FROM messages WHERE organization_id = ? AND conversation_id = ? AND NOT is_internal ORDER BY id""",
                (rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", Long.toString(rs.getLong("id")));
                    m.put("from", "CUSTOMER".equals(rs.getString("sender_type")) ? "VISITOR" : "STAFF");
                    m.put("body", rs.getString("body"));
                    m.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
                    return m;
                }, session.organizationId(), conversationId));
        out.put("verifiedOrders", verifiedOrders(session, now));
        out.put("dataKind", "FAKE_ORDER_PROOF");
        return Optional.of(out);
    }

    public boolean reply(Session session, long conversationId, String body) {
        if (!owns(session, conversationId)) return false;
        // 메시지와 분석할 일을 한 트랜잭션에: 메시지만 남고 분석이 빠지는 일이 없게
        transaction.executeWithoutResult(status -> {
            db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?)",
                    session.organizationId(), conversationId, body);
            db.update("UPDATE conversations SET updated_at = now() WHERE organization_id = ? AND id = ?", session.organizationId(), conversationId);
            if (aiQueue) aiJobs.enqueue(session.organizationId(), conversationId);
        });
        return true;
    }

    public record Challenge(Long id, Instant expiresAt, String fakeCode, String failure, Instant retryAt) {}

    /**
     * 주문 확인 도전. 후보(같은 회사·주문번호·주문 고객의 가린 연락처 끝 4자리 일치)가 있으면 그 주문으로, 없으면 주문 없는 도전을 만든다. 응답 모양은 같다.
     * 제한은 세션과 주문번호(해시)마다 센다: 같은 주문번호 60초 안 재요청 거절, 1시간 5회, 최근 15분 안에 폐기된 도전이 있으면 잠금.
     */
    public Challenge challenge(Session session, long conversationId, String orderNumber, String last4, Instant now) {
        return transaction.execute(status -> {
            if (!owns(session, conversationId)) return new Challenge(null, null, null, "NOT_FOUND", null);
            db.queryForList("SELECT id FROM visitor_sessions WHERE id = ? FOR UPDATE", session.id());
            String numberHash = sha256(session.organizationId() + ":" + orderNumber.trim());
            Timestamp locked = db.queryForObject("""
                    SELECT max(closed_at) FROM order_verification_challenges WHERE organization_id = ? AND status = 'FAILED' AND closed_at > ?
                      AND (session_id = ? OR order_number_hash = ?)""", Timestamp.class, session.organizationId(), Timestamp.from(now.minus(LOCK)),
                    session.id(), numberHash);
            if (locked != null) return new Challenge(null, null, null, "LOCKED", locked.toInstant().plus(LOCK));
            Timestamp last = db.queryForObject("""
                    SELECT max(created_at) FROM order_verification_challenges WHERE organization_id = ? AND session_id = ? AND order_number_hash = ?""",
                    Timestamp.class, session.organizationId(), session.id(), numberHash);
            if (last != null && last.toInstant().plus(RESEND_GAP).isAfter(now)) {
                return new Challenge(null, null, null, "RESEND_TOO_SOON", last.toInstant().plus(RESEND_GAP));
            }
            Integer recent = db.queryForObject("""
                    SELECT count(*) FROM order_verification_challenges WHERE organization_id = ? AND created_at > ? AND (session_id = ? OR order_number_hash = ?)""",
                    Integer.class, session.organizationId(), Timestamp.from(now.minus(CHALLENGE_WINDOW)), session.id(), numberHash);
            if (recent != null && recent >= MAX_CHALLENGES_PER_HOUR) return new Challenge(null, null, null, "TOO_MANY_CHALLENGES", null);

            List<Map<String, Object>> candidates = db.queryForList("""
                    SELECT o.id, c.id AS customer_id, c.phone_masked FROM orders o JOIN customers c ON c.id = o.customer_id AND c.organization_id = o.organization_id
                    WHERE o.organization_id = ? AND o.order_number = ?""", session.organizationId(), orderNumber.trim());
            Long orderId = null;
            String contactRef = null;
            for (Map<String, Object> candidate : candidates) {
                String masked = (String) candidate.get("phone_masked");
                String digits = masked == null ? "" : masked.replaceAll("[^0-9]", "");
                if (digits.length() >= 4 && digits.substring(digits.length() - 4).equals(last4)) {
                    orderId = ((Number) candidate.get("id")).longValue();
                    contactRef = "customer:" + candidate.get("customer_id");
                }
            }
            String code = String.format("%08d", RANDOM.nextInt(100_000_000));
            Instant expires = now.plus(CODE_TTL);
            long id = db.queryForObject("""
                    INSERT INTO order_verification_challenges(organization_id, session_id, order_id, order_number_hash, contact_ref, delivery_channel, code_mac,
                        created_at, sent_at, expires_at) VALUES (?, ?, ?, ?, ?, 'FAKE_SMS', 'pending', ?, ?, ?) RETURNING id""", Long.class,
                    session.organizationId(), session.id(), orderId, numberHash, contactRef, Timestamp.from(now), Timestamp.from(now), Timestamp.from(expires));
            db.update("UPDATE order_verification_challenges SET code_mac = ? WHERE id = ?", mac(id + ":" + code), id);
            return new Challenge(id, expires, fakeCodeVisible ? code : null, null, null);
        });
    }

    public record Verified(String failure, Integer remainingAttempts, String token, Map<String, Object> order) {}

    /** 코드 확인. 성공하면 그 주문 하나의 열람 권한을 30분 주고 세션을 새 토큰으로 바꾼다(옛 토큰 폐기). */
    public Verified verify(Session session, long conversationId, long challengeId, String code, Instant now) {
        return transaction.execute(status -> {
            if (!owns(session, conversationId)) return new Verified("NOT_FOUND", null, null, null);
            List<Map<String, Object>> rows = db.queryForList("""
                    SELECT id, order_id, code_mac, status, failed_attempts, expires_at FROM order_verification_challenges
                    WHERE organization_id = ? AND id = ? AND session_id = ? FOR UPDATE""", session.organizationId(), challengeId, session.id());
            if (rows.isEmpty()) return new Verified("NOT_FOUND", null, null, null);
            Map<String, Object> c = rows.get(0);
            if (!"PENDING".equals(c.get("status"))) return new Verified("CHALLENGE_CLOSED", 0, null, null);
            if (!now.isBefore(((Timestamp) c.get("expires_at")).toInstant())) {
                db.update("UPDATE order_verification_challenges SET status = 'EXPIRED', closed_at = ? WHERE id = ?", Timestamp.from(now), challengeId);
                return new Verified("CHALLENGE_EXPIRED", 0, null, null);
            }
            boolean match = code != null && code.matches("\\d{8}")
                    && MessageDigest.isEqual(mac(challengeId + ":" + code).getBytes(StandardCharsets.UTF_8), ((String) c.get("code_mac")).getBytes(StandardCharsets.UTF_8));
            Long orderId = (Long) c.get("order_id");
            if (!match || orderId == null) {
                int failed = ((Number) c.get("failed_attempts")).intValue() + 1;
                if (failed >= MAX_FAILED) {
                    db.update("UPDATE order_verification_challenges SET failed_attempts = ?, status = 'FAILED', closed_at = ? WHERE id = ?", failed,
                            Timestamp.from(now), challengeId);
                    return new Verified("LOCKED", 0, null, null);
                }
                db.update("UPDATE order_verification_challenges SET failed_attempts = ? WHERE id = ?", failed, challengeId);
                return new Verified("CODE_MISMATCH", MAX_FAILED - failed, null, null);
            }
            db.update("UPDATE order_verification_challenges SET status = 'VERIFIED', closed_at = ? WHERE id = ?", Timestamp.from(now), challengeId);
            String token = newToken();
            Instant sessionExpires = now.plus(SESSION_TTL);
            long rotated = db.queryForObject("""
                    INSERT INTO visitor_sessions(organization_id, customer_id, token_hash, created_at, expires_at, previous_session_id)
                    VALUES (?, ?, ?, ?, ?, ?) RETURNING id""", Long.class, session.organizationId(), session.customerId(), sha256(token), Timestamp.from(now),
                    Timestamp.from(sessionExpires), session.id());
            db.update("UPDATE visitor_sessions SET revoked_at = ?, revoke_reason = 'ROTATED_AFTER_PROOF' WHERE id = ?", Timestamp.from(now), session.id());
            db.update("UPDATE customer_order_claims SET session_id = ? WHERE organization_id = ? AND session_id = ? AND revoked_at IS NULL AND expires_at > ?",
                    rotated, session.organizationId(), session.id(), Timestamp.from(now));
            db.update("""
                    INSERT INTO customer_order_claims(organization_id, session_id, order_id, challenge_id, method, issued_at, expires_at)
                    VALUES (?, ?, ?, ?, 'FAKE_OTP', ?, ?)""", session.organizationId(), rotated, orderId, challengeId, Timestamp.from(now),
                    Timestamp.from(now.plus(CLAIM_TTL)));
            Session next = new Session(rotated, session.organizationId(), session.customerId());
            return new Verified(null, null, token, verifiedOrders(next, now).get(0));
        });
    }

    /** 이 세션이 지금 증명해 둔 주문만(만료·폐기 제외). 다른 주문·같은 고객의 다른 주문은 열지 않는다. */
    List<Map<String, Object>> verifiedOrders(Session session, Instant now) {
        return db.query("""
                SELECT o.id, o.order_number, o.status, o.amount, o.ordered_at, cl.method, cl.expires_at FROM customer_order_claims cl
                JOIN orders o ON o.id = cl.order_id AND o.organization_id = cl.organization_id
                WHERE cl.organization_id = ? AND cl.session_id = ? AND cl.revoked_at IS NULL AND cl.expires_at > ? ORDER BY cl.id DESC""", (rs, n) -> {
            Map<String, Object> o = new LinkedHashMap<>();
            long order = rs.getLong("id");
            o.put("orderNumber", rs.getString("order_number"));
            o.put("status", rs.getString("status"));
            o.put("amount", rs.getLong("amount"));
            o.put("orderedAt", rs.getTimestamp("ordered_at") == null ? null : rs.getTimestamp("ordered_at").toInstant().toString());
            o.put("proof", rs.getString("method"));
            o.put("visibleUntil", rs.getTimestamp("expires_at").toInstant().toString());
            o.put("items", db.query("SELECT product_name, quantity FROM order_items WHERE organization_id = ? AND order_id = ? ORDER BY id", (r2, m) -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", r2.getString("product_name"));
                item.put("quantity", r2.getInt("quantity"));
                return item;
            }, session.organizationId(), order));
            return o;
        }, session.organizationId(), session.id(), Timestamp.from(now));
    }
}
