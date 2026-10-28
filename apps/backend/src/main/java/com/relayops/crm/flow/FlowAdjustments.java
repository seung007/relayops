package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 흐름 기준 조정(흐름 파일 1번 ⑨ "문의 층"·"흐름 효과 층"). 측정값은 기존 흐름 결과(단계별 문의 비율·발송군 대 대조군 비교·수신 철회 멈춤)를 그대로 쓰고,
 * 새 추천 모델이나 문턱을 만들지 않는다: 문의가 있다는 것만으로 불만·자동 중단을 정하지 않고 사람이 제안·결정한다.
 * <ul>
 *   <li>문의 층: CS 팀장이 의견을 붙여 "1단계로 줄이기" 또는 "문구 A/B 시작"을 제안. 단계마다 접수 고객이 비교 최소 표본(30) 이상일 때만.</li>
 *   <li>흐름 효과 층: 마케팅 담당자가 검토를 부르면 시스템이 비교 결과로 판단: 표본 부족이면 관측 중, 차이 확인 안 됨 또는 발송군 수신 철회 멈춤 비율이
 *       대조군보다 높으면 "1단계로 줄이기" 제안(요청자 = 시스템).</li>
 *   <li>결정: 마케팅 담당자, 자기 요청은 결정하지 않음. 승인한 단계 수는 새 판으로 남겨 새 진입부터 적용, 문구는 기존 A/B로 시작(자동 승자 규칙 그대로).</li>
 * </ul>
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class FlowAdjustments {
    static final int MIN_ACCEPTED_PER_STEP = FlowResults.MIN_CLOSED_PER_GROUP;
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 흐름 효과 지표(발송군 대 대조군 비교·집단별 전환·효과 제안 근거). CS 팀장 보기에서는 basis 안 어디에 있어도 뺀다. */
    static final Set<String> EFFECT_KEYS = Set.of("comparison", "groups", "trigger");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FlowResults results;
    private final AbExperiments experiments;

    FlowAdjustments(JdbcTemplate db, TransactionTemplate tx, FlowResults results, AbExperiments experiments) {
        this.db = db;
        this.tx = tx;
        this.results = results;
        this.experiments = experiments;
    }

    public record StepSetting(int version, int stepCount) {}

    /** 지금 새 진입에 적용할 단계 수 판. 판이 없으면 처음 설계의 2단계(판 0). */
    public StepSetting stepSetting(long org) {
        return db.query("""
                SELECT version, step_count FROM crm_flow_step_settings WHERE organization_id = ? AND flow_key = ? ORDER BY version DESC LIMIT 1""",
                (rs, n) -> new StepSetting(rs.getInt(1), rs.getInt(2)), org, ConsumableFlowService.FLOW).stream().findFirst()
                .orElse(new StepSetting(0, 2));
    }

    /** 검토 카드: 단계별 문의 비율(표본 충족 여부), 비교 결과, 수신 철회 멈춤, 지금 판, 열린 제안. 팀장에게는 문의 쪽만. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> review(long org, boolean inquiryOnly, Instant now) {
        Map<String, Object> measured = results.results(org, now);
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("dataKind", "FAKE");
        card.put("asOfAt", now.toString());
        List<Map<String, Object>> rates = (List<Map<String, Object>>) measured.get("inquiryRates");
        for (Map<String, Object> r : rates) r.put("sampleEnough", ((Number) r.get("acceptedCustomers")).intValue() >= MIN_ACCEPTED_PER_STEP);
        card.put("inquiryRates", rates);
        card.put("minimumAcceptedPerStep", MIN_ACCEPTED_PER_STEP);
        if (!inquiryOnly) {
            card.put("comparison", measured.get("comparison"));
            card.put("groups", measured.get("groups"));
        }
        StepSetting setting = stepSetting(org);
        card.put("stepSetting", Map.of("version", setting.version(), "stepCount", setting.stepCount()));
        card.put("open", list(org, "PROPOSED", inquiryOnly).stream().findFirst().orElse(null));
        return card;
    }

    public record Outcome(String status, Long adjustmentId) {}

    /** 문의 층 제안(CS 팀장). */
    @SuppressWarnings("unchecked")
    public Outcome proposeInquiry(long org, long userId, String changeKind, String variantTemplate, String note, Instant now) {
        String invalid = validChange(org, changeKind, variantTemplate);
        if (invalid != null) return new Outcome(invalid, null);
        // 지금 보내는 단계 중 하나라도 표본이 차야 제안한다(1단계 판으로 바뀐 뒤 옛 진입의 2단계는 보지 않음)
        Map<String, Object> card = review(org, true, now);
        List<Map<String, Object>> rates = (List<Map<String, Object>>) card.get("inquiryRates");
        int steps = stepSetting(org).stepCount();
        if (rates.stream().noneMatch(r -> ((Number) r.get("step")).intValue() <= steps && Boolean.TRUE.equals(r.get("sampleEnough")))) {
            return new Outcome("INSUFFICIENT_SAMPLE", null);
        }
        return insert(org, "INQUIRY", changeKind, variantTemplate, card, userId, note);
    }

    /** 흐름 효과 층: 비교 결과로 시스템이 제안. 표본 부족이면 관측 중, 효과가 확인되고 철회도 낮으면 제안 없음. */
    @SuppressWarnings("unchecked")
    public Outcome reviewEffect(long org, long computedBy, Instant now) {
        Map<String, Object> card = review(org, false, now);
        Map<String, Object> comparison = (Map<String, Object>) card.get("comparison");
        String status = (String) comparison.get("status");
        if ("INSUFFICIENT_SAMPLE".equals(status)) return new Outcome("OBSERVING", null);
        Map<String, Map<String, Object>> groups = (Map<String, Map<String, Object>>) card.get("groups");
        double treatmentStops = share(groups.get("TREATMENT"));
        double controlStops = share(groups.get("CONTROL"));
        boolean noDifference = "NO_CLEAR_DIFFERENCE".equals(status);
        boolean moreOptOut = treatmentStops > controlStops;
        if (!noDifference && !moreOptOut) return new Outcome("NO_PROPOSAL", null);
        if (stepSetting(org).stepCount() == 1) return new Outcome("ALREADY_ONE_STEP", null);
        card.put("trigger", Map.of("noClearDifference", noDifference, "treatmentConsentStopShare", treatmentStops, "controlConsentStopShare", controlStops,
                "computedBy", Long.toString(computedBy)));
        return insert(org, "EFFECT", "REDUCE_TO_ONE_STEP", null, card, null, null);
    }

    private static double share(Map<String, Object> group) {
        int assigned = ((Number) group.get("assigned")).intValue();
        return assigned == 0 ? 0 : ((Number) group.get("consent_stopped")).doubleValue() / assigned;
    }

    private String validChange(long org, String changeKind, String variantTemplate) {
        if ("REDUCE_TO_ONE_STEP".equals(changeKind)) return stepSetting(org).stepCount() == 1 ? "ALREADY_ONE_STEP" : null;
        if ("START_COPY_TEST".equals(changeKind)) return variantTemplate != null && AbExperiments.TEMPLATES.containsKey(variantTemplate) ? null : "INVALID_VARIANT";
        return "INVALID_CHANGE";
    }

    private Outcome insert(long org, String layer, String changeKind, String variantTemplate, Map<String, Object> basis, Long requestedBy, String note) {
        try {
            long id = db.queryForObject("""
                    INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, variant_template, basis, requested_by, requester_note)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?) RETURNING id""", Long.class, org, ConsumableFlowService.FLOW, layer, changeKind, variantTemplate,
                    JSON.writeValueAsString(basis), requestedBy, note);
            return new Outcome("PROPOSED", id);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return new Outcome("OPEN_PROPOSAL_EXISTS", null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public record Decided(String failure, Map<String, Object> view) {}

    /** 마케팅 담당자의 결정. 자기 요청은 결정하지 않는다. 승인하면 새 판(단계 수) 또는 A/B 시작을 같은 트랜잭션에서 남긴다. */
    public Decided decide(long org, long id, long userId, boolean approve, String reason, Instant now) {
        return tx.execute(status -> {
            Map<String, Object> row = db.queryForList("SELECT * FROM crm_flow_adjustments WHERE organization_id = ? AND id = ? FOR UPDATE", org, id)
                    .stream().findFirst().orElse(null);
            if (row == null) return new Decided("NOT_FOUND", null);
            if (!"PROPOSED".equals(row.get("status"))) return new Decided("ALREADY_DECIDED", null);
            if (row.get("requested_by") != null && ((Number) row.get("requested_by")).longValue() == userId) return new Decided("SELF_DECISION_FORBIDDEN", null);
            Map<String, Object> applied = new LinkedHashMap<>();
            String next = "REJECTED";
            if (approve) {
                String kind = (String) row.get("change_kind");
                if ("REDUCE_TO_ONE_STEP".equals(kind)) {
                    StepSetting current = stepSetting(org);
                    if (current.stepCount() == 1) {
                        next = "STALE";
                    } else {
                        int version = current.version() + 1;
                        db.update("INSERT INTO crm_flow_step_settings(organization_id, flow_key, version, step_count, adjustment_id) VALUES (?, ?, ?, 1, ?)",
                                org, ConsumableFlowService.FLOW, version, id);
                        applied.put("stepSettingVersion", version);
                        applied.put("stepCount", 1);
                        applied.put("appliesTo", "NEW_ENROLLMENTS");
                        next = "APPROVED";
                    }
                } else {
                    AbExperiments.Started started = experiments.start(org, (String) row.get("variant_template"), null,
                            "흐름 조정 제안 " + id + ": " + reason, userId, now);
                    if (started.failure() != null) return new Decided(started.failure(), null);
                    applied.put("experimentId", Long.toString(started.id()));
                    applied.put("appliesTo", "NEW_ENROLLMENTS_IN_TREATMENT");
                    next = "APPROVED";
                }
            }
            try {
                db.update("""
                        UPDATE crm_flow_adjustments SET status = ?, decided_by = ?, decision_reason = ?, decided_at = ?, applied = ?::jsonb
                        WHERE organization_id = ? AND id = ?""", next, userId, reason, Timestamp.from(now),
                        applied.isEmpty() ? null : JSON.writeValueAsString(applied), org, id);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            db.update("""
                    INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                    VALUES (?, 'FLOW_ADJUSTMENT', ?, ?, 'USER', ?, ?)""", org, id, "FLOW_ADJUSTMENT_" + next, userId,
                    reason.substring(0, Math.min(300, reason.length())));
            return new Decided(null, list(org, null).stream().filter(v -> v.get("id").equals(Long.toString(id))).findFirst().orElseThrow());
        });
    }

    public List<Map<String, Object>> list(long org, String status) {
        return list(org, status, false);
    }

    /** inquiryOnly(CS 팀장)면 각 제안의 basis에서 흐름 효과 지표를 중첩된 곳까지 뺀다. */
    public List<Map<String, Object>> list(long org, String status, boolean inquiryOnly) {
        return db.query("""
                SELECT a.*, ru.display_name AS requester, du.display_name AS decider FROM crm_flow_adjustments a
                LEFT JOIN users ru ON ru.id = a.requested_by LEFT JOIN users du ON du.id = a.decided_by
                WHERE a.organization_id = ? AND (CAST(? AS text) IS NULL OR a.status = ?) ORDER BY a.id DESC LIMIT 50""", (rs, n) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", Long.toString(rs.getLong("id")));
            v.put("layer", rs.getString("layer"));
            v.put("changeKind", rs.getString("change_kind"));
            v.put("variantTemplate", rs.getString("variant_template"));
            v.put("status", rs.getString("status"));
            long requestedBy = rs.getLong("requested_by");
            v.put("requestedBy", rs.wasNull() ? null : Long.toString(requestedBy));
            v.put("requester", rs.getString("requester") == null ? "시스템" : rs.getString("requester"));
            v.put("requesterNote", rs.getString("requester_note"));
            v.put("decider", rs.getString("decider"));
            v.put("decisionReason", rs.getString("decision_reason"));
            v.put("decidedAt", rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant().toString());
            v.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            try {
                JsonNode basis = JSON.readTree(rs.getString("basis"));
                if (inquiryOnly) withoutEffect(basis);
                v.put("basis", basis);
                v.put("applied", rs.getString("applied") == null ? null : JSON.readTree(rs.getString("applied")));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            return v;
        }, org, status, status);
    }

    private static void withoutEffect(JsonNode node) {
        if (node instanceof ObjectNode object) object.remove(EFFECT_KEYS);
        for (JsonNode child : node) withoutEffect(child);
    }
}
