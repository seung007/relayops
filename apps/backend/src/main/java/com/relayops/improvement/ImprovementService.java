package com.relayops.improvement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ddaiga.LocalAiGuard;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.evidence.EvidenceService;
import com.relayops.voc.VocService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 개선 흐름 일부(구현 단계 5a, 설계 v6 D41~D44·D48·D56~D58, CONTRACTS 10.2·10.7·10.8.4).
 * 이번 범위 밖: AI 초안(D42 초안 실행), 결과 기록(D46·D47), 작업 의견(D45), 계보(D49).
 */
@Service
public class ImprovementService {
    static final Set<String> DRIVERS = Set.of("RETENTION", "PURCHASE_FREQUENCY", "AOV", "CONTRIBUTION_MARGIN", "SERVICE_COST");
    static final Set<String> METRICS = Set.of("ISSUE_SOURCES_PER_1000_ORDERS", "PRODUCT_RETURN_RATE", "ISSUE_SUPPORT_CASE_RATE");
    static final Set<String> TARGETS = Set.of("PRODUCT", "LOGISTICS", "SERVICE_PROCESS", "SUPPORT_POLICY", "AI_EVALUATION");
    static final Map<String, Set<String>> ACTION_NEXT = Map.of(
            "PLANNED", Set.of("IN_PROGRESS", "CANCELED"), "IN_PROGRESS", Set.of("MEASURING", "CANCELED"),
            "MEASURING", Set.of("COMPLETED", "CANCELED"), "COMPLETED", Set.of(), "CANCELED", Set.of());
    static final String FIXED_NOTE = "불량률 아님 · 손실액 아님 · 의견 없는 고객의 경험은 알 수 없음";

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CdpService cdp;
    private final ObjectMapper json;
    private final VocService voc;
    private final DraftAnalyzer drafts;
    private final EvidenceService evidenceItems;

    private final LocalAiGuard localAi;

    public ImprovementService(JdbcTemplate db, TransactionTemplate tx, CdpService cdp, ObjectMapper json, VocService voc, DraftAnalyzer drafts, EvidenceService evidenceItems,
                              LocalAiGuard localAi) {
        this.db = db;
        this.localAi = localAi;
        this.tx = tx;
        this.cdp = cdp;
        this.json = json;
        this.voc = voc;
        this.drafts = drafts;
        this.evidenceItems = evidenceItems;
    }

    /** 제안 본문(개정판 한 개). */
    public record Content(String problem, String scope, String rootCauseHypothesis, String proposedAction, List<String> ltvDrivers,
                          String businessImpactHypothesis, String metricCode) {}

    // ---------- 영향 분석 (D41, AC-VOC-13) ----------

    public Map<String, Object> impact(long org, long actorId, long issueId, String asOfText, List<String> drivers, String expectedEffect, String metricCode) {
        Actor actor = member(org, actorId);
        if (actor.role() == Actor.Role.AGENT) deny("영향 분석은 상담사가 만들 수 없습니다.");
        Instant asOf = time(asOfText, "asOf");
        if (drivers == null || drivers.isEmpty() || !DRIVERS.containsAll(drivers)) bad("INVALID_LTV_DRIVER", "LTV 영향 요소 값이 올바르지 않습니다.");
        if (!METRICS.contains(metricCode)) bad("INVALID_METRIC_CODE", "지표 코드가 올바르지 않습니다.");
        if (blank(expectedEffect)) bad("EXPECTED_EFFECT_REQUIRED", "예상 효과(가설)가 필요합니다.");
        return tx.execute(s -> {
            cdp.lockOrganization(org);
            Map<String, Object> issue = issueRow(org, issueId);
            Long valueRun = db.query("SELECT id FROM customer_value_runs WHERE organization_id=? AND as_of <= ? ORDER BY as_of DESC, id DESC LIMIT 1",
                    rs -> rs.next() ? rs.getLong(1) : null, org, Timestamp.from(asOf));
            List<Map<String, Object>> evidence = db.queryForList("""
                    SELECT DISTINCT COALESCE((SELECT a.canonical_customer_id FROM customer_aliases a WHERE a.organization_id=src.organization_id
                             AND a.alias_customer_id=src.customer_id ORDER BY a.id DESC LIMIT 1), src.customer_id) AS customer,
                           src.occurred_at
                    FROM (""" + VocService.CURRENT_VALUES + """
                    ) cv JOIN issue_observation_links l ON l.observation_id=cv.id AND l.organization_id=cv.organization_id
                    JOIN voc_sources src ON src.id=cv.source_id
                    WHERE l.organization_id=? AND l.issue_id=? AND NOT cv.dismissed AND src.occurred_at <= ?""", org, issueId, Timestamp.from(asOf));
            Set<Long> complainants = new TreeSet<>();
            Instant from = null, to = null;
            for (Map<String, Object> e : evidence) {
                if (e.get("customer") != null) complainants.add(((Number) e.get("customer")).longValue());
                Instant t = ((Timestamp) e.get("occurred_at")).toInstant();
                if (from == null || t.isBefore(from)) from = t;
                if (to == null || t.isAfter(to)) to = t;
            }
            Set<Long> exposed = new TreeSet<>();
            if (from != null) {
                Long product = (Long) issue.get("product_id");
                exposed.addAll(db.queryForList("""
                        SELECT DISTINCT COALESCE((SELECT a.canonical_customer_id FROM customer_aliases a WHERE a.organization_id=o.organization_id
                                 AND a.alias_customer_id=o.customer_id ORDER BY a.id DESC LIMIT 1), o.customer_id)
                        FROM orders o WHERE o.organization_id=? AND o.ordered_at >= ? AND o.ordered_at <= ?
                          AND (CAST(? AS bigint) IS NULL OR EXISTS (SELECT 1 FROM order_items i WHERE i.order_id=o.id AND i.product_id=CAST(? AS bigint)))""",
                        Long.class, org, Timestamp.from(from), Timestamp.from(to), product, product));
            }
            Map<String, Object> comparison = new LinkedHashMap<>();
            comparison.put("complainants", group(valueRun, complainants));
            comparison.put("exposed", group(valueRun, exposed));
            comparison.put("window", from == null ? null : Map.of("from", from.toString(), "to", to.toString()));
            comparison.put("fixedNote", FIXED_NOTE);
            Long id = db.queryForObject("""
                    INSERT INTO issue_value_impacts(organization_id, issue_id, as_of, value_run_id, drivers, expected_effect, verification_metric_code, comparison, created_by)
                    VALUES (?,?,?,?,CAST(? AS varchar[]),?,?,CAST(? AS jsonb),?) RETURNING id""", Long.class, org, issueId, Timestamp.from(asOf), valueRun,
                    "{" + String.join(",", drivers) + "}", expectedEffect, metricCode, write(comparison), actorId);
            return impactView(org, id);
        });
    }

    private Map<String, Object> group(Long valueRun, Set<Long> customers) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("count", customers.size());
        if (valueRun == null || customers.isEmpty()) {
            g.put("valueRunId", valueRun);
            g.put("segmentShares", Map.of());
            g.put("observedValueSum", null);
            g.put("observedValueMedian", null);
            return g;
        }
        Long[] ids = customers.toArray(Long[]::new);
        List<Long> values = db.queryForList("SELECT contribution FROM customer_value_snapshots WHERE run_id=? AND customer_id = ANY(?) ORDER BY contribution",
                Long.class, valueRun, ids);
        Map<String, Object> shares = new LinkedHashMap<>();
        db.query("SELECT segment, count(DISTINCT customer_id) FROM segment_memberships WHERE run_id=? AND customer_id = ANY(?) GROUP BY 1 ORDER BY 1",
                rs -> { shares.put(rs.getString(1), Math.round(rs.getLong(2) * 1000.0 / customers.size()) / 1000.0); }, valueRun, ids);
        g.put("valueRunId", valueRun);
        g.put("segmentShares", shares);
        g.put("observedValueSum", values.stream().mapToLong(Long::longValue).sum());
        g.put("observedValueMedian", values.isEmpty() ? null : values.size() % 2 == 1 ? values.get(values.size() / 2)
                : (values.get(values.size() / 2 - 1) + values.get(values.size() / 2)) / 2);
        return g;
    }

    public Map<String, Object> impactView(long org, long id) {
        Map<String, Object> r = db.queryForMap("SELECT * FROM issue_value_impacts WHERE organization_id=? AND id=?", org, id);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("impactAnalysisId", r.get("id"));
        v.put("issueId", r.get("issue_id"));
        v.put("asOf", ((Timestamp) r.get("as_of")).toInstant().toString());
        v.put("drivers", List.of((String[]) arrayOf(r.get("drivers"))));
        v.put("expectedEffect", r.get("expected_effect"));
        v.put("verificationMetricCode", r.get("verification_metric_code"));
        v.put("businessImpact", "HYPOTHESIS"); // 검증 전에는 가설로 표시(AC-VOC-13)
        v.put("comparison", read(r.get("comparison").toString()));
        return v;
    }

    // ---------- 제안·개정판·승인 (D42·D43·D58, 10.8.4 U3·U4) ----------

    public Map<String, Object> propose(long org, long actorId, long issueId, Content content, Long impactAnalysisId, Long supersedesProposalId) {
        return propose(org, actorId, issueId, content, impactAnalysisId, supersedesProposalId, List.of());
    }

    /** 사람 작성 제안. evidenceIds는 이 개정판이 인용한 근거 자료(근거 연결, 보고서 7칸). */
    public Map<String, Object> propose(long org, long actorId, long issueId, Content content, Long impactAnalysisId, Long supersedesProposalId,
                                       List<Long> evidenceIds) {
        Actor actor = member(org, actorId);
        if (actor.role() == Actor.Role.AGENT) deny("상담사는 개선 제안을 만들 수 없습니다(작업 의견만).");
        validate(content);
        return tx.execute(s -> {
            cdp.lockOrganization(org);
            Map<String, Object> issue = issueRow(org, issueId);
            if (!"CONFIRMED".equals(issue.get("status"))) conflict("ISSUE_NOT_CONFIRMED", "확정된 Issue에만 제안을 만들 수 있습니다.");
            if (validEvidence(org, issueId) == 0) conflict("ISSUE_HAS_NO_EVIDENCE", "현재 유효 근거가 없어 제안을 만들 수 없습니다.");
            if (supersedesProposalId != null) {
                Integer ok = db.queryForObject("SELECT count(*) FROM improvement_proposals WHERE organization_id=? AND id=? AND issue_id=? AND status='REJECTED'",
                        Integer.class, org, supersedesProposalId, issueId);
                if (ok == null || ok == 0) conflict("SUPERSEDED_PROPOSAL_MISMATCH", "같은 Issue의 반려 제안만 연결할 수 있습니다.");
            }
            checkImpact(org, issueId, impactAnalysisId);
            Long id = db.queryForObject("INSERT INTO improvement_proposals(organization_id, issue_id, status, supersedes_proposal_id, created_by) VALUES (?,?,'DRAFT',?,?) RETURNING id",
                    Long.class, org, issueId, supersedesProposalId, actorId);
            linkEvidence(org, addRevision(org, id, content, impactAnalysisId, actorId, "HUMAN"), evidenceIds);
            return proposalView(org, id);
        });
    }

    public Map<String, Object> revise(long org, long actorId, long proposalId, Content content, Long impactAnalysisId) {
        return revise(org, actorId, proposalId, content, impactAnalysisId, List.of());
    }

    public Map<String, Object> revise(long org, long actorId, long proposalId, Content content, Long impactAnalysisId, List<Long> evidenceIds) {
        Actor actor = member(org, actorId);
        if (actor.role() == Actor.Role.AGENT) deny("상담사는 제안을 고칠 수 없습니다.");
        validate(content);
        if (impactAnalysisId == null) bad("IMPACT_ANALYSIS_REQUIRED", "impactAnalysisId가 필요합니다.");
        return tx.execute(s -> {
            cdp.lockOrganization(org);
            Map<String, Object> p = proposalRow(org, proposalId);
            if (!"DRAFT".equals(p.get("status"))) conflict("PROPOSAL_NOT_DRAFT", "결정된 제안은 고칠 수 없습니다.");
            checkImpact(org, ((Number) p.get("issue_id")).longValue(), impactAnalysisId);
            linkEvidence(org, addRevision(org, proposalId, content, impactAnalysisId, actorId, "HUMAN"), evidenceIds);
            return proposalView(org, proposalId);
        });
    }

    public Map<String, Object> requestApproval(long org, long actorId, long proposalId) {
        Actor actor = member(org, actorId);
        // 10.4: 승인 요청은 CS/CX 관리자·기획자(결정하는 팀장은 요청하지 않음)
        if (!(actor.role() == Actor.Role.CX_MANAGER || actor.role() == Actor.Role.PLANNER)) deny("승인 요청은 CS/CX 관리자·기획자가 합니다.");
        return tx.execute(s -> {
            cdp.lockOrganization(org);
            Map<String, Object> p = proposalRow(org, proposalId);
            if (!"DRAFT".equals(p.get("status"))) conflict("PROPOSAL_NOT_DRAFT", "결정된 제안입니다.");
            // 요청자 기록은 한 번만 남긴다. 덮어쓰면 처음 요청한 사람이 다른 사람의 재요청 뒤 자기 요청을 승인할 수 있다(자기 승인 금지 우회)
            if (p.get("approval_requested_by") != null) conflict("APPROVAL_ALREADY_REQUESTED", "이미 승인 요청된 제안입니다.");
            db.update("""
                    UPDATE improvement_proposals SET approval_requested_by=?, approval_requested_at=CURRENT_TIMESTAMP
                    WHERE organization_id=? AND id=? AND approval_requested_by IS NULL""", actorId, org, proposalId);
            return proposalView(org, proposalId);
        });
    }

    /** 과제 담당자가 될 수 있는 역할(설계서 3부 1장 "개선 과제"). */
    public static final Set<String> OWNER_ROLES = Set.of("ADMIN", "MANAGER", "CX_MANAGER", "PLANNER");

    public record Approval(String decision, String reason, Long ownerId, String primaryTarget, List<String> secondaryTargets,
                           String metricCode, Integer periodDays, String measureFrom, String asOf) {}

    public Map<String, Object> decide(long org, long actorId, long proposalId, Approval a) {
        Actor actor = member(org, actorId);
        boolean plannerCan = plannerCanApprove(org);
        // 설계서 3부 1장 "개선 과제": 대표 승인. 옛 판단(운영 관리자+팀장)은 그대로 둔다
        if (!(actor.isManager() || actor.role() == Actor.Role.OWNER || (actor.role() == Actor.Role.PLANNER && plannerCan))) {
            deny("개선 제안 결정은 대표·팀장(설정 시 기획자)만 할 수 있습니다.");
        }
        if (!Set.of("APPROVED", "REJECTED").contains(a.decision())) bad("INVALID_DECISION", "decision은 APPROVED·REJECTED입니다.");
        if (blank(a.reason())) bad("REASON_REQUIRED", "결정 사유가 필요합니다.");
        Instant asOf = time(a.asOf(), "asOf");
        return tx.execute(s -> {
            cdp.lockOrganization(org);
            Map<String, Object> p = proposalRow(org, proposalId);
            if (!"DRAFT".equals(p.get("status"))) conflict("PROPOSAL_NOT_DRAFT", "이미 결정된 제안입니다.");
            // 자기 요청을 자기가 승인하지 않는다(설계서 3부 1장, 모든 역할)
            if (p.get("approval_requested_by") != null && ((Number) p.get("approval_requested_by")).longValue() == actorId) {
                throw new ApiException(HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN", "자기가 요청한 제안은 승인할 수 없습니다.");
            }
            long issueId = ((Number) p.get("issue_id")).longValue();
            if ("APPROVED".equals(a.decision())) {
                if (validEvidence(org, issueId) == 0) conflict("ISSUE_HAS_NO_EVIDENCE", "현재 유효 근거가 없어 승인할 수 없습니다.");
                if (a.ownerId() == null || blank(a.primaryTarget()) || blank(a.metricCode()) || a.periodDays() == null || blank(a.measureFrom())) {
                    bad("APPROVAL_FIELDS_REQUIRED", "담당자·주 반영 대상·지표·기간·측정 시작일이 필요합니다.");
                }
                List<String> secondary = a.secondaryTargets() == null ? List.of() : a.secondaryTargets();
                if (!TARGETS.contains(a.primaryTarget()) || !TARGETS.containsAll(secondary) || secondary.contains(a.primaryTarget())) {
                    bad("INVALID_TARGET", "반영 대상 값이 올바르지 않습니다.");
                }
                if (!METRICS.contains(a.metricCode())) bad("INVALID_METRIC_CODE", "지표 코드가 올바르지 않습니다.");
                if (a.periodDays() < 28 || a.periodDays() > 90) bad("INVALID_PERIOD", "기간 길이는 28~90일입니다.");
                Instant measureFrom = OffsetDateTime.parse(a.measureFrom()).toInstant();
                if (measureFrom.isBefore(asOf)) bad("INVALID_MEASURE_FROM", "측정 시작일은 승인 asOf 이후여야 합니다.");
                List<String> ownerRole = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, a.ownerId());
                if (ownerRole.isEmpty() || !OWNER_ROLES.contains(ownerRole.get(0))) {
                    bad("INVALID_OWNER", "담당자는 팀장·CS/CX 관리자·기획자 중에서 고릅니다.");
                }
                long revision = latestRevision(org, proposalId);
                db.update("UPDATE improvement_proposals SET status='APPROVED', decided_by=?, decided_at=CURRENT_TIMESTAMP, decision_reason=? WHERE organization_id=? AND id=?",
                        actorId, a.reason(), org, proposalId);
                Long action = db.queryForObject("""
                        INSERT INTO improvement_actions(organization_id, proposal_id, revision_id, status, owner_id, primary_target, secondary_targets,
                            metric_code, period_days, measure_from, approved_as_of)
                        VALUES (?,?,?,'PLANNED',?,?,CAST(? AS varchar[]),?,?,?,?) RETURNING id""", Long.class, org, proposalId, revision, a.ownerId(),
                        a.primaryTarget(), "{" + String.join(",", secondary) + "}", a.metricCode(), a.periodDays(), Timestamp.from(measureFrom), Timestamp.from(asOf));
                db.update("INSERT INTO improvement_action_history(organization_id, action_id, from_status, to_status, changed_by) VALUES (?,?,NULL,'PLANNED',?)",
                        org, action, actorId);
            } else {
                db.update("UPDATE improvement_proposals SET status='REJECTED', decided_by=?, decided_at=CURRENT_TIMESTAMP, decision_reason=? WHERE organization_id=? AND id=?",
                        actorId, a.reason(), org, proposalId);
                revertReviewStageOnAiRejection(org, proposalId);
            }
            return proposalView(org, proposalId);
        });
    }

    // ---------- 과제 (D44, AC-VOC-10·11 일부) ----------

    public Map<String, Object> actionStatus(long org, long actorId, long actionId, String status, String reason) {
        Actor actor = member(org, actorId);
        return tx.execute(s -> {
            List<Map<String, Object>> rows = db.queryForList("SELECT status, owner_id FROM improvement_actions WHERE organization_id=? AND id=?", org, actionId);
            if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "과제를 찾을 수 없습니다.");
            String current = (String) rows.get(0).get("status");
            long owner = ((Number) rows.get(0).get("owner_id")).longValue();
            if (!(actor.isManager() || owner == actorId)) deny("과제 상태는 팀장 또는 담당자만 바꿉니다.");
            if (!ACTION_NEXT.getOrDefault(current, Set.of()).contains(status)) conflict("INVALID_STATUS_TRANSITION", current + "에서 " + status + "으로 바꿀 수 없습니다.");
            if ("CANCELED".equals(status) && blank(reason)) bad("REASON_REQUIRED", "취소 사유가 필요합니다.");
            // 완료는 결과 기록(D47)이 있어야 한다(AC-VOC-11)
            if ("COMPLETED".equals(status)) {
                Integer outcomes = db.queryForObject("SELECT count(*) FROM improvement_outcomes WHERE organization_id=? AND action_id=?", Integer.class, org, actionId);
                if (outcomes == null || outcomes == 0) conflict("OUTCOME_REQUIRED", "결과 기록 없이 완료할 수 없습니다.");
            }
            db.update("UPDATE improvement_actions SET status=? WHERE organization_id=? AND id=?", status, org, actionId);
            db.update("INSERT INTO improvement_action_history(organization_id, action_id, from_status, to_status, reason, changed_by) VALUES (?,?,?,?,?,?)",
                    org, actionId, current, status, reason, actorId);
            return actionView(org, actionId);
        });
    }

    public Map<String, Object> actionView(long org, long actionId) {
        Map<String, Object> r = db.queryForMap("SELECT * FROM improvement_actions WHERE organization_id=? AND id=?", org, actionId);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("actionId", r.get("id"));
        v.put("proposalId", r.get("proposal_id"));
        v.put("status", r.get("status"));
        v.put("ownerId", r.get("owner_id"));
        v.put("primaryTarget", r.get("primary_target"));
        v.put("secondaryTargets", List.of((String[]) arrayOf(r.get("secondary_targets"))));
        v.put("metricCode", r.get("metric_code"));
        v.put("periodDays", r.get("period_days"));
        v.put("measureFrom", ((Timestamp) r.get("measure_from")).toInstant().toString());
        Map<String, Object> corrected = db.queryForMap("""
                SELECT count(DISTINCT c.observation_id) AS n, max(c.created_at) AS latest FROM improvement_proposals p
                JOIN issue_observation_links l ON l.issue_id=p.issue_id JOIN classification_corrections c ON c.observation_id=l.observation_id
                WHERE p.id=? AND c.created_at > p.decided_at""", r.get("proposal_id"));
        // D48: 반영 대상은 기록만. 완료된 상담 정책 과제는 "정책 검토 필요", AI 평가 과제는 "상담 분석 평가 대상" 표시(평가 후보는 5b)
        Set<String> all = new HashSet<>(List.of((String[]) arrayOf(r.get("secondary_targets"))));
        all.add((String) r.get("primary_target"));
        boolean completed = "COMPLETED".equals(r.get("status"));
        v.put("policyReviewNeeded", completed && all.contains("SUPPORT_POLICY"));
        v.put("supportAnalysisEvaluationTarget", all.contains("AI_EVALUATION"));
        v.put("hasOutcome", db.queryForObject("SELECT count(*) FROM improvement_outcomes WHERE action_id=?", Integer.class, r.get("id")) > 0);
        v.put("evidenceCorrectedAfterApproval", Map.of("count", ((Number) corrected.get("n")).intValue(),
                "latestAt", corrected.get("latest") == null ? "" : ((Timestamp) corrected.get("latest")).toInstant().toString()));
        return v;
    }

    // ---------- 보고서 전달 (D56, AC-VOC-32) ----------

    public Map<String, Object> deliver(long org, long actorId, long proposalId, List<String> targets, String format) {
        Actor actor = member(org, actorId);
        boolean plannerCan = plannerCanApprove(org);
        // 10.4: 전달은 팀장·CS/CX 관리자, 기획자는 설정 시만
        if (!(actor.isManager() || actor.role() == Actor.Role.CX_MANAGER
                || (actor.role() == Actor.Role.PLANNER && plannerCan))) deny("보고서 전달 권한이 없습니다.");
        if (!Set.of("IN_APP", "EXPORT").contains(format)) bad("INVALID_FORMAT", "format은 IN_APP·EXPORT입니다.");
        if (targets == null || targets.isEmpty() || !TARGETS.containsAll(targets)) bad("INVALID_TARGET", "반영 대상 값이 올바르지 않습니다.");
        return tx.execute(s -> {
            Map<String, Object> p = proposalRow(org, proposalId);
            if (!"APPROVED".equals(p.get("status"))) conflict("REPORT_NOT_APPROVED", "승인된 제안의 보고서만 전달할 수 있습니다.");
            long revision = latestRevision(org, proposalId);
            JsonNode recipients = read(db.queryForObject("SELECT feedback_target_recipients::text FROM organization_settings WHERE organization_id=?", String.class, org));
            List<Map<String, Object>> created = new ArrayList<>();
            for (String target : targets) {
                JsonNode recipient = recipients.path(target);
                Long id = db.queryForObject("""
                        INSERT INTO improvement_report_deliveries(organization_id, proposal_id, revision_id, target, recipient, format, delivered_by)
                        VALUES (?,?,?,?,CAST(? AS jsonb),?,?) RETURNING id""", Long.class, org, proposalId, revision, target,
                        recipient.isMissingNode() ? "{}" : recipient.toString(), format, actorId);
                created.add(Map.of("deliveryId", id, "target", target, "format", format));
            }
            return Map.of("proposalId", proposalId, "deliveries", created);
        });
    }

    public Map<String, Object> inbox(long org, long actorId, String target) {
        member(org, actorId);
        List<Map<String, Object>> items = db.query("""
                SELECT d.id, d.proposal_id, d.revision_id, d.format, d.delivered_at, r.problem FROM improvement_report_deliveries d
                JOIN improvement_proposal_revisions r ON r.id=d.revision_id WHERE d.organization_id=? AND d.target=? ORDER BY d.id DESC""", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("deliveryId", rs.getLong(1));
            m.put("proposalId", rs.getLong(2));
            m.put("revisionId", rs.getLong(3));
            m.put("format", rs.getString(4));
            m.put("deliveredAt", rs.getTimestamp(5).toInstant().toString());
            m.put("problem", rs.getString(6));
            return m;
        }, org, target);
        return Map.of("target", target, "items", items);
    }

    // ---------- 검수 단계 (D57, AC-VOC-36 뒷부분) ----------

    public Map<String, Object> reviewStage(long org, long actorId) {
        member(org, actorId);
        Map<String, Object> r = db.queryForMap("SELECT report_review_stage, report_review_thresholds::text AS t FROM organization_settings WHERE organization_id=?", org);
        return Map.of("stage", r.get("report_review_stage"), "thresholds", read((String) r.get("t")));
    }

    public Map<String, Object> changeReviewStage(long org, long actorId, int stage, String reason) {
        Actor actor = member(org, actorId);
        if (!actor.isManager()) deny("검수 단계는 팀장만 바꿉니다.");
        if (stage < 1 || stage > 3) bad("INVALID_STAGE", "단계는 1·2·3입니다.");
        return tx.execute(s -> {
            Map<String, Object> r = db.queryForMap("SELECT report_review_stage, report_review_thresholds::text AS t FROM organization_settings WHERE organization_id=?", org);
            JsonNode thresholds = read((String) r.get("t"));
            if (thresholds.isEmpty()) conflict("REVIEW_THRESHOLDS_NOT_SET", "검수 기준값이 비어 있어 1단계로 고정됩니다.");
            int current = ((Number) r.get("report_review_stage")).intValue();
            db.update("UPDATE organization_settings SET report_review_stage=? WHERE organization_id=?", stage, org);
            db.update("INSERT INTO report_review_stage_changes(organization_id, from_stage, to_stage, reason, changed_by) VALUES (?,?,?,?,?)",
                    org, current, stage, reason, actorId);
            return reviewStage(org, actorId);
        });
    }

    // ---------- AI 초안 (D42, AC-VOC-27) ----------

    static final Map<String, String[]> METRIC_TEXT = Map.of(
            "ISSUE_SOURCES_PER_1000_ORDERS", new String[]{"주문 1000건당 문제 원천 수", "기간 안 주문 묶음에 연결된 Issue 키 유효 근거 원천 수 ÷ 주문 수 × 1000"},
            "PRODUCT_RETURN_RATE", new String[]{"상품 반품률", "주문 묶음 중 배송 완료 주문의 반품 요청 비율(상품 키만)"},
            "ISSUE_SUPPORT_CASE_RATE", new String[]{"문제 관련 상담 비율", "기간 안 분석 성공한 상담 원천 중 Issue 키 유효 근거가 있는 비율"});

    /** 확정·유효 근거 Issue에 AI 초안 한 번 호출. 검사를 통과해야 DRAFT로 저장하고, 실패는 초안 실행 기록에 사유를 남긴다. */
    public Map<String, Object> draft(long org, long actorId, long issueId) {
        Actor actor = member(org, actorId);
        if (actor.role() == Actor.Role.AGENT) deny("상담사는 개선 제안 초안을 만들 수 없습니다.");
        localAi.requireLocal(org, "IMPROVEMENT_DRAFT"); // 사람 전용 고객사 + 바깥 AI 설정이면 초안을 부르지 않는다(설계서 2부 10장)
        Map<String, Object> issue = issueRow(org, issueId);
        if (!"CONFIRMED".equals(issue.get("status"))) conflict("ISSUE_NOT_CONFIRMED", "확정된 Issue에만 제안을 만들 수 있습니다.");
        if (validEvidence(org, issueId) == 0) conflict("ISSUE_HAS_NO_EVIDENCE", "현재 유효 근거가 없어 제안을 만들 수 없습니다.");
        Map<String, Object> info = db.queryForMap("""
                SELECT i.title, i.subject_type, i.attribute, p.name AS product_name,
                       (SELECT count(DISTINCT l.source_id) FROM issue_observation_links l WHERE l.issue_id=i.id) AS sources,
                       (SELECT min(s.occurred_at) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id WHERE l.issue_id=i.id) AS first,
                       (SELECT max(s.occurred_at) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id WHERE l.issue_id=i.id) AS last
                FROM issues i LEFT JOIN products p ON p.id=i.product_id WHERE i.organization_id=? AND i.id=?""", org, issueId);
        List<Map<String, Object>> excerpts = db.query("SELECT cv.id, cv.source_id, cv.quote, cv.source_type FROM (" + VocService.CURRENT_VALUES
                + ") cv JOIN issue_observation_links l ON l.observation_id=cv.id JOIN issues i ON i.id=l.issue_id WHERE l.organization_id=? AND l.issue_id=?"
                + " AND NOT cv.dismissed AND cv.subject_type=i.subject_type AND cv.attribute=i.attribute ORDER BY cv.occurred_at DESC, cv.id LIMIT 20", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("observationId", rs.getLong(1));
            m.put("quote", voc.maskText(org, rs.getLong(2), rs.getString(3)));   // 10.3: 가린 원문
            m.put("sourceType", rs.getString(4));
            return m;
        }, org, issueId);
        Map<String, Object> breakdown = new LinkedHashMap<>();
        db.query("SELECT s.source_type, count(DISTINCT s.id) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id WHERE l.issue_id=? GROUP BY 1",
                rs -> { breakdown.put(rs.getString(1), rs.getLong(2)); }, issueId);
        Map<String, Object> issueBody = new LinkedHashMap<>();
        issueBody.put("subjectType", info.get("subject_type"));
        issueBody.put("attribute", info.get("attribute"));
        issueBody.put("productName", info.get("product_name"));
        issueBody.put("title", info.get("title"));
        issueBody.put("sourceCount", info.get("sources"));
        issueBody.put("customerCount", db.queryForObject("SELECT count(DISTINCT s.customer_id) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id WHERE l.issue_id=?", Integer.class, issueId));
        if (info.get("first") != null) issueBody.put("window", Map.of("from", ((Timestamp) info.get("first")).toInstant().toString(), "to", ((Timestamp) info.get("last")).toInstant().toString()));
        issueBody.put("sourceBreakdown", breakdown);
        issueBody.put("severityMax", db.query("""
                SELECT ax.severity FROM issue_observation_links l JOIN voc_observation_axes ax ON ax.observation_id=l.observation_id WHERE l.issue_id=?
                ORDER BY array_position(ARRAY['NONE','LOW','MEDIUM','HIGH','CRITICAL']::varchar[], ax.severity) DESC LIMIT 1""", rs -> rs.next() ? rs.getString(1) : null, issueId));
        Long impactId = db.query("SELECT max(id) FROM issue_value_impacts WHERE organization_id=? AND issue_id=?", rs -> rs.next() ? (Long) rs.getObject(1) : null, org, issueId);
        Object impact = impactId == null ? Map.of() : read(db.queryForObject("SELECT comparison::text FROM issue_value_impacts WHERE id=?", String.class, impactId));
        List<Map<String, Object>> evidence = db.query("SELECT id, evidence_type, title, claim FROM evidence_items WHERE organization_id=? ORDER BY id DESC LIMIT 10",
                (rs, n) -> Map.<String, Object>of("id", rs.getLong(1), "type", rs.getString(2), "title", rs.getString(3), "claim", rs.getString(4)), org);
        List<Map<String, Object>> metrics = METRICS.stream().sorted().map(code -> Map.<String, Object>of("code", code, "name", METRIC_TEXT.get(code)[0], "definition", METRIC_TEXT.get(code)[1])).toList();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("issue", issueBody);
        request.put("excerpts", excerpts);
        request.put("impact", impact);
        request.put("evidence", evidence);
        request.put("ltvDrivers", DRIVERS.stream().sorted().toList());
        request.put("metrics", metrics);
        DraftAnalyzer.Result result = drafts.draft(request);
        Set<Long> givenObs = new HashSet<>();
        excerpts.forEach(e -> givenObs.add(((Number) e.get("observationId")).longValue()));
        Set<Long> givenEvidence = new HashSet<>();
        evidence.forEach(e -> givenEvidence.add(((Number) e.get("id")).longValue()));
        String failure = result.failureCode() != null ? result.failureCode() : checkDraft(result.body(), givenObs, givenEvidence);
        JsonNode body = result.body();
        return tx.execute(st -> {
            cdp.lockOrganization(org);
            if (failure != null) {
                db.update("""
                        INSERT INTO improvement_draft_runs(organization_id, issue_id, status, failure_reason, provider, model, prompt_version, requested_by)
                        VALUES (?,?, 'FAILED', ?,?,?,?,?)""", org, issueId, failure, text(body, "provider"), text(body, "model"), text(body, "promptVersion"), actorId);
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("status", "FAILED");
                v.put("failureReason", failure);
                return v;
            }
            List<String> drivers = new ArrayList<>();
            body.path("ltvDrivers").forEach(d -> drivers.add(d.asText()));
            Content c = new Content(text(body, "problem"), text(body, "scope"), text(body, "rootCauseHypothesis"), text(body, "proposedAction"),
                    drivers, text(body, "businessImpactHypothesis"), text(body, "metricCode"));
            Long proposalId = db.queryForObject("INSERT INTO improvement_proposals(organization_id, issue_id, status, created_by) VALUES (?,?,'DRAFT',?) RETURNING id",
                    Long.class, org, issueId, actorId);
            long revision = addRevision(org, proposalId, c, impactId, actorId, "AI");
            body.path("citedObservationIds").forEach(o -> db.update("INSERT INTO proposal_revision_citations(organization_id, revision_id, observation_id) VALUES (?,?,?)", org, revision, o.asLong()));
            body.path("citedEvidenceIds").forEach(e -> db.update("INSERT INTO proposal_revision_citations(organization_id, revision_id, evidence_id) VALUES (?,?,?)", org, revision, e.asLong()));
            db.update("""
                    INSERT INTO improvement_draft_runs(organization_id, issue_id, status, provider, model, prompt_version, proposal_id, requested_by)
                    VALUES (?,?, 'SUCCEEDED', ?,?,?,?,?)""", org, issueId, text(body, "provider"), text(body, "model"), text(body, "promptVersion"), proposalId, actorId);
            Map<String, Object> v = new LinkedHashMap<>(proposalView(org, proposalId));
            v.put("status", "DRAFT");
            v.put("draftStatus", "SUCCEEDED");
            return v;
        });
    }

    /** D42 초안 검사. 실패 사유 이름은 구현에서 정함(CONTRACTS 승인 대기 표). */
    static String checkDraft(JsonNode body, Set<Long> observations, Set<Long> evidence) {
        if (body == null || !body.isObject()) return "INVALID_AI_OUTPUT";
        for (String f : List.of("problem", "scope", "rootCauseHypothesis", "proposedAction", "businessImpactHypothesis")) {
            if (!body.path(f).isTextual() || body.path(f).asText().isBlank()) return "DRAFT_EMPTY_FIELD";
        }
        JsonNode cited = body.path("citedObservationIds");
        if (!cited.isArray() || cited.isEmpty()) return "DRAFT_NO_OBSERVATION_CITED";
        for (JsonNode c : cited) if (!observations.contains(c.asLong())) return "DRAFT_CITATION_OUT_OF_INPUT";
        for (JsonNode c : body.path("citedEvidenceIds")) if (!evidence.contains(c.asLong())) return "DRAFT_CITATION_OUT_OF_INPUT";
        JsonNode drivers = body.path("ltvDrivers");
        if (!drivers.isArray() || drivers.isEmpty()) return "DRAFT_INVALID_CODE";
        for (JsonNode d : drivers) if (!DRIVERS.contains(d.asText())) return "DRAFT_INVALID_CODE";
        if (!METRICS.contains(body.path("metricCode").asText())) return "DRAFT_INVALID_CODE";
        return null;
    }

    private static String text(JsonNode body, String field) {
        return body == null || !body.path(field).isTextual() ? null : body.path(field).asText();
    }

    public Map<String, Object> draftRuns(long org, long actorId, long issueId) {
        member(org, actorId);
        List<Map<String, Object>> items = db.query("SELECT id, status, failure_reason, provider, model, prompt_version, proposal_id, created_at FROM improvement_draft_runs"
                + " WHERE organization_id=? AND issue_id=? ORDER BY id DESC", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runId", rs.getLong(1));
            m.put("status", rs.getString(2));
            m.put("failureReason", rs.getString(3));
            m.put("provider", rs.getString(4));
            m.put("model", rs.getString(5));
            m.put("promptVersion", rs.getString(6));
            m.put("proposalId", rs.getObject(7));
            m.put("createdAt", rs.getTimestamp(8).toInstant().toString());
            return m;
        }, org, issueId);
        return Map.of("items", items);
    }

    // ---------- 읽기 (화면, 출력물 설계 S4~S7) ----------

    public Map<String, Object> impacts(long org, long actorId, long issueId) {
        Actor actor = member(org, actorId);
        if (!actor.canSeeCustomerValue()) deny("고객 가치가 담긴 영향 분석은 대표·운영 관리자·마케팅 담당자만 볼 수 있습니다.");
        issueRow(org, issueId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : db.queryForList("SELECT id FROM issue_value_impacts WHERE organization_id=? AND issue_id=? ORDER BY id DESC", Long.class, org, issueId)) {
            items.add(impactView(org, id));
        }
        return Map.of("items", items);
    }

    public Map<String, Object> proposals(long org, long actorId, long issueId) {
        member(org, actorId);
        issueRow(org, issueId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : db.queryForList("SELECT id FROM improvement_proposals WHERE organization_id=? AND issue_id=? ORDER BY id DESC", Long.class, org, issueId)) {
            items.add(proposalView(org, id));
        }
        return Map.of("items", items);
    }

    /** 제안 상세: 개정판 전체(원본 보존, D43). */
    public Map<String, Object> proposal(long org, long actorId, long proposalId) {
        member(org, actorId);
        Map<String, Object> view = proposalView(org, proposalId);
        List<Map<String, Object>> revisions = new ArrayList<>();
        int n = 0;
        for (Map<String, Object> r : db.queryForList("SELECT * FROM improvement_proposal_revisions WHERE organization_id=? AND proposal_id=? ORDER BY id", org, proposalId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("revisionId", r.get("id"));
            m.put("number", ++n);
            m.put("origin", r.get("origin"));
            m.put("problem", r.get("problem"));
            m.put("scope", r.get("scope"));
            m.put("rootCauseHypothesis", r.get("root_cause_hypothesis"));
            m.put("proposedAction", r.get("proposed_action"));
            m.put("ltvDrivers", List.of((String[]) arrayOf(r.get("ltv_drivers"))));
            m.put("businessImpactHypothesis", r.get("business_impact_hypothesis"));
            m.put("metricCode", r.get("metric_code"));
            m.put("impactAnalysisId", r.get("impact_analysis_id"));
            m.put("createdBy", r.get("created_by"));
            m.put("createdAt", ((Timestamp) r.get("created_at")).toInstant().toString());
            m.put("evidenceIds", db.queryForList("SELECT evidence_id FROM proposal_revision_citations WHERE revision_id=? AND evidence_id IS NOT NULL ORDER BY evidence_id", Long.class, r.get("id")));
            revisions.add(m);
        }
        view.put("revisions", revisions);
        Map<String, Object> p = proposalRow(org, proposalId);
        view.put("decidedAt", p.get("decided_at") == null ? null : ((Timestamp) p.get("decided_at")).toInstant().toString());
        view.put("decisionReason", p.get("decision_reason"));
        return view;
    }

    /** 과제 목록(출력물 설계 1.3): 상태, 측정 끝 오름차순, id. 기본은 끝나지 않은 과제. */
    public Map<String, Object> actions(long org, long actorId, boolean includeDone) {
        member(org, actorId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : db.queryForList("""
                SELECT id FROM improvement_actions WHERE organization_id=?""" + (includeDone ? "" : " AND status NOT IN ('COMPLETED','CANCELED')") + " " + """
                 ORDER BY array_position(ARRAY['PLANNED','IN_PROGRESS','MEASURING','COMPLETED','CANCELED']::varchar[], status),
                          measure_from + make_interval(days => period_days), id""", Long.class, org)) {
            Map<String, Object> v = actionView(org, id);
            Map<String, Object> p = db.queryForMap("""
                    SELECT r.problem, i.title FROM improvement_actions a JOIN improvement_proposal_revisions r ON r.id=a.revision_id
                    JOIN improvement_proposals p ON p.id=a.proposal_id JOIN issues i ON i.id=p.issue_id WHERE a.id=?""", id);
            v.put("problem", p.get("problem"));
            v.put("issueTitle", p.get("title"));
            items.add(v);
        }
        return Map.of("items", items, "total", items.size());
    }

    /** 개선 보고서(D56, 출력물 설계 5.1): 승인된 제안의 최신 개정판을 읽기 화면으로 조립. 새 원장 없음. */
    public Map<String, Object> report(long org, long actorId, long proposalId) {
        Actor actor = member(org, actorId);
        if (actor.role() == Actor.Role.AGENT) deny("상담사는 개선 보고서를 볼 수 없습니다.");
        Map<String, Object> p = proposalRow(org, proposalId);
        if (!"APPROVED".equals(p.get("status"))) conflict("REPORT_NOT_APPROVED", "승인된 제안만 보고서가 됩니다.");
        long issueId = ((Number) p.get("issue_id")).longValue();
        Map<String, Object> proposal = proposal(org, actorId, proposalId);
        @SuppressWarnings("unchecked") List<Map<String, Object>> revisions = (List<Map<String, Object>>) proposal.get("revisions");
        Map<String, Object> rev = revisions.get(revisions.size() - 1);
        Map<String, Object> action = db.queryForMap("SELECT * FROM improvement_actions WHERE organization_id=? AND proposal_id=?", org, proposalId);
        Instant decidedAt = ((Timestamp) p.get("decided_at")).toInstant();
        Instant approvedAsOf = ((Timestamp) action.get("approved_as_of")).toInstant();
        int period = ((Number) action.get("period_days")).intValue();
        Instant measureFrom = ((Timestamp) action.get("measure_from")).toInstant();
        Map<String, Object> issue = db.queryForMap("SELECT title FROM issues WHERE id=?", issueId);
        JsonNode recipients = read(db.queryForObject("SELECT feedback_target_recipients::text FROM organization_settings WHERE organization_id=?", String.class, org));
        String primary = (String) action.get("primary_target");
        List<String> secondary = List.of((String[]) arrayOf(action.get("secondary_targets")));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("title", issue.get("title"));
        report.put("proposalId", proposalId);
        report.put("revisionNumber", rev.get("number"));
        report.put("approvedAt", decidedAt.toString());
        report.put("approvedBy", db.queryForObject("SELECT display_name FROM users WHERE id=?", String.class, p.get("decided_by")));
        List<Map<String, Object>> to = new ArrayList<>();
        to.add(Map.of("target", primary, "role", "PRIMARY", "recipient", recipients.path(primary).isMissingNode() ? Map.of() : read(recipients.path(primary).toString())));
        for (String t : secondary) to.add(Map.of("target", t, "role", "SECONDARY", "recipient", recipients.path(t).isMissingNode() ? Map.of() : read(recipients.path(t).toString())));
        report.put("recipients", to);
        report.put("syntheticData", Boolean.TRUE.equals(db.queryForObject("SELECT synthetic_world FROM organization_settings WHERE organization_id=?", Boolean.class, org)));
        report.put("decision", Map.of("ownerId", action.get("owner_id"), "owner", db.queryForObject("SELECT display_name FROM users WHERE id=?", String.class, action.get("owner_id")),
                "measureFrom", measureFrom.toString(), "periodDays", period, "primaryTarget", primary, "secondaryTargets", secondary));
        Map<String, Object> issueView = db.queryForMap("""
                SELECT count(DISTINCT l.source_id) AS sources, min(s.occurred_at) AS first, max(s.occurred_at) AS last FROM issue_observation_links l
                JOIN voc_sources s ON s.id=l.source_id WHERE l.organization_id=? AND l.issue_id=?""", org, issueId);
        Map<String, Object> observed = new LinkedHashMap<>();
        observed.put("sourceCount", issueView.get("sources"));
        observed.put("from", issueView.get("first") == null ? null : ((Timestamp) issueView.get("first")).toInstant().toString());
        observed.put("to", issueView.get("last") == null ? null : ((Timestamp) issueView.get("last")).toInstant().toString());
        report.put("observed", observed);
        boolean masked = actor.role() == Actor.Role.PLANNER;
        List<Map<String, Object>> excerpts = db.query("SELECT cv.id, cv.source_id, cv.source_type, cv.quote, "
                + "EXISTS (SELECT 1 FROM classification_corrections c WHERE c.observation_id=cv.id AND c.created_at > ?) AS corrected FROM ("
                + VocService.CURRENT_VALUES + ") cv JOIN issue_observation_links l ON l.observation_id=cv.id WHERE l.organization_id=? AND l.issue_id=?"
                + " ORDER BY cv.occurred_at DESC, cv.id LIMIT 5", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("observationId", rs.getLong(1));
            m.put("sourceType", rs.getString(3));
            m.put("quote", masked ? voc.maskText(org, rs.getLong(2), rs.getString(4)) : rs.getString(4));
            m.put("masked", masked);
            m.put("correctedAfterApproval", rs.getBoolean(5));
            return m;
        }, Timestamp.from(decidedAt), org, issueId);
        report.put("excerpts", excerpts);
        Object impactId = rev.get("impactAnalysisId");
        if (impactId != null) {
            Map<String, Object> impact = impactView(org, ((Number) impactId).longValue());
            Long newer = db.query("SELECT max(id) FROM issue_value_impacts WHERE organization_id=? AND issue_id=?", rs -> rs.next() ? rs.getLong(1) : null, org, issueId);
            report.put("impactAnalysis", Map.of("id", impactId, "asOf", impact.get("asOf"), "newerExists", newer != null && newer > ((Number) impactId).longValue()));
            report.put("comparison", impact.get("comparison"));
        } else {
            report.put("impactAnalysis", null);
            report.put("comparison", Map.of("fixedNote", FIXED_NOTE));
        }
        report.put("hypothesis", rev.get("rootCauseHypothesis"));
        report.put("proposedAction", rev.get("proposedAction"));
        report.put("businessImpactHypothesis", rev.get("businessImpactHypothesis"));
        report.put("ltvDrivers", rev.get("ltvDrivers"));
        // 7칸 근거: 근거 자료 목록과 같은 모양(내부 근거의 Case·지표·정책 참조, 외부 근거의 같은 점·다른 점·부작용·한계와 미확인)
        List<Map<String, Object>> cited = new ArrayList<>();
        for (Long id : db.queryForList("SELECT e.id FROM proposal_revision_citations c JOIN evidence_items e ON e.id=c.evidence_id "
                + "WHERE c.organization_id=? AND c.revision_id=? ORDER BY e.id", Long.class, org, rev.get("revisionId"))) {
            cited.add(evidenceItems.view(org, id));
        }
        report.put("evidence", cited);
        Integer maturation = db.queryForObject("SELECT outcome_maturation_days FROM organization_settings WHERE organization_id=?", Integer.class, org);
        report.put("metric", Map.of("code", action.get("metric_code"),
                "baseline", Map.of("from", approvedAsOf.minus(java.time.Duration.ofDays(period)).toString(), "to", approvedAsOf.toString()),
                "measurement", Map.of("from", measureFrom.toString(), "to", measureFrom.plus(java.time.Duration.ofDays(period)).toString()),
                "maturationDays", maturation));
        return report;
    }

    /** D57 자동 되돌림: 검수를 줄인 단계(2·3)에서 AI 초안 제안이 반려되면 1단계로 되돌리고 행위자 SYSTEM으로 남긴다. */
    private void revertReviewStageOnAiRejection(long org, long proposalId) {
        Integer stage = db.queryForList("SELECT report_review_stage FROM organization_settings WHERE organization_id=?", Integer.class, org)
                .stream().findFirst().orElse(null); // 설정 행이 없는 회사는 되돌릴 단계가 없다
        Integer ai = db.queryForObject("SELECT count(*) FROM improvement_proposal_revisions WHERE proposal_id=? AND origin='AI'", Integer.class, proposalId);
        if (stage != null && stage > 1 && ai != null && ai > 0) {
            db.update("UPDATE organization_settings SET report_review_stage=1 WHERE organization_id=?", org);
            db.update("INSERT INTO report_review_stage_changes(organization_id, from_stage, to_stage, reason, changed_by, actor_type) VALUES (?,?,1,?,NULL,'SYSTEM')",
                    org, stage, "AI 초안 제안 #" + proposalId + " 반려로 자동 되돌림");
        }
    }

    // ---------- 공통 ----------

    public Map<String, Object> proposalView(long org, long proposalId) {
        Map<String, Object> p = proposalRow(org, proposalId);
        Map<String, Object> rev = db.queryForMap("SELECT * FROM improvement_proposal_revisions WHERE organization_id=? AND proposal_id=? ORDER BY id DESC LIMIT 1", org, proposalId);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("proposalId", p.get("id"));
        v.put("issueId", p.get("issue_id"));
        v.put("status", p.get("status"));
        v.put("supersedesProposalId", p.get("supersedes_proposal_id"));
        v.put("approvalRequested", p.get("approval_requested_at") != null);
        // 화면이 자기 승인 금지를 서버와 같게 보이도록 요청한 사람을 싣는다(서버는 결정 때 다시 막음)
        v.put("approvalRequestedBy", p.get("approval_requested_by") == null ? null : p.get("approval_requested_by").toString());
        v.put("revisionId", rev.get("id"));
        v.put("revisionCount", db.queryForObject("SELECT count(*) FROM improvement_proposal_revisions WHERE proposal_id=?", Integer.class, proposalId));
        v.put("problem", rev.get("problem"));
        v.put("ltvDrivers", List.of((String[]) arrayOf(rev.get("ltv_drivers"))));
        v.put("businessImpactHypothesis", rev.get("business_impact_hypothesis"));
        v.put("metricCode", rev.get("metric_code"));
        v.put("impactAnalysisId", rev.get("impact_analysis_id"));
        List<Long> actions = db.queryForList("SELECT id FROM improvement_actions WHERE organization_id=? AND proposal_id=?", Long.class, org, proposalId);
        v.put("actionId", actions.isEmpty() ? null : actions.get(0));
        return v;
    }

    private void addRevision(long org, long proposalId, Content c, Long impactAnalysisId, long actorId) {
        addRevision(org, proposalId, c, impactAnalysisId, actorId, "HUMAN");
    }

    private long addRevision(long org, long proposalId, Content c, Long impactAnalysisId, long actorId, String origin) {
        return db.queryForObject("""
                INSERT INTO improvement_proposal_revisions(organization_id, proposal_id, origin, problem, scope, root_cause_hypothesis, proposed_action,
                    ltv_drivers, business_impact_hypothesis, metric_code, impact_analysis_id, created_by)
                VALUES (?,?,?,?,?,?,?,CAST(? AS varchar[]),?,?,?,?) RETURNING id""", Long.class, org, proposalId, origin, c.problem(), c.scope(), c.rootCauseHypothesis(),
                c.proposedAction(), "{" + String.join(",", c.ltvDrivers()) + "}", c.businessImpactHypothesis(), c.metricCode(), impactAnalysisId, actorId);
    }

    /** 근거 연결: 개정판이 인용한 근거 자료를 인용 표에 남긴다(같은 조직의 근거 자료만). */
    private void linkEvidence(long org, long revisionId, List<Long> evidenceIds) {
        for (Long e : evidenceIds == null ? List.<Long>of() : evidenceIds) {
            Integer ok = db.queryForObject("SELECT count(*) FROM evidence_items WHERE organization_id=? AND id=?", Integer.class, org, e);
            if (ok == null || ok == 0) bad("EVIDENCE_NOT_FOUND", "근거 자료 #" + e + "를 찾을 수 없습니다.");
            db.update("INSERT INTO proposal_revision_citations(organization_id, revision_id, evidence_id) VALUES (?,?,?)", org, revisionId, e);
        }
    }

    private void checkImpact(long org, long issueId, Long impactAnalysisId) {
        if (impactAnalysisId == null) return;
        Integer ok = db.queryForObject("SELECT count(*) FROM issue_value_impacts WHERE organization_id=? AND id=? AND issue_id=?", Integer.class, org, impactAnalysisId, issueId);
        if (ok == null || ok == 0) conflict("IMPACT_ANALYSIS_MISMATCH", "이 Issue의 영향 분석을 골라야 합니다.");
    }

    private static void validate(Content c) {
        if (c == null || blank(c.problem()) || blank(c.scope()) || blank(c.rootCauseHypothesis()) || blank(c.proposedAction())
                || blank(c.businessImpactHypothesis())) bad("PROPOSAL_FIELDS_REQUIRED", "문제점·범위·원인 가설·해결안·사업 영향 가설이 필요합니다.");
        if (c.ltvDrivers() == null || c.ltvDrivers().isEmpty() || !DRIVERS.containsAll(c.ltvDrivers())) bad("INVALID_LTV_DRIVER", "LTV 영향 요소 값이 올바르지 않습니다.");
        if (!METRICS.contains(c.metricCode())) bad("INVALID_METRIC_CODE", "지표 코드가 올바르지 않습니다.");
    }

    private long latestRevision(long org, long proposalId) {
        return db.queryForObject("SELECT max(id) FROM improvement_proposal_revisions WHERE organization_id=? AND proposal_id=?", Long.class, org, proposalId);
    }

    private int validEvidence(long org, long issueId) {
        Integer n = db.queryForObject("SELECT count(*) FROM (" + VocService.CURRENT_VALUES + """
                ) cv JOIN issue_observation_links l ON l.observation_id=cv.id AND l.organization_id=cv.organization_id
                JOIN issues i ON i.id=l.issue_id AND i.organization_id=l.organization_id
                WHERE l.organization_id=? AND l.issue_id=? AND NOT cv.dismissed AND cv.subject_type=i.subject_type AND cv.attribute=i.attribute
                """, Integer.class, org, issueId);
        // 직원이 확인한 흐름 메시지 뒤 문의도 근거(부록 B-8 "기존 개선 계보 연결 첫 구현")
        Integer inquiries = db.queryForObject("SELECT count(*) FROM issue_inquiry_links WHERE organization_id=? AND issue_id=?", Integer.class, org, issueId);
        return (n == null ? 0 : n) + (inquiries == null ? 0 : inquiries);
    }

    private Map<String, Object> issueRow(long org, long issueId) {
        List<Map<String, Object>> rows = db.queryForList("SELECT id, status, product_id FROM issues WHERE organization_id=? AND id=?", org, issueId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Issue를 찾을 수 없습니다.");
        return rows.get(0);
    }

    private Map<String, Object> proposalRow(long org, long proposalId) {
        List<Map<String, Object>> rows = db.queryForList("SELECT * FROM improvement_proposals WHERE organization_id=? AND id=?", org, proposalId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "제안을 찾을 수 없습니다.");
        return rows.get(0);
    }

    /** 설정 행이 없는 회사(합성 회사 등)는 열 기본값(꺼짐)으로 본다. */
    public boolean plannerCanApprove(long org) {
        return db.queryForList("SELECT planner_can_approve_improvements FROM organization_settings WHERE organization_id=?", Boolean.class, org)
                .stream().findFirst().orElse(false);
    }

    private Actor member(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) deny("조직 구성원 권한이 없습니다.");
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    private static Object arrayOf(Object sqlArray) {
        try {
            return sqlArray == null ? new String[0] : ((java.sql.Array) sqlArray).getArray();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant time(String value, String name) {
        if (blank(value)) bad("AS_OF_REQUIRED", name + "가 필요합니다.");
        try {
            Instant t = OffsetDateTime.parse(value).toInstant();
            if (t.isAfter(Instant.now())) bad("AS_OF_IN_FUTURE", name + "는 지금보다 늦을 수 없습니다.");
            return t;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AS_OF", name + " 형식이 올바르지 않습니다.");
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static void bad(String code, String message) {
        throw new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    private static void conflict(String code, String message) {
        throw new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private static void deny(String message) {
        throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", message);
    }

    private String write(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
