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
    /** 같은 고객의 위험 근거 기록·회복 평가를 직렬화하는 잠금 키(RiskEvidenceService도 같은 키를 쓴다). */
    public static final int CUSTOMER_GATE_LOCK = 0x5241_0101;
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
                        String messageStatus, String controlGateStatus, String controlGateReason) {}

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

            // 구간 계산은 최근 365일부터 하되, 이미 있는 마지막 진입이 그보다 이르면 그 진입의 시작일부터 한다.
            // 365일을 넘게 이어진 위험 구간이 날마다 계산 시작일에 잘려 새 구간처럼 보이는 일을 막는다(같은 구간 재진입 없음).
            LocalDate from = today.minusDays(365);
            Optional<Entry> last = latestEntry(organizationId, customerId);
            if (last.isPresent() && last.get().episodeStart().isBefore(from)) from = last.get().episodeStart();
            LocalDate episodeStart = RiskScorer.episodes(evidence, from, today, zone).stream()
                    .filter(e -> e.end() == null).map(RiskModel.Episode::start).findFirst().orElse(null);
            boolean entryCreated = false;
            if (episodeStart != null && findEntry(organizationId, customerId, episodeStart).isEmpty()) {
                createEntry(organizationId, customerId, episodeStart, score.conversations(), now, actorUserId);
                entryCreated = true;
            }
            Entry entry = episodeStart == null ? last.orElse(null)
                    : findEntry(organizationId, customerId, episodeStart).orElseThrow();
            if (entry != null && episodeStart != null && !entryCreated) {
                entry = extendBasis(organizationId, entry, score.conversations(), actorUserId);
            }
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
        db.update("""
                INSERT INTO crm_recovery_basis_revisions(organization_id, entry_id, revision, conversation_ids, added_conversation_ids, reason, created_at)
                VALUES (?, ?, 1, ?, ?, 'ENTRY_CREATED', ?)""", organizationId, id, basis.toArray(new Long[0]), basis.toArray(new Long[0]), Timestamp.from(now));
        audit(organizationId, "RECOVERY_ENTRY", id, "RECOVERY_ENTERED", actorUserId, "위험 구간 " + episodeStart + " 진입, " + group);
    }

    /**
     * 같은 구간에서 점수에 새로 든 상담을 근거 집합에 더하고 판을 올린다(2부 3장 "추가 이력 관리"). 빠진 상담은 지우지 않고(과거 근거는 이력),
     * 진입 시각·배정·대기 기한·발송 기준·확인 시각은 바꾸지 않는다. 판마다 crm_recovery_basis_revisions에 행을 남긴다.
     */
    private Entry extendBasis(long organizationId, Entry entry, List<Long> scored, long actorUserId) {
        List<Long> added = scored.stream().filter(id -> !entry.basisConversationIds().contains(id)).distinct().sorted().toList();
        if (added.isEmpty()) return entry;
        List<Long> next = new ArrayList<>(entry.basisConversationIds());
        next.addAll(added);
        int revision = entry.basisRevision() + 1;
        int updated = db.update("""
                UPDATE crm_recovery_entries SET basis_conversation_ids = ?, basis_revision = ?, row_version = row_version + 1, updated_at = now()
                WHERE id = ? AND basis_revision = ?""", next.toArray(new Long[0]), revision, entry.id(), entry.basisRevision());
        if (updated == 0) return loadEntry(entry.id()); // 고객 잠금 아래라 생기지 않지만, 생겨도 판을 덮지 않는다
        db.update("""
                INSERT INTO crm_recovery_basis_revisions(organization_id, entry_id, revision, conversation_ids, added_conversation_ids, reason)
                VALUES (?, ?, ?, ?, ?, 'NEW_EVIDENCE')""", organizationId, entry.id(), revision, next.toArray(new Long[0]), added.toArray(new Long[0]));
        audit(organizationId, "RECOVERY_ENTRY", entry.id(), "RECOVERY_BASIS_EXTENDED", actorUserId, "근거 판 " + revision + ", 추가 상담 " + added);
        return loadEntry(entry.id());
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
        if ("READY".equals(current.autoStepStatus()) && "CONTROL".equals(current.experimentGroup()) && current.controlGateStatus() == null) {
            controlGate(organizationId, customerId, current, now, zone, actorUserId, created);
        }
        if ("READY".equals(current.autoStepStatus()) && "TREATMENT".equals(current.experimentGroup())
                && OPEN_MESSAGE_STATES.contains(current.messageStatus())) {
            // 발송 직전 경계: 준비 뒤 근거가 더해졌으면 현재 판 전체가 준비됐는지 다시 본다. 아니면 보내지 않고, 발송 기한이 지나면 만료로 넘긴다.
            boolean basisReady = allReady(organizationId, current.basisConversationIds());
            RecoveryMessages.Outcome outcome = basisReady
                    ? messages.dispatch(organizationId, customerId, current.id(), current.sendBasisAt(), current.sendExpiresAt(), zone, now)
                    : messages.holdForBasis(organizationId, customerId, current.id(), current.sendBasisAt(), current.sendExpiresAt(), zone, now);
            if (!outcome.status().equals(current.messageStatus())) {
                db.update("UPDATE crm_recovery_entries SET message_status = ?, row_version = row_version + 1, updated_at = now() WHERE id = ?",
                        outcome.status(), current.id());
                audit(organizationId, "RECOVERY_ENTRY", current.id(), "RECOVERY_MESSAGE_" + outcome.status(), actorUserId,
                        outcome.reason() == null ? "FAKE_EMAIL" : outcome.reason());
            }
            if ("ACCEPTED".equals(outcome.status())) {
                // 고객 확인 토큰(진입의 그때 근거 판마다 1개). 원문은 FAKE 메시지 미리보기에만 남긴다.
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

    /**
     * 대조군의 공통 확인 판정(2부 4장 "필수 작업이 필요한 조건은 양 군에서 동일"). 발송군이 메시지 검사에서 받을 판정을 같은 시점·같은 순서로
     * 한 번 정한다: 첫 허용 시각이 되면 기한 → 근거 준비 → 동의 → 주의 표시. SKIPPED·EXPIRED면 발송군과 같은 확인 작업을 만든다. 메시지는 보내지 않는다.
     */
    private void controlGate(long organizationId, long customerId, Entry entry, Instant now, ZoneId zone, long actorUserId, List<Long> created) {
        if (now.isBefore(RecoveryMessages.firstAllowed(entry.sendBasisAt(), zone))) return;
        boolean expired = !now.isBefore(entry.sendExpiresAt()) || !RecoveryMessages.firstAllowed(now, zone).isBefore(entry.sendExpiresAt());
        String status;
        String reason;
        if (!allReady(organizationId, entry.basisConversationIds())) {
            if (!expired) return; // 발송군도 보내지 않고 기다리는 상태
            status = "EXPIRED";
            reason = "BASIS_NOT_READY";
        } else if (expired) {
            status = "EXPIRED";
            reason = "SEND_WINDOW_PASSED";
        } else if (!"GRANTED".equals(messages.consent(organizationId, customerId))) {
            status = "SKIPPED";
            reason = "CONSENT_NOT_GRANTED";
        } else if (Boolean.TRUE.equals(db.queryForObject("SELECT automation_excluded FROM customers WHERE organization_id = ? AND id = ?",
                Boolean.class, organizationId, customerId))) {
            status = "SKIPPED";
            reason = "CAUTION_FLAG";
        } else {
            status = "PASSED";
            reason = null;
        }
        int updated = db.update("""
                UPDATE crm_recovery_entries SET control_gate_status = ?, control_gate_reason = ?, row_version = row_version + 1, updated_at = now()
                WHERE id = ? AND control_gate_status IS NULL""", status, reason, entry.id());
        if (updated == 0) return;
        audit(organizationId, "RECOVERY_ENTRY", entry.id(), "RECOVERY_CONTROL_GATE_" + status, actorUserId, reason == null ? "대조군, 메시지 생략" : reason);
        if (!"PASSED".equals(status)) {
            tasks.createIfAbsent(organizationId, customerId, entry.id(), "RECOVERY_CHECK", "MESSAGE_" + status, null, null, zone, now, actorUserId)
                    .ifPresent(created::add);
        }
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

    public enum RequestFailure { NOT_FOUND, CONTROL_GROUP, FIRST_MESSAGE_NOT_ACCEPTED, NOTHING_NEW, BASIS_NOT_READY, CONSENT_NOT_GRANTED, CAUTION_FLAG,
        OUTSIDE_SEND_WINDOW, OBSERVATION_CLOSED }

    public record ConfirmationRequest(long entryId, int basisRevision, String messageStatus, RequestFailure failure, Instant nextAllowedAt) {}

    /**
     * 추가된 근거를 확인할 링크를 고객에게 보낸다(직원 요청, 2부 3장 "추가 확인 상태"). 첫 회복 메시지가 접수된 발송군 진입에서, 마지막 토큰 판보다
     * 근거 판이 높을 때만. 현재 판 전체가 처리 준비돼야 하고, 동의·주의 표시·시간 창 검사는 첫 메시지와 같다. 대조군에는 보내지 않는다(메시지만 다른 비교 유지).
     * 같은 판에는 한 번만(고정 키 recovery:{진입}:confirm-r{판}:FAKE_EMAIL). 과거 메시지를 다시 보내지 않고, 실제 채널은 쓰지 않는다(FAKE).
     */
    public ConfirmationRequest requestConfirmation(long organizationId, long entryId, long actorUserId) {
        return transaction.execute(status -> {
            Optional<Entry> found = db.query("SELECT * FROM crm_recovery_entries WHERE organization_id = ? AND id = ?", (rs, n) -> entry(rs),
                    organizationId, entryId).stream().findFirst();
            if (found.isEmpty()) return new ConfirmationRequest(entryId, 0, null, RequestFailure.NOT_FOUND, null);
            long customerId = db.queryForObject("SELECT customer_id FROM crm_recovery_entries WHERE id = ?", Long.class, entryId);
            db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
            Entry entry = loadEntry(entryId);
            Instant now = clock.instant();
            ZoneId zone = states.settings(organizationId).zone();
            if ("CONTROL".equals(entry.experimentGroup())) return refuse(entry, RequestFailure.CONTROL_GROUP, null);
            if (!"ACCEPTED".equals(entry.messageStatus())) return refuse(entry, RequestFailure.FIRST_MESSAGE_NOT_ACCEPTED, null);
            Integer tokenRevision = db.queryForObject("SELECT max(basis_revision) FROM crm_recovery_tokens WHERE organization_id = ? AND entry_id = ?",
                    Integer.class, organizationId, entryId);
            if (tokenRevision != null && tokenRevision >= entry.basisRevision()) return refuse(entry, RequestFailure.NOTHING_NEW, null);
            if (!now.isBefore(entry.enteredAt().plus(RecoveryConfirmations.TOKEN_LIFETIME))) return refuse(entry, RequestFailure.OBSERVATION_CLOSED, null);
            if (!allReady(organizationId, entry.basisConversationIds())) return refuse(entry, RequestFailure.BASIS_NOT_READY, null);
            if (!"GRANTED".equals(messages.consent(organizationId, customerId))) return refuse(entry, RequestFailure.CONSENT_NOT_GRANTED, null);
            if (Boolean.TRUE.equals(db.queryForObject("SELECT automation_excluded FROM customers WHERE organization_id = ? AND id = ?", Boolean.class,
                    organizationId, customerId))) return refuse(entry, RequestFailure.CAUTION_FLAG, null);
            Instant allowed = RecoveryMessages.firstAllowed(now, zone);
            if (allowed.isAfter(now)) return refuse(entry, RequestFailure.OUTSIDE_SEND_WINDOW, allowed);

            String key = "recovery:" + entryId + ":confirm-r" + entry.basisRevision() + ":FAKE_EMAIL";
            String fake = db.queryForList("SELECT outcome FROM crm_fake_channel_outcomes WHERE organization_id = ? AND customer_id = ?", String.class,
                    organizationId, customerId).stream().findFirst().orElse("ACCEPTED");
            List<Long> inserted = db.queryForList("""
                    INSERT INTO crm_message_attempts(organization_id, customer_id, entry_id, step, channel, idempotency_key, template_key, status, reason,
                        scheduled_at, attempted_at, expires_at, attempts, rendered_preview, purpose)
                    VALUES (?, ?, ?, ?, 'FAKE_EMAIL', ?, ?, ?, ?, ?, ?, ?, 1, ?, 'RECOVERY')
                    ON CONFLICT (organization_id, idempotency_key) DO NOTHING RETURNING id""", Long.class,
                    organizationId, customerId, entryId, entry.basisRevision(), key, RecoveryMessages.ADDITIONAL_TEMPLATE, fake,
                    "FAILED".equals(fake) ? "FAKE_CHANNEL_FAILED" : null, Timestamp.from(now), Timestamp.from(now),
                    Timestamp.from(entry.enteredAt().plus(RecoveryConfirmations.TOKEN_LIFETIME)), RecoveryMessages.ADDITIONAL_PREVIEW);
            if (inserted.isEmpty()) {
                String existing = db.queryForObject("SELECT status FROM crm_message_attempts WHERE organization_id = ? AND idempotency_key = ?",
                        String.class, organizationId, key);
                return new ConfirmationRequest(entryId, entry.basisRevision(), existing, null, null);
            }
            audit(organizationId, "RECOVERY_ENTRY", entryId, "RECOVERY_ADDITIONAL_CONFIRMATION_" + fake, actorUserId, "근거 판 " + entry.basisRevision());
            if ("ACCEPTED".equals(fake)) {
                confirmations.issue(organizationId, customerId, entryId, entry.basisRevision(), entry.enteredAt()).ifPresent(token ->
                        db.update("UPDATE crm_message_attempts SET rendered_preview = rendered_preview || ? WHERE id = ?",
                                " 확인하기: /recoveries/" + entryId + "#token=" + token, inserted.get(0)));
            }
            return new ConfirmationRequest(entryId, entry.basisRevision(), fake, null, null);
        });
    }

    private static ConfirmationRequest refuse(Entry entry, RequestFailure failure, Instant nextAllowedAt) {
        return new ConfirmationRequest(entry.id(), entry.basisRevision(), entry.messageStatus(), failure, nextAllowedAt);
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
                rs.getString("message_status"), rs.getString("control_gate_status"), rs.getString("control_gate_reason"));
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
