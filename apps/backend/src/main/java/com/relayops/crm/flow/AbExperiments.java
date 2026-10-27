package com.relayops.crm.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 소모품 흐름의 문구 A/B(설계서 2부 5장 "문구·혜택 A/B", D20·D29). 발송군 안에서만 고객 해시로 변형을 정하고, 표본은 실험 안 고객의 첫 진입 1건.
 * 판정은 하루 흐름 실행이 끝날 때 한 번(상태 실행 뒤), 귀속 기간이 닫힌 표본만 센다. 승자·기한 종료 선택은 새 기본 문구 판으로 발행하고 새 진입에만 쓴다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class AbExperiments {
    public static final String BASE_TEMPLATE = "CONSUMABLE_REORDER_V1";
    /** 고를 수 있는 일반 문구. 사과형 문구는 고객 상태 조건으로 정해지며 실험 변형이 아니다. */
    static final Map<String, String> TEMPLATES = Map.of(
            "CONSUMABLE_REORDER_V1", "쓰시던 상품을 다시 주문하실 때가 되어 알려 드려요.",
            "CONSUMABLE_REORDER_REMINDER_V1", "쓰시던 상품이 곧 떨어질 때예요. 필요하시면 지금 다시 주문해 두세요.");
    static final int DEFAULT_RECRUIT_DAYS = 14;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate db;

    public AbExperiments(JdbcTemplate db) {
        this.db = db;
    }

    /** 새 진입에 고정할 문구. variant가 있으면 실험 표본(또는 같은 고객의 다음 진입). */
    record Assignment(String templateKey, int messageVersion, Long experimentId, String variant, boolean sample) {}

    record Running(long id, Instant startedAt, Instant recruitUntil) {}

    record MessageDefault(int version, String templateKey) {}

    MessageDefault messageDefault(long organizationId) {
        return db.query("""
                SELECT version, template_key FROM crm_flow_message_versions WHERE organization_id = ? AND flow_key = ? ORDER BY version DESC LIMIT 1""",
                (rs, n) -> new MessageDefault(rs.getInt("version"), rs.getString("template_key")), organizationId, ConsumableFlowService.FLOW)
                .stream().findFirst().orElse(new MessageDefault(0, BASE_TEMPLATE));
    }

    Optional<Running> running(long organizationId) {
        return db.query("SELECT id, started_at, recruit_until FROM ab_experiments WHERE organization_id = ? AND flow_key = ? AND status = 'RUNNING'",
                (rs, n) -> new Running(rs.getLong("id"), rs.getTimestamp("started_at").toInstant(), rs.getTimestamp("recruit_until").toInstant()),
                organizationId, ConsumableFlowService.FLOW).stream().findFirst();
    }

    static String variant(long organizationId, long experimentId, long customerId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(("ab:" + organizationId + ":" + experimentId + ":" + customerId)
                    .getBytes(StandardCharsets.UTF_8));
            return Long.remainderUnsigned(ByteBuffer.wrap(digest, 0, 8).getLong(), 2) == 0 ? "A" : "B";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 발송군 새 진입의 문구. 진행 중 실험의 모집 기간 안이면 변형, 아니면 지금 기본 문구 판. 고객 잠금 안에서 부른다. */
    Assignment assign(long organizationId, long customerId, Instant enrolledAt) {
        MessageDefault current = messageDefault(organizationId);
        Optional<Running> experiment = running(organizationId);
        if (experiment.isEmpty() || enrolledAt.isBefore(experiment.get().startedAt()) || !enrolledAt.isBefore(experiment.get().recruitUntil())) {
            return new Assignment(current.templateKey(), current.version(), null, null, false);
        }
        long id = experiment.get().id();
        String variant = variant(organizationId, id, customerId);
        String template = db.queryForObject("SELECT template_key FROM ab_variants WHERE experiment_id = ? AND variant_key = ?", String.class, id, variant);
        boolean sampled = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM crm_flow_enrollments WHERE organization_id = ? AND ab_experiment_id = ? AND customer_id = ? AND ab_sample)""",
                Boolean.class, organizationId, id, customerId));
        return new Assignment(template, current.version(), id, variant, !sampled);
    }

    public record Started(Long id, String failure) {}

    public Started start(long organizationId, String variantBTemplate, Integer recruitDays, String reason, long userId, Instant now) {
        MessageDefault current = messageDefault(organizationId);
        if (variantBTemplate == null || !TEMPLATES.containsKey(variantBTemplate) || variantBTemplate.equals(current.templateKey())) {
            return new Started(null, "INVALID_VARIANT");
        }
        int days = recruitDays == null ? DEFAULT_RECRUIT_DAYS : recruitDays;
        if (days < 1 || days > 90) return new Started(null, "INVALID_RECRUIT_DAYS");
        if (running(organizationId).isPresent()) return new Started(null, "EXPERIMENT_ALREADY_RUNNING");
        try {
            long id = db.queryForObject("""
                    INSERT INTO ab_experiments(organization_id, flow_key, recruit_days, started_at, recruit_until, reason, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class, organizationId, ConsumableFlowService.FLOW, days, Timestamp.from(now),
                    Timestamp.from(now.plus(Duration.ofDays(days))), reason, userId);
            db.update("INSERT INTO ab_variants(organization_id, experiment_id, variant_key, template_key) VALUES (?, ?, 'A', ?), (?, ?, 'B', ?)",
                    organizationId, id, current.templateKey(), organizationId, id, variantBTemplate);
            return new Started(id, null);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return new Started(null, "EXPERIMENT_ALREADY_RUNNING");
        }
    }

    /** 변형별 표본: 배정 고객, 귀속 기간이 닫힌 고객, 그중 같은 상품 유효 재구매 고객(흐름 결과와 같은 전환 정의). */
    record VariantCounts(int assigned, int closed, int conversions) {
        int observing() {
            return assigned - closed;
        }
    }

    Map<String, VariantCounts> counts(long organizationId, long experimentId, Instant now) {
        Map<String, VariantCounts> out = new LinkedHashMap<>();
        for (String variant : new String[]{"A", "B"}) {
            out.put(variant, db.queryForObject("""
                    WITH e AS (
                        SELECT e.*, (e.measure_end_at <= ?) AS closed FROM crm_flow_enrollments e
                        WHERE e.organization_id = ? AND e.ab_experiment_id = ? AND e.ab_variant = ? AND e.ab_sample),
                    valid AS (
                        SELECT o.customer_id, oi.product_id, oi.id AS line_id, o.ordered_at
                        FROM order_items oi JOIN orders o ON o.id = oi.order_id AND o.organization_id = oi.organization_id
                        LEFT JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                        LEFT JOIN order_returns r ON r.order_id = o.id AND r.organization_id = o.organization_id
                        WHERE o.organization_id = ? AND o.status = 'PAID' AND COALESCE(p.status, 'PAID') = 'PAID' AND r.refunded_at IS NULL
                          AND oi.status = 'ACTIVE' AND oi.product_id IS NOT NULL)
                    SELECT count(*) AS assigned, count(*) FILTER (WHERE closed) AS closed,
                           count(*) FILTER (WHERE closed AND EXISTS (SELECT 1 FROM valid v WHERE v.customer_id = e.customer_id AND v.product_id = e.product_id
                                 AND v.line_id <> e.base_line_id AND v.ordered_at >= e.enrolled_at AND v.ordered_at < e.measure_end_at)) AS conversions
                    FROM e""", (rs, n) -> new VariantCounts(rs.getInt("assigned"), rs.getInt("closed"), rs.getInt("conversions")),
                    Timestamp.from(now), organizationId, experimentId, variant, organizationId));
        }
        return out;
    }

    record Observation(Map<String, VariantCounts> counts, boolean last, AbStatistics.Judgement judgement) {}

    Observation observe(long organizationId, long experimentId, Instant recruitUntil, String defaultVariant, Instant now) {
        Map<String, VariantCounts> counts = counts(organizationId, experimentId, now);
        boolean last = !now.isBefore(recruitUntil) && counts.values().stream().allMatch(c -> c.observing() == 0);
        VariantCounts a = counts.get("A");
        VariantCounts b = counts.get("B");
        AbStatistics.Judgement judgement = AbStatistics.judge(new AbStatistics.Counts(a.closed(), a.conversions()),
                new AbStatistics.Counts(b.closed(), b.conversions()), last, defaultVariant);
        return new Observation(counts, last, judgement);
    }

    /** 하루 흐름 실행이 끝날 때 한 번. 진행 중 실험을 판정하고, 최종이면 판정 행·새 기본 문구 판을 쓴다. */
    public void decideRunning(long organizationId, Long jobRunId, Instant now) {
        for (Map<String, Object> row : db.queryForList("""
                SELECT id, recruit_until, default_variant FROM ab_experiments WHERE organization_id = ? AND status = 'RUNNING' FOR UPDATE""", organizationId)) {
            long id = ((Number) row.get("id")).longValue();
            Observation observation = observe(organizationId, id, ((Timestamp) row.get("recruit_until")).toInstant(), (String) row.get("default_variant"), now);
            String observed = json(view(observation));
            AbStatistics.Judgement j = observation.judgement();
            if (j.kind() == AbStatistics.Kind.CONTINUE) {
                db.update("UPDATE ab_experiments SET last_evaluated_at = ?, last_observation = ?::jsonb, row_version = row_version + 1 WHERE id = ?",
                        Timestamp.from(now), observed, id);
                continue;
            }
            String template = j.winner() == null ? null
                    : db.queryForObject("SELECT template_key FROM ab_variants WHERE experiment_id = ? AND variant_key = ?", String.class, id, j.winner());
            long decision = db.queryForObject("""
                    INSERT INTO ab_decisions(organization_id, experiment_id, kind, winner_variant, template_key, win_probability_b, overlap, observation, reason,
                        job_run_id, decided_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?) RETURNING id""", Long.class,
                    organizationId, id, j.kind().name(), j.winner(), template, j.winProbabilityB(), j.overlap(), observed, j.reason(), jobRunId,
                    Timestamp.from(now));
            db.update("""
                    UPDATE ab_experiments SET status = 'DECIDED', decided_at = ?, last_evaluated_at = ?, last_observation = ?::jsonb, row_version = row_version + 1
                    WHERE id = ?""", Timestamp.from(now), Timestamp.from(now), observed, id);
            MessageDefault current = messageDefault(organizationId);
            if (template != null && !template.equals(current.templateKey())) {
                db.update("""
                        INSERT INTO crm_flow_message_versions(organization_id, flow_key, version, template_key, decision_id) VALUES (?, ?, ?, ?, ?)""",
                        organizationId, ConsumableFlowService.FLOW, current.version() + 1, template, decision);
            }
        }
    }

    static Map<String, Object> view(Observation observation) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> variants = new ArrayList<>();
        observation.counts().forEach((key, c) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("variant", key);
            v.put("assignedCustomers", c.assigned());
            v.put("closedCustomers", c.closed());
            v.put("observingCustomers", c.observing());
            v.put("conversions", c.conversions());
            v.put("conversionRate", c.closed() == 0 ? null : (double) c.conversions() / c.closed());
            variants.add(v);
        });
        AbStatistics.Judgement j = observation.judgement();
        out.put("variants", variants);
        out.put("final", observation.last());
        out.put("kind", j.kind().name());
        out.put("winner", j.winner());
        out.put("winProbabilityB", j.winProbabilityB());
        out.put("overlap", j.overlap());
        out.put("reason", j.reason());
        return out;
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 화면용: 실험·변형·최종 판정 또는 지금 관측(판정 전). */
    public Optional<Map<String, Object>> experiment(long organizationId, long id, Instant now) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT id, flow_key, status, default_variant, recruit_days, started_at, recruit_until, reason, last_evaluated_at, decided_at
                FROM ab_experiments WHERE organization_id = ? AND id = ?""", organizationId, id);
        if (rows.isEmpty()) return Optional.empty();
        Map<String, Object> row = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", Long.toString(id));
        out.put("flowKey", row.get("flow_key"));
        out.put("status", row.get("status"));
        out.put("defaultVariant", row.get("default_variant"));
        out.put("recruitDays", row.get("recruit_days"));
        out.put("startedAt", ((Timestamp) row.get("started_at")).toInstant().toString());
        out.put("recruitUntil", ((Timestamp) row.get("recruit_until")).toInstant().toString());
        out.put("reason", row.get("reason"));
        out.put("dataKind", "FAKE");
        out.put("variants", db.query("SELECT variant_key, template_key FROM ab_variants WHERE experiment_id = ? ORDER BY variant_key", (rs, n) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("variant", rs.getString("variant_key"));
            v.put("templateKey", rs.getString("template_key"));
            v.put("preview", TEMPLATES.get(rs.getString("template_key")));
            return v;
        }, id));
        List<Map<String, Object>> decision = db.queryForList("""
                SELECT kind, winner_variant, template_key, win_probability_b, overlap, observation::text AS observation, reason, decided_at
                FROM ab_decisions WHERE experiment_id = ?""", id);
        if (!decision.isEmpty()) {
            Map<String, Object> d = decision.get(0);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", d.get("kind"));
            view.put("winner", d.get("winner_variant"));
            view.put("templateKey", d.get("template_key"));
            view.put("winProbabilityB", d.get("win_probability_b"));
            view.put("overlap", d.get("overlap"));
            view.put("reason", d.get("reason"));
            view.put("decidedAt", ((Timestamp) d.get("decided_at")).toInstant().toString());
            try {
                view.put("observation", JSON.readValue((String) d.get("observation"), Map.class));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            out.put("decision", view);
        } else {
            out.put("observation", view(observe(organizationId, id, ((Timestamp) row.get("recruit_until")).toInstant(), (String) row.get("default_variant"), now)));
        }
        MessageDefault current = messageDefault(organizationId);
        out.put("currentDefault", Map.of("version", current.version(), "templateKey", current.templateKey()));
        return Optional.of(out);
    }

    public List<Map<String, Object>> list(long organizationId) {
        return db.query("""
                SELECT e.id, e.status, e.started_at, e.recruit_until, d.kind, d.winner_variant FROM ab_experiments e
                LEFT JOIN ab_decisions d ON d.experiment_id = e.id WHERE e.organization_id = ? ORDER BY e.id DESC LIMIT 50""", (rs, n) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", Long.toString(rs.getLong("id")));
            v.put("status", rs.getString("status"));
            v.put("startedAt", rs.getTimestamp("started_at").toInstant().toString());
            v.put("recruitUntil", rs.getTimestamp("recruit_until").toInstant().toString());
            v.put("decisionKind", rs.getString("kind"));
            v.put("winner", rs.getString("winner_variant"));
            return v;
        }, organizationId);
    }
}
