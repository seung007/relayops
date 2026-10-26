package com.relayops.crm.recovery;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 회복 메시지 FAKE 발송(부록 B-8 "회복 메시지 FAKE 발송 첫 구현"). 시간 창을 확인하려고 발송 시각을 인자로 넘겨 직접 부른다.
 * 동의(없음·철회·같은 시각 철회 우선)·주의 표시·10~18시 창·48시간 기한·고정 키·UNKNOWN 재전송 없음·FAILED 같은 키 재시도.
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class RecoveryMessagesTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final LocalDate DAY = LocalDate.of(2026, 10, 20);

    @Autowired JdbcTemplate db;
    @Autowired RecoveryMessages messages;
    long org;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
    }

    static Instant at(int day, int hour, int minute) {
        return DAY.plusDays(day).atTime(hour, minute).atZone(SEOUL).toInstant();
    }

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "msg-" + System.nanoTime());
    }

    long entry(long customer) {
        return db.queryForObject("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, auto_step_status, send_basis_at, send_expires_at, message_status, settings_version_id)
                VALUES (?, ?, ?, ?, 'TREATMENT', '{}', ?, 'READY', ?, ?, 'WAITING_READY', 0) RETURNING id""", Long.class,
                org, customer, DAY, Timestamp.from(at(0, 9, 0)), Timestamp.from(at(7, 9, 0)), Timestamp.from(at(0, 20, 0)),
                Timestamp.from(at(0, 20, 0).plus(Duration.ofHours(48))));
    }

    void consent(long customer, String status, Instant occurred, String id) {
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at,
                    evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', ?, 'FAKE_SHOP', ?, ?, ?, TRUE)""", org, customer, status, id, Timestamp.from(occurred),
                "GRANTED".equals(status) ? "fake-evidence:" + id : null);
    }

    RecoveryMessages.Outcome dispatch(long customer, long entry, Instant now) {
        return messages.dispatch(org, customer, entry, at(0, 20, 0), at(0, 20, 0).plus(Duration.ofHours(48)), SEOUL, now);
    }

    @Test
    void theFirstAllowedTimeRespectsTheTenToEighteenWindow() {
        assertThat(RecoveryMessages.firstAllowed(at(0, 9, 59), SEOUL)).isEqualTo(at(0, 10, 0));
        assertThat(RecoveryMessages.firstAllowed(at(0, 10, 0), SEOUL)).isEqualTo(at(0, 10, 0));
        assertThat(RecoveryMessages.firstAllowed(at(0, 17, 59), SEOUL)).isEqualTo(at(0, 17, 59));
        assertThat(RecoveryMessages.firstAllowed(at(0, 18, 0), SEOUL)).isEqualTo(at(1, 10, 0));
    }

    @Test
    void aReadyMessageWaitsForTheWindowThenSendsOnceWithAFixedKey() {
        long c = customer();
        consent(c, "GRANTED", at(-10, 12, 0), "g-" + c);
        long e = entry(c);
        assertThat(dispatch(c, e, at(0, 20, 30)).status()).as("20:30 준비 → 다음 날 10시로 예약").isEqualTo("SCHEDULED");
        assertThat(db.queryForObject("SELECT scheduled_at FROM crm_message_attempts WHERE entry_id=?", Timestamp.class, e).toInstant())
                .isEqualTo(at(1, 10, 0));
        assertThat(dispatch(c, e, at(1, 10, 5)).status()).isEqualTo("ACCEPTED");
        assertThat(dispatch(c, e, at(1, 11, 0)).status()).as("끝난 단계는 다시 보내지 않음").isEqualTo("ACCEPTED");
        assertThat(db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE entry_id=?", Integer.class, e)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT attempts FROM crm_message_attempts WHERE entry_id=?", Integer.class, e)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT idempotency_key FROM crm_message_attempts WHERE entry_id=?", String.class, e))
                .isEqualTo("recovery:" + e + ":1:FAKE_EMAIL");
        assertThat(db.queryForObject("SELECT rendered_preview FROM crm_message_attempts WHERE entry_id=?", String.class, e))
                .doesNotContain("점수").doesNotContain("VIP");
    }

    @Test
    void missingOrRevokedConsentAndCautionAreSkipped() {
        long unknown = customer();
        assertThat(dispatch(unknown, entry(unknown), at(1, 11, 0))).isEqualTo(new RecoveryMessages.Outcome("SKIPPED", "CONSENT_NOT_GRANTED"));

        long revoked = customer();
        consent(revoked, "GRANTED", at(-1, 12, 0), "g-" + revoked);
        consent(revoked, "REVOKED", at(-1, 12, 0), "r-" + revoked);
        assertThat(messages.consent(org, revoked)).as("같은 시각이면 철회 우선").isEqualTo("REVOKED");
        assertThat(dispatch(revoked, entry(revoked), at(1, 11, 0)).reason()).isEqualTo("CONSENT_NOT_GRANTED");

        long caution = customer();
        consent(caution, "GRANTED", at(-1, 12, 0), "g-" + caution);
        db.update("UPDATE customers SET automation_excluded = TRUE WHERE id = ?", caution);
        assertThat(dispatch(caution, entry(caution), at(1, 11, 0))).isEqualTo(new RecoveryMessages.Outcome("SKIPPED", "CAUTION_FLAG"));
    }

    @Test
    void theFortyEightHourBoundaryExpiresAndUnknownIsNotResent() {
        long late = customer();
        consent(late, "GRANTED", at(-1, 12, 0), "g-" + late);
        // 준비 20:00 + 48시간 = 이틀 뒤 20:00. 이틀 뒤 18:00 이후에는 남은 허용 시각이 기한 뒤라 만료.
        assertThat(dispatch(late, entry(late), at(2, 18, 30))).isEqualTo(new RecoveryMessages.Outcome("EXPIRED", "SEND_WINDOW_PASSED"));

        long unknown = customer();
        consent(unknown, "GRANTED", at(-1, 12, 0), "g-" + unknown);
        db.update("INSERT INTO crm_fake_channel_outcomes(organization_id, customer_id, outcome) VALUES (?, ?, 'UNKNOWN')", org, unknown);
        long e = entry(unknown);
        assertThat(dispatch(unknown, e, at(1, 11, 0)).status()).isEqualTo("UNKNOWN");
        db.update("UPDATE crm_fake_channel_outcomes SET outcome = 'ACCEPTED' WHERE customer_id = ?", unknown);
        assertThat(dispatch(unknown, e, at(1, 12, 0)).status()).as("결과 미상은 다시 보내지 않고 대사").isEqualTo("UNKNOWN");

        long failed = customer();
        consent(failed, "GRANTED", at(-1, 12, 0), "g-" + failed);
        db.update("INSERT INTO crm_fake_channel_outcomes(organization_id, customer_id, outcome) VALUES (?, ?, 'FAILED')", org, failed);
        long f = entry(failed);
        assertThat(dispatch(failed, f, at(1, 11, 0)).status()).isEqualTo("FAILED");
        db.update("UPDATE crm_fake_channel_outcomes SET outcome = 'ACCEPTED' WHERE customer_id = ?", failed);
        assertThat(dispatch(failed, f, at(1, 11, 30)).status()).as("명확한 실패는 같은 키로 다시 시도").isEqualTo("ACCEPTED");
        assertThat(db.queryForObject("SELECT attempts FROM crm_message_attempts WHERE entry_id=?", Integer.class, f)).isEqualTo(2);
    }
}
