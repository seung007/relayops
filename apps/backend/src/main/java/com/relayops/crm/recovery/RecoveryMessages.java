package com.relayops.crm.recovery;

import com.relayops.crm.caution.CustomerCaution;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * 회복 메시지 FAKE 발송(부록 B-8 "회복 메시지 FAKE 발송 첫 구현", B-5 공통 검사). 실제 채널·대행사를 부르지 않는다.
 * 검사 순서: 동의 → 주의 표시 → 시간 창(10:00 이상 18:00 미만) → 기한. 같은 단계는 고정 키 하나로만 시도한다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RecoveryMessages {
    static final String TEMPLATE = "RECOVERY_APOLOGY_V1";
    static final String PREVIEW = "불편을 드려 죄송합니다. 문의하신 내용이 잘 해결되었는지 확인 부탁드립니다.";
    static final String ADDITIONAL_TEMPLATE = "RECOVERY_ADDITIONAL_CONFIRM_V1";
    static final String ADDITIONAL_PREVIEW = "지난번 안내 뒤 새로 문의하신 내용이 있어 다시 여쭤봅니다. 모두 해결되었는지 확인 부탁드립니다.";
    static final LocalTime WINDOW_START = LocalTime.of(10, 0);
    static final LocalTime WINDOW_END = LocalTime.of(18, 0);

    private final JdbcTemplate db;

    public RecoveryMessages(JdbcTemplate db) {
        this.db = db;
    }

    /** 현재 동의: 원천 발생 시각이 가장 늦은 사건, 같은 시각이면 철회 우선, 사건 없으면 UNKNOWN. */
    public String consent(long organizationId, long customerId) {
        return db.queryForList("""
                SELECT status FROM crm_consent_events WHERE organization_id = ? AND customer_id = ? AND channel = 'EMAIL' AND purpose = 'ADVERTISING'
                ORDER BY source_occurred_at DESC, (status = 'REVOKED') DESC, id DESC LIMIT 1""", String.class, organizationId, customerId)
                .stream().findFirst().orElse("UNKNOWN");
    }

    /** 보낼 수 있는 첫 시각: 기준 시각이 창 안이면 그대로, 18시 이후면 다음 날 10시, 10시 전이면 그날 10시. */
    public static Instant firstAllowed(Instant basis, ZoneId zone) {
        ZonedDateTime local = basis.atZone(zone);
        LocalTime time = local.toLocalTime();
        if (!time.isBefore(WINDOW_START) && time.isBefore(WINDOW_END)) return basis;
        LocalDate day = time.isBefore(WINDOW_START) ? local.toLocalDate() : local.toLocalDate().plusDays(1);
        return day.atTime(WINDOW_START).atZone(zone).toInstant();
    }

    public record Outcome(String status, String reason) {}

    /** 처리 준비된 발송군 진입의 메시지를 진행한다. 끝난 상태(ACCEPTED·SKIPPED·EXPIRED·UNKNOWN)면 그대로 돌려준다. */
    public Outcome dispatch(long organizationId, long customerId, long entryId, Instant sendBasisAt, Instant sendExpiresAt, ZoneId zone, Instant now) {
        String key = "recovery:" + entryId + ":1:FAKE_EMAIL";
        Instant scheduled = firstAllowed(sendBasisAt.isAfter(now) ? sendBasisAt : now, zone);
        db.update("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, entry_id, step, channel, idempotency_key, template_key, status,
                    scheduled_at, expires_at)
                VALUES (?, ?, ?, 1, 'FAKE_EMAIL', ?, ?, 'SCHEDULED', ?, ?) ON CONFLICT (organization_id, idempotency_key) DO NOTHING""",
                organizationId, customerId, entryId, key, TEMPLATE, Timestamp.from(firstAllowed(sendBasisAt, zone)), Timestamp.from(sendExpiresAt));
        Optional<Outcome> current = db.query("""
                SELECT status, reason FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ? FOR UPDATE""",
                (rs, n) -> new Outcome(rs.getString("status"), rs.getString("reason")), organizationId, key).stream().findFirst();
        Outcome attempt = current.orElseThrow();
        if (!"SCHEDULED".equals(attempt.status()) && !"FAILED".equals(attempt.status())) return attempt;

        if (!now.isBefore(sendExpiresAt) || !firstAllowed(now, zone).isBefore(sendExpiresAt)) {
            return finish(organizationId, key, "EXPIRED", "SEND_WINDOW_PASSED", now);
        }
        if (!"GRANTED".equals(consent(organizationId, customerId))) return finish(organizationId, key, "SKIPPED", "CONSENT_NOT_GRANTED", now);
        Boolean caution = db.queryForObject(CustomerCaution.AUTOMATION_EXCLUDED_SQL, Boolean.class,
                organizationId, customerId);
        if (Boolean.TRUE.equals(caution)) return finish(organizationId, key, "SKIPPED", "CAUTION_FLAG", now);
        if (now.isBefore(firstAllowed(now, zone)) || now.isBefore(scheduled)) {
            db.update("UPDATE crm_message_attempts SET scheduled_at = ?, row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?",
                    Timestamp.from(scheduled), organizationId, key);
            return new Outcome("SCHEDULED", null);
        }
        String fake = db.queryForList("SELECT outcome FROM crm_fake_channel_outcomes WHERE organization_id = ? AND customer_id = ?", String.class,
                organizationId, customerId).stream().findFirst().orElse("ACCEPTED");
        db.update("""
                UPDATE crm_message_attempts SET status = ?, reason = ?, attempted_at = ?, attempts = attempts + 1, rendered_preview = ?,
                    row_version = row_version + 1, updated_at = now() WHERE organization_id = ? AND idempotency_key = ?""",
                fake, "FAILED".equals(fake) ? "FAKE_CHANNEL_FAILED" : null, Timestamp.from(now), PREVIEW, organizationId, key);
        return new Outcome(fake, "FAILED".equals(fake) ? "FAKE_CHANNEL_FAILED" : null);
    }

    /**
     * 준비 뒤 더해진 근거가 아직 처리 준비 전일 때: 보내지 않고 같은 시도 키를 유지한다. 발송 기한이 지나면 EXPIRED(BASIS_NOT_READY).
     * 이미 끝난 시도(ACCEPTED·UNKNOWN 등)는 그대로 돌려준다 — 접수된 메시지를 근거 변경 때문에 되돌리거나 다시 보내지 않는다.
     */
    public Outcome holdForBasis(long organizationId, long customerId, long entryId, Instant sendBasisAt, Instant sendExpiresAt, ZoneId zone, Instant now) {
        String key = "recovery:" + entryId + ":1:FAKE_EMAIL";
        db.update("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, entry_id, step, channel, idempotency_key, template_key, status,
                    scheduled_at, expires_at)
                VALUES (?, ?, ?, 1, 'FAKE_EMAIL', ?, ?, 'SCHEDULED', ?, ?) ON CONFLICT (organization_id, idempotency_key) DO NOTHING""",
                organizationId, customerId, entryId, key, TEMPLATE, Timestamp.from(firstAllowed(sendBasisAt, zone)), Timestamp.from(sendExpiresAt));
        Outcome attempt = db.query("""
                SELECT status, reason FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ? FOR UPDATE""",
                (rs, n) -> new Outcome(rs.getString("status"), rs.getString("reason")), organizationId, key).stream().findFirst().orElseThrow();
        if (!"SCHEDULED".equals(attempt.status()) && !"FAILED".equals(attempt.status())) return attempt;
        if (!now.isBefore(sendExpiresAt) || !firstAllowed(now, zone).isBefore(sendExpiresAt)) {
            return finish(organizationId, key, "EXPIRED", "BASIS_NOT_READY", now);
        }
        return attempt; // 기다림: 시도 상태를 바꾸지 않는다
    }

    private Outcome finish(long organizationId, String key, String status, String reason, Instant now) {
        db.update("UPDATE crm_message_attempts SET status = ?, reason = ?, row_version = row_version + 1, updated_at = ? WHERE organization_id = ? AND idempotency_key = ?",
                status, reason, Timestamp.from(now), organizationId, key);
        return new Outcome(status, reason);
    }
}
