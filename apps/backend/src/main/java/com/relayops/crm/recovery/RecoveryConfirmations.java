package com.relayops.crm.recovery;

import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 고객 해결 확인(부록 B-8 "고객 해결 확인·37일 결과 첫 구현"). 토큰은 (진입, 근거 판)마다 1개, DB에는 sha256만 둔다.
 * 처음 판의 토큰은 첫 회복 메시지에, 더해진 판의 토큰은 직원이 요청한 추가 확인 메시지에만 실린다(B-8 "직원 확인 위험 근거와 회복 근거 갱신").
 * GET은 사건을 만들지 않고, 명시 POST만 recovery_confirmation_events에 남긴다. 고객이 보낸 고객 번호·상담 배열로 범위를 바꾸지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RecoveryConfirmations {
    static final Duration TOKEN_LIFETIME = Duration.ofDays(37);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public RecoveryConfirmations(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 그 진입·판에 토큰이 없으면 발급하고 원문을 돌려준다(FAKE 메시지 미리보기에만 넣음). 이미 있으면 빈 값. */
    public Optional<String> issue(long organizationId, long customerId, long entryId, int basisRevision, Instant enteredAt) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        int inserted = db.update("""
                INSERT INTO crm_recovery_tokens(organization_id, customer_id, entry_id, token_sha256, basis_revision, expires_at)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (organization_id, entry_id, basis_revision) DO NOTHING""",
                organizationId, customerId, entryId, sha256(token), basisRevision, Timestamp.from(enteredAt.plus(TOKEN_LIFETIME)));
        return inserted == 1 ? Optional.of(token) : Optional.empty();
    }

    public record Grant(long organizationId, long customerId, long entryId, boolean used, long tokenId) {}

    /** 토큰·진입이 맞고 만료 전이면 권한. 아니면 빈 값(호출 쪽은 정보 없이 404). */
    public Optional<Grant> verify(String token, long entryId, Instant now) {
        if (token == null || token.isBlank()) return Optional.empty();
        return db.query("""
                SELECT id, organization_id, customer_id, entry_id, used_at FROM crm_recovery_tokens
                WHERE token_sha256 = ? AND entry_id = ? AND expires_at > ?""",
                (rs, n) -> new Grant(rs.getLong("organization_id"), rs.getLong("customer_id"), rs.getLong("entry_id"), rs.getTimestamp("used_at") != null,
                        rs.getLong("id")),
                sha256(token), entryId, Timestamp.from(now)).stream().findFirst();
    }

    /** 고객에게 보이는 범위: 상담 수와 시작 날짜, 근거 revision, 확인 상태. 내부 점수·군·메모는 넣지 않는다. */
    public Map<String, Object> view(Grant grant) {
        Map<String, Object> entry = db.queryForMap("SELECT basis_conversation_ids, basis_revision, first_confirmed_at FROM crm_recovery_entries WHERE id = ?",
                grant.entryId());
        List<Long> ids = ids((Array) entry.get("basis_conversation_ids"));
        List<String> dates = db.queryForList("""
                SELECT to_char(created_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD') FROM conversations
                WHERE organization_id = ? AND id = ANY (?) ORDER BY created_at""", String.class, grant.organizationId(), ids.toArray(new Long[0]));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("recoveryId", Long.toString(grant.entryId()));
        view.put("basisRevision", entry.get("basis_revision"));
        view.put("conversationCount", ids.size());
        view.put("conversationDates", dates);
        Object first = entry.get("first_confirmed_at");
        view.put("firstFullConfirmationAt", first == null ? null : ((Timestamp) first).toInstant().toString());
        view.put("currentFullyConfirmed", currentFullyConfirmed(grant.organizationId(), grant.entryId(), (Integer) entry.get("basis_revision")));
        // 앞선 판에서 이미 해결됐다고 확인한 상담 수(기저 상태로만 보여 줌, 새 성과로 다시 세지 않음)
        view.put("alreadyConfirmedCount", alreadyConfirmed(grant.organizationId(), grant.entryId(), ids).size());
        return view;
    }

    /** 앞선 판의 RESOLVED 응답에 들어 있던 상담 중 지금 근거 집합에 있는 것. */
    public List<Long> alreadyConfirmed(long organizationId, long entryId, List<Long> current) {
        return db.queryForList("""
                SELECT DISTINCT c FROM recovery_confirmation_events e, unnest(e.conversation_ids) AS c
                WHERE e.organization_id = ? AND e.entry_id = ? AND e.answer = 'RESOLVED' AND c = ANY (?) ORDER BY c""", Long.class,
                organizationId, entryId, current.toArray(new Long[0]));
    }

    private boolean currentFullyConfirmed(long organizationId, long entryId, int revision) {
        return "RESOLVED".equals(db.queryForList("""
                SELECT answer FROM recovery_confirmation_events WHERE organization_id = ? AND entry_id = ? AND basis_revision = ?
                ORDER BY occurred_at DESC, id DESC LIMIT 1""", String.class, organizationId, entryId, revision).stream().findFirst().orElse(null));
    }

    public enum Failure { STALE_BASIS, IDEMPOTENCY_CONFLICT, TOKEN_USED }

    public record Result(Map<String, Object> view, Failure failure) {}

    public Result confirm(Grant grant, int basisRevision, String answer, String idempotencyKey, Instant now) {
        String requestHash = sha256(basisRevision + "|" + answer);
        return transaction.execute(status -> {
            Map<String, Object> entry = db.queryForMap("""
                    SELECT basis_conversation_ids, basis_revision FROM crm_recovery_entries WHERE organization_id = ? AND id = ? FOR UPDATE""",
                    grant.organizationId(), grant.entryId());
            Optional<String> previous = db.queryForList("""
                    SELECT request_sha256 FROM recovery_confirmation_events WHERE organization_id = ? AND entry_id = ? AND idempotency_key = ?""",
                    String.class, grant.organizationId(), grant.entryId(), idempotencyKey).stream().findFirst();
            if (previous.isPresent()) {
                return previous.get().equals(requestHash) ? new Result(view(grant), null) : new Result(view(grant), Failure.IDEMPOTENCY_CONFLICT);
            }
            Boolean used = db.queryForObject("SELECT used_at IS NOT NULL FROM crm_recovery_tokens WHERE organization_id = ? AND id = ? FOR UPDATE",
                    Boolean.class, grant.organizationId(), grant.tokenId());
            if (Boolean.TRUE.equals(used)) return new Result(view(grant), Failure.TOKEN_USED);
            int current = (Integer) entry.get("basis_revision");
            if (basisRevision != current) return new Result(view(grant), Failure.STALE_BASIS);
            List<Long> conversations = ids((Array) entry.get("basis_conversation_ids"));
            long eventId = db.queryForObject("""
                    INSERT INTO recovery_confirmation_events(organization_id, customer_id, entry_id, basis_revision, conversation_ids, answer,
                        idempotency_key, request_sha256, proof_ref, occurred_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RECOVERY_TOKEN', ?) RETURNING id""", Long.class,
                    grant.organizationId(), grant.customerId(), grant.entryId(), current, conversations.toArray(new Long[0]), answer, idempotencyKey,
                    requestHash, Timestamp.from(now));
            db.update("UPDATE crm_recovery_tokens SET used_at = ? WHERE organization_id = ? AND id = ?", Timestamp.from(now),
                    grant.organizationId(), grant.tokenId());
            if ("RESOLVED".equals(answer)) {
                db.update("""
                        UPDATE crm_recovery_entries SET first_confirmed_at = ?, row_version = row_version + 1, updated_at = now()
                        WHERE id = ? AND first_confirmed_at IS NULL""", Timestamp.from(now), grant.entryId());
            } else {
                // 고객의 명시적 부정 응답 = 관계 위험 근거 가(2부 3장). 근거 상담마다 한 번.
                for (Long conversation : conversations) {
                    db.update("""
                            INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at)
                            VALUES (?, ?, ?, 'CUSTOMER_UNRESOLVED', 'ASSERT', ?, ?)""", grant.organizationId(), grant.customerId(), conversation,
                            "confirmation:" + eventId + ":" + conversation, Timestamp.from(now));
                }
            }
            return new Result(view(grant), null);
        });
    }

    static List<Long> ids(Array array) {
        try {
            return Arrays.stream((Long[]) array.getArray()).toList();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
