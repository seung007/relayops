package com.relayops.crm.recovery;

import com.relayops.crm.risk.CustomerRiskService;
import com.relayops.crm.risk.RiskModel;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.risk.RiskModel.Score;
import com.relayops.crm.risk.RiskScorer;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 회복 진입·처리 준비·미해결 기한·확인 작업(설계서 2부 4장, 부록 B-8 "회복 진입·확인 작업 첫 구현").
 * 같은 고객을 다시 평가해도 결과가 같다. 진입은 구간당 1개, 작업은 진입·원천 참조마다 1개(유일 제약). 고객 게이트 잠금으로 같은 고객 평가를 직렬화한다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RecoveryService {
    private static final int CUSTOMER_GATE_LOCK = 0x5241_0101;
    private static final Duration SEND_WINDOW = Duration.ofHours(48);
    /** 아직 끝나지 않은 메시지 상태. CHANNEL_NOT_ENABLED는 FAKE 채널 조각 전에 만든 진입의 값이다. */
    private static final java.util.Set<String> OPEN_MESSAGE_STATES = java.util.Set.of("WAITING_READY", "CHANNEL_NOT_ENABLED", "SCHEDULED", "FAILED");

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final CustomerRiskService risks;
    private final TaskService tasks;
    private final RecoveryMessages messages;
    private final RecoveryConfirmations confirmations;
    private final Clock clock;

    public RecoveryService(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, CustomerRiskService risks,
                           TaskService tasks, RecoveryMessages messages, RecoveryConfirmations confirmations, ObjectProvider<Clock> clock) {
        this.db = db;
        this.transaction = transaction;
        this.states = states;
        this.risks = risks;
        this.tasks = tasks;
        this.messages = messages;
        this.confirmations = confirmations;
        this.clock = clock.getIfAvailable(Clock::systemUTC); // 합성 시험만 고정 시계를 넣는다
    }

    public record Entry(long id, LocalDate episodeStart, Instant enteredAt, String experimentGroup, List<Long> basisConversationIds,
                        int basisRevision, Instant waitUntil, String autoStepStatus, Instant sendBasisAt, Instant sendExpiresAt,
                        String messageStatus) {}

    public record Evaluation(int score, LocalDate episodeStart, Entry entry, boolean entryCreated, List<Long> createdTaskIds) {}

    public Evaluation evaluate(long organizationId, long customerId, long actorUserId) {
        return transaction.execute(status -> {
            db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
            Instant now = clock.instant();
            CustomerStateService.CompanySettings company = states.settings(organizationId);
            ZoneId zone = company.zone();
            LocalDate today = LocalDate.ofInstant(now, zone);
            List<Evidence> evidence = risks.evidence(organizationId, customerId);
            Score score = RiskScorer.score(evidence, today, zone);
            List<Long> created = new ArrayList<>();

            for (Evidence severe : score.severeReview()) {
                tasks.createIfAbsent(organizationId, customerId, null, "SEVERE_REVIEW", "CONFIRMED_HIGH_VOC", severe.sourceRef(), "MANAGER",
                        zone, now, actorUserId).ifPresent(created::add);
            }

            LocalDate episodeStart = RiskScorer.episodes(evidence, today.minusDays(365), today, zone).stream()
                    .filter(e -> e.end() == null).map(RiskModel.Episode::start).findFirst().orElse(null);
            boolean entryCreated = false;
            if (episodeStart != null && findEntry(organizationId, customerId, episodeStart).isEmpty()) {
                createEntry(organizationId, customerId, episodeStart, score.conversations(), now, actorUserId);
                entryCreated = true;
            }
            Entry entry = episodeStart == null ? latestEntry(organizationId, customerId).orElse(null)
                    : findEntry(organizationId, customerId, episodeStart).orElseThrow();
            if (entry != null) {
                entry = advance(organizationId, customerId, entry, now, zone, actorUserId, created);
            }
            return new Evaluation(score.score(), episodeStart, entry, entryCreated, created);
        });
    }

    private void createEntry(long organizationId, long customerId, LocalDate episodeStart, List<Long> basis, Instant now, long actorUserId) {
        Map<String, Object> settings = db.queryForList("""
                SELECT version, recovery_wait_days, recovery_control_percent FROM organization_settings WHERE organization_id = ?""", organizationId)
                .stream().findFirst().orElse(Map.of("version", 0L, "recovery_wait_days", 7, "recovery_control_percent", 10));
        int waitDays = ((Number) settings.get("recovery_wait_days")).intValue();
        int controlPercent = ((Number) settings.get("recovery_control_percent")).intValue();
        String group = bucket(organizationId, customerId, episodeStart) < controlPercent ? "CONTROL" : "TREATMENT";
        long id = db.queryForObject("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, message_status, settings_version_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                organizationId, customerId, episodeStart, Timestamp.from(now), group, basis.toArray(new Long[0]),
                Timestamp.from(now.plus(Duration.ofDays(waitDays))), "CONTROL".equals(group) ? "NOT_APPLICABLE_CONTROL" : "WAITING_READY",
                ((Number) settings.get("version")).longValue());
        audit(organizationId, "RECOVERY_ENTRY", id, "RECOVERY_ENTERED", actorUserId, "위험 구간 " + episodeStart + " 진입, " + group);
    }

    /** 실험 배정: sha256(회사:고객:구간 시작일)의 앞 8바이트를 0~99로. 진입 때 한 번 고정한다. */
    static int bucket(long organizationId, long customerId, LocalDate episodeStart) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((organizationId + ":" + customerId + ":" + episodeStart).getBytes(StandardCharsets.UTF_8));
            return (int) Long.remainderUnsigned(ByteBuffer.wrap(digest, 0, 8).getLong(), 100);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Entry advance(long organizationId, long customerId, Entry entry, Instant now, ZoneId zone, long actorUserId, List<Long> created) {
        if ("WAITING".equals(entry.autoStepStatus())) waitOrExpire(organizationId, customerId, entry, now, zone, actorUserId, created);
        Entry current = loadEntry(entry.id());
        if ("READY".equals(current.autoStepStatus()) && "TREATMENT".equals(current.experimentGroup())
                && OPEN_MESSAGE_STATES.contains(current.messageStatus())) {
            RecoveryMessages.Outcome outcome = messages.dispatch(organizationId, customerId, current.id(), current.sendBasisAt(),
                    current.sendExpiresAt(), zone, now);
            if (!outcome.status().equals(current.messageStatus())) {
                db.update("UPDATE crm_recovery_entries SET message_status = ?, row_version = row_version + 1, updated_at = now() WHERE id = ?",
                        outcome.status(), current.id());
                audit(organizationId, "RECOVERY_ENTRY", current.id(), "RECOVERY_MESSAGE_" + outcome.status(), actorUserId,
                        outcome.reason() == null ? "FAKE_EMAIL" : outcome.reason());
            }
            if ("ACCEPTED".equals(outcome.status())) {
                // 고객 확인 토큰(진입마다 1개). 원문은 FAKE 메시지 미리보기에만 남긴다.
                // 토큰은 주소의 # 뒤에만 둔다(서버 기록·Referer로 가지 않음). FAKE 발송 본문이 고객에게 가는 유일한 사본이다.
                confirmations.issue(organizationId, customerId, current.id(), current.basisRevision(), current.enteredAt()).ifPresent(token ->
                        db.update("""
                                UPDATE crm_message_attempts SET rendered_preview = rendered_preview || ? WHERE organization_id = ? AND entry_id = ? AND step = 1""",
                                " 확인하기: /recoveries/" + current.id() + "#token=" + token, organizationId, current.id()));
            }
            if ("SKIPPED".equals(outcome.status()) || "EXPIRED".equals(outcome.status())) {
                tasks.createIfAbsent(organizationId, customerId, current.id(), "RECOVERY_CHECK", "MESSAGE_" + outcome.status(), null, null, zone,
                        now, actorUserId).ifPresent(created::add);
            }
        }
        return loadEntry(entry.id());
    }

    private void waitOrExpire(long organizationId, long customerId, Entry entry, Instant now, ZoneId zone, long actorUserId, List<Long> created) {
        if (allReady(organizationId, entry.basisConversationIds())) {
            db.update("""
                    UPDATE crm_recovery_entries SET auto_step_status = 'READY', send_basis_at = ?, send_expires_at = ?,
                        row_version = row_version + 1, updated_at = now() WHERE id = ? AND auto_step_status = 'WAITING'""",
                    Timestamp.from(now), Timestamp.from(now.plus(SEND_WINDOW)), entry.id());
            audit(organizationId, "RECOVERY_ENTRY", entry.id(), "RECOVERY_READY", actorUserId, "근거 상담 모두 처리 준비");
        } else if (!now.isBefore(entry.waitUntil())) {
            db.update("""
                    UPDATE crm_recovery_entries SET auto_step_status = 'EXPIRED', row_version = row_version + 1, updated_at = now()
                    WHERE id = ? AND auto_step_status = 'WAITING'""", entry.id());
            audit(organizationId, "RECOVERY_ENTRY", entry.id(), "RECOVERY_WAIT_EXPIRED", actorUserId, "대기 기한까지 처리 준비 안 됨");
            tasks.createIfAbsent(organizationId, customerId, entry.id(), "RECOVERY_CHECK", "NOT_READY_BY_WAIT_DEADLINE", null, null, zone, now,
                    actorUserId).ifPresent(created::add);
        }
    }

    /** RESOLVED, 또는 CLOSED이고 확인·가정 종료면 준비. 그 밖의 종료는 그 상담을 가리키는 후속 상담이 같은 조건이어야 준비. */
    private boolean allReady(long organizationId, List<Long> conversationIds) {
        if (conversationIds.isEmpty()) return false;
        Integer notReady = db.queryForObject("""
                SELECT count(*) FROM unnest(?::bigint[]) AS basis(id)
                WHERE NOT EXISTS (
                    SELECT 1 FROM conversations c
                    WHERE c.organization_id = ? AND (c.id = basis.id OR c.related_conversation_id = basis.id)
                      AND (c.status = 'RESOLVED' OR (c.status = 'CLOSED' AND c.resolution_outcome IN ('CONFIRMED_RESOLVED', 'ASSUMED_RESOLVED'))))""",
                Integer.class, conversationIds.toArray(new Long[0]), organizationId);
        return notReady != null && notReady == 0;
    }

    private Optional<Entry> findEntry(long organizationId, long customerId, LocalDate episodeStart) {
        return db.query("SELECT * FROM crm_recovery_entries WHERE organization_id = ? AND customer_id = ? AND episode_start = ?",
                (rs, n) -> entry(rs), organizationId, customerId, episodeStart).stream().findFirst();
    }

    private Optional<Entry> latestEntry(long organizationId, long customerId) {
        return db.query("SELECT * FROM crm_recovery_entries WHERE organization_id = ? AND customer_id = ? ORDER BY episode_start DESC LIMIT 1",
                (rs, n) -> entry(rs), organizationId, customerId).stream().findFirst();
    }

    private Entry loadEntry(long id) {
        return db.queryForObject("SELECT * FROM crm_recovery_entries WHERE id = ?", (rs, n) -> entry(rs), id);
    }

    private static Entry entry(java.sql.ResultSet rs) throws java.sql.SQLException {
        Array basis = rs.getArray("basis_conversation_ids");
        List<Long> ids = Arrays.stream((Long[]) basis.getArray()).toList();
        return new Entry(rs.getLong("id"), rs.getObject("episode_start", LocalDate.class), rs.getTimestamp("entered_at").toInstant(),
                rs.getString("experiment_group"), ids, rs.getInt("basis_revision"), rs.getTimestamp("wait_until").toInstant(),
                rs.getString("auto_step_status"), instant(rs.getTimestamp("send_basis_at")), instant(rs.getTimestamp("send_expires_at")),
                rs.getString("message_status"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private void audit(long organizationId, String aggregate, long id, String event, long actorUserId, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", organizationId, aggregate, id, event, actorUserId == 0 ? "SYSTEM" : "USER",
                actorUserId == 0 ? null : actorUserId, reason); // 0 = 예약 실행(SYSTEM)
    }
}
