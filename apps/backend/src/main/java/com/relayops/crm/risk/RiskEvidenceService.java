package com.relayops.crm.risk;

import com.relayops.crm.recovery.RecoveryService;
import com.relayops.crm.recovery.TaskService;
import com.relayops.crm.risk.RiskModel.Condition;
import com.relayops.crm.risk.RiskModel.Evidence;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.voc.VocService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 직원이 확인한 관계 위험 근거(설계서 2부 3장 조건 나·마, 부록 B-8 "직원 확인 위험 근거와 회복 근거 갱신 첫 구현").
 * 직원 확인 업무와 위험 근거 사건 기록을 한 트랜잭션에서 하고, 고객 잠금으로 같은 고객의 회복 평가와 줄 세운다.
 * 원천 참조마다 마지막 사건이 유효 판이다. 같은 내용을 다시 확인하면 새 사건을 만들지 않는다. 모델 판단만으로는 기록하지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class RiskEvidenceService {
    static final Duration REINQUIRY_WINDOW = Duration.ofDays(7);
    static final Set<String> SEVERE = Set.of("HIGH", "CRITICAL");

    public enum Failure {
        NOT_FOUND, NOT_SAME_CUSTOMER, PREVIOUS_NOT_CLOSED, OUTSIDE_REINQUIRY_WINDOW, OPINION_DISMISSED, OPINION_NOT_IN_CONVERSATION,
        INVALID_SEVERITY, EVIDENCE_NOT_FOUND, ALREADY_CANCELLED
    }

    /** 기록 결과. created=false면 같은 내용이 이미 유효해 새 사건을 만들지 않은 것. */
    public record Recorded(long customerId, long conversationId, String condition, String sourceRef, String action, Instant experiencedAt,
                           boolean created, Long severeReviewTaskId, Failure failure) {
        static Recorded fail(Failure failure) {
            return new Recorded(0, 0, null, null, null, null, false, null, failure);
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CustomerStateService states;
    private final CustomerRiskService risks;
    private final TaskService tasks;
    private final Clock clock;

    public RiskEvidenceService(JdbcTemplate db, TransactionTemplate transaction, CustomerStateService states, CustomerRiskService risks,
                               TaskService tasks, ObjectProvider<Clock> clock) {
        this.db = db;
        this.transaction = transaction;
        this.states = states;
        this.risks = risks;
        this.tasks = tasks;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * 조건 나: 이전 상담 종료 시각 이상, 종료 + 7×24시간 이하에 시작한 같은 고객의 새 문의를 직원이 "같은 문제"로 확인.
     * 점수는 이전 상담에, 경험 시각은 새 문의 시작 시각. AGENT는 두 상담 중 하나의 담당자일 때만(호출 쪽이 보장).
     */
    public Recorded confirmReinquiry(long organizationId, long previousId, long newId, String reason, long userId) {
        Map<String, Object> previous = conversation(organizationId, previousId);
        Map<String, Object> next = conversation(organizationId, newId);
        if (previous == null || next == null || previousId == newId) return Recorded.fail(Failure.NOT_FOUND);
        long customerId = ((Number) previous.get("customer_id")).longValue();
        if (customerId != ((Number) next.get("customer_id")).longValue()) return Recorded.fail(Failure.NOT_SAME_CUSTOMER);
        return transaction.execute(status -> {
            lockCustomer(customerId);
            Timestamp closedAt = db.queryForObject("""
                    SELECT max(created_at) FROM conversation_status_history WHERE organization_id = ? AND conversation_id = ? AND to_status = 'CLOSED'""",
                    Timestamp.class, organizationId, previousId);
            if (closedAt == null || !"CLOSED".equals(previous.get("status"))) return Recorded.fail(Failure.PREVIOUS_NOT_CLOSED);
            Instant started = ((Timestamp) next.get("created_at")).toInstant();
            Instant closed = closedAt.toInstant();
            if (started.isBefore(closed) || started.isAfter(closed.plus(REINQUIRY_WINDOW))) return Recorded.fail(Failure.OUTSIDE_REINQUIRY_WINDOW);
            String sourceRef = "reinquiry:" + previousId + ":" + newId;
            return assertEvidence(organizationId, customerId, previousId, Condition.SAME_ISSUE_REINQUIRY, sourceRef, started, null,
                    "new-conversation:" + newId, reason, userId);
        });
    }

    /**
     * 조건 마: 상담에 속한 고객 의견 한 조각의 심각도를 직원이 HIGH 이상으로 확인. 모델이 이미 HIGH라고 낸 값을 그대로 확인해도 된다.
     * 경험 시각은 원래 의견 발생 시각(직원 확인 시각 아님). 점수와 별도로 즉시 검토 작업(팀장)을 같은 트랜잭션에서 만든다.
     */
    public Recorded confirmSevereOpinion(long organizationId, long observationId, String severity, String reason, long userId) {
        if (severity == null || !SEVERE.contains(severity)) return Recorded.fail(Failure.INVALID_SEVERITY);
        List<Map<String, Object>> rows = db.queryForList("SELECT v.* FROM (" + VocService.CURRENT_VALUES + " WHERE o.organization_id=? AND o.id=?) v",
                organizationId, observationId);
        if (rows.isEmpty()) return Recorded.fail(Failure.NOT_FOUND);
        Map<String, Object> opinion = rows.get(0);
        if (Boolean.TRUE.equals(opinion.get("dismissed"))) return Recorded.fail(Failure.OPINION_DISMISSED);
        if (opinion.get("conversation_id") == null) return Recorded.fail(Failure.OPINION_NOT_IN_CONVERSATION);
        long conversationId = ((Number) opinion.get("conversation_id")).longValue();
        Map<String, Object> conversation = conversation(organizationId, conversationId);
        if (conversation == null) return Recorded.fail(Failure.NOT_FOUND);
        long customerId = ((Number) conversation.get("customer_id")).longValue();
        Instant occurredAt = ((Timestamp) opinion.get("occurred_at")).toInstant();
        String sourceRevision = "observation:" + observationId + ":severity:" + opinion.get("severity") + ":ai:" + opinion.get("ai_severity");
        return transaction.execute(status -> {
            lockCustomer(customerId);
            Recorded recorded = assertEvidence(organizationId, customerId, conversationId, Condition.CONFIRMED_HIGH_VOC, "voc-observation:" + observationId,
                    occurredAt, severity, sourceRevision, reason, userId);
            ZoneId zone = states.settings(organizationId).zone();
            Instant now = clock.instant();
            // 회복 평가와 같은 판정으로(최근 90일 창 안의 확인된 심각 의견만) 즉시 검토 작업을 만든다. 같은 원천에는 작업 하나.
            boolean inWindow = RiskScorer.score(risks.evidence(organizationId, customerId), LocalDate.ofInstant(now, zone), zone).severeReview().stream()
                    .anyMatch(e -> e.sourceRef().equals(recorded.sourceRef()));
            Long task = null;
            if (inWindow) {
                task = tasks.createIfAbsent(organizationId, customerId, null, "SEVERE_REVIEW", "CONFIRMED_HIGH_VOC", recorded.sourceRef(), "MANAGER",
                        zone, now, userId).orElseGet(() -> db.queryForObject("""
                        SELECT id FROM crm_tasks WHERE organization_id = ? AND kind = 'SEVERE_REVIEW' AND source_ref = ?""", Long.class,
                        organizationId, recorded.sourceRef()));
            }
            return new Recorded(recorded.customerId(), recorded.conversationId(), recorded.condition(), recorded.sourceRef(), recorded.action(),
                    recorded.experiencedAt(), recorded.created(), task, null);
        });
    }

    /**
     * 오류로 확인된 근거 하나를 취소(CANCEL). 나중에 해결됐다는 이유로 쓰지 않는다(2부 3장). 같은 상담의 다른 유효 근거는 그대로라 그 상담의 1점은 남을 수 있다.
     * 파생 근거(다·라)도 같은 원천 참조로 취소할 수 있다.
     */
    public Recorded cancel(long organizationId, long customerId, String condition, String sourceRef, String reason, long userId) {
        Condition parsed;
        try {
            parsed = Condition.valueOf(condition);
        } catch (IllegalArgumentException | NullPointerException e) {
            return Recorded.fail(Failure.EVIDENCE_NOT_FOUND);
        }
        return transaction.execute(status -> {
            lockCustomer(customerId);
            Optional<Evidence> found = risks.evidence(organizationId, customerId).stream()
                    .filter(e -> e.condition() == parsed && e.sourceRef().equals(sourceRef)).findFirst();
            if (found.isEmpty()) return Recorded.fail(Failure.EVIDENCE_NOT_FOUND);
            if (found.get().cancelled()) return Recorded.fail(Failure.ALREADY_CANCELLED);
            Instant now = clock.instant();
            db.update("""
                    INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, confirmed_by,
                        confirmed_at, reason, source_revision)
                    VALUES (?, ?, ?, ?, 'CANCEL', ?, ?, ?, ?, 'cancel')""", organizationId, customerId, found.get().conversationId(), parsed.name(),
                    sourceRef, userId, Timestamp.from(now), reason);
            audit(organizationId, found.get().conversationId(), "RISK_EVIDENCE_CANCELLED", userId, parsed.name() + " " + sourceRef + " · " + reason);
            return new Recorded(customerId, found.get().conversationId(), parsed.name(), sourceRef, "CANCEL", found.get().experiencedAt(), true, null, null);
        });
    }

    private Recorded assertEvidence(long organizationId, long customerId, long conversationId, Condition condition, String sourceRef, Instant experiencedAt,
                                    String severity, String sourceRevision, String reason, long userId) {
        Map<String, Object> latest = db.queryForList("""
                SELECT action, severity FROM crm_risk_evidence_events WHERE organization_id = ? AND condition = ? AND source_ref = ?
                ORDER BY id DESC LIMIT 1""", organizationId, condition.name(), sourceRef).stream().findFirst().orElse(null);
        boolean same = latest != null && "ASSERT".equals(latest.get("action")) && java.util.Objects.equals(latest.get("severity"), severity);
        if (!same) {
            Instant now = clock.instant();
            db.update("""
                    INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at, severity,
                        confirmed_by, confirmed_at, reason, source_revision)
                    VALUES (?, ?, ?, ?, 'ASSERT', ?, ?, ?, ?, ?, ?, ?)""", organizationId, customerId, conversationId, condition.name(), sourceRef,
                    Timestamp.from(experiencedAt), severity, userId, Timestamp.from(now), reason, sourceRevision);
            audit(organizationId, conversationId, "RISK_EVIDENCE_CONFIRMED", userId, condition.name() + " " + sourceRef
                    + (reason == null || reason.isBlank() ? "" : " · " + reason));
        }
        return new Recorded(customerId, conversationId, condition.name(), sourceRef, "ASSERT", experiencedAt, !same, null, null);
    }

    private Map<String, Object> conversation(long organizationId, long id) {
        return db.queryForList("SELECT id, customer_id, status, created_at, assigned_user_id FROM conversations WHERE organization_id = ? AND id = ?",
                organizationId, id).stream().findFirst().orElse(null);
    }

    /** AGENT 범위: 그 상담의 담당자인가. */
    public boolean assignedTo(long organizationId, long conversationId, long userId) {
        Map<String, Object> found = conversation(organizationId, conversationId);
        return found != null && found.get("assigned_user_id") != null && ((Number) found.get("assigned_user_id")).longValue() == userId;
    }

    /** 고객 의견 조각이 속한 상담(없으면 null). */
    public Long opinionConversation(long organizationId, long observationId) {
        return db.queryForList("""
                SELECT s.conversation_id FROM voc_observations o JOIN voc_sources s ON s.id = o.source_id AND s.organization_id = o.organization_id
                WHERE o.organization_id = ? AND o.id = ?""", Long.class, organizationId, observationId).stream().findFirst().orElse(null);
    }

    private void lockCustomer(long customerId) {
        db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", RecoveryService.CUSTOMER_GATE_LOCK, (int) (customerId ^ (customerId >>> 32)));
    }

    private void audit(long organizationId, long conversationId, String event, long userId, String reason) {
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (?, 'CONVERSATION', ?, ?, 'USER', ?, ?)""", organizationId, conversationId, event, userId,
                reason.substring(0, Math.min(300, reason.length())));
    }
}
