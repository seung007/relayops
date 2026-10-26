package com.relayops.issue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.voc.VocAxes;
import com.relayops.voc.VocService;
import com.relayops.voc.VocTaxonomy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 반복 문제 후보와 사람 검토(구현 단계 3, 설계 v6 D27~D33, CONTRACTS 10.2). 후보는 규칙으로만 만든다(AI 없음).
 * Gemini 확인용 측정 전이라 탐지 성능을 주장하지 않는다(ADR-056).
 */
@Service
public class IssueService {
    static final Set<String> OPEN = Set.of("CANDIDATE", "CONFIRMED");
    static final Set<String> PRODUCT_SUBJECTS = Set.of("PRODUCT", "PACKAGING");
    static final Map<String, String> RULE_LABEL = Map.of("REPEAT", "반복", "SURGE", "급증", "HIGH_SEVERITY", "고위험");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CdpService cdp;
    private final VocAxes axes;
    private final ObjectMapper json;
    private final VocService voc;
    private final VocTaxonomy taxonomy;

    public IssueService(JdbcTemplate db, TransactionTemplate tx, CdpService cdp, VocAxes axes, ObjectMapper json, VocService voc,
                        VocTaxonomy taxonomy) {
        this.db = db;
        this.tx = tx;
        this.cdp = cdp;
        this.axes = axes;
        this.json = json;
        this.voc = voc;
        this.taxonomy = taxonomy;
    }

    /** 규칙 설정(D29). */
    public record Rules(int window, int productRepeatDays, int repeatSources, int repeatCustomers, int baselineWeeks,
                        double baselineProbability, int surgeDays, int surgeSources, int surgeCustomers, double surgeMultiplier,
                        int surgeCompareWeeks, int highSources, int criticalSources) {}

    /** 근거 후보 조각 하나(현재 값 기준). */
    record Evidence(long observationId, long sourceId, Instant occurredAt, String subject, String attribute, Long productId,
                    long customer, String severity, boolean raisedHigh, boolean critical) {}

    record Key(String subject, String attribute, Long productId) {}

    /** 키별 판정 결과. */
    record Hit(Key key, List<String> rules, List<Evidence> evidence, int sources, int customers) {}

    Rules rules(long org) {
        return db.queryForObject("""
                SELECT issue_window_days, issue_product_repeat_days, issue_repeat_sources, issue_repeat_customers, issue_baseline_weeks,
                       issue_baseline_probability, issue_surge_days, issue_surge_sources, issue_surge_customers, issue_surge_multiplier,
                       issue_surge_compare_weeks, issue_high_sources, issue_critical_sources
                FROM organization_settings WHERE organization_id=?""", (rs, n) -> new Rules(rs.getInt(1), rs.getInt(2), rs.getInt(3),
                rs.getInt(4), rs.getInt(5), rs.getDouble(6), rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getDouble(10), rs.getInt(11),
                rs.getInt(12), rs.getInt(13)), org);
    }

    /** 탐지(D30): asOf 필수. preview거나 마지막 저장 asOf보다 이르면 저장하지 않는다. */
    public Map<String, Object> detect(long org, long actorId, String asOfText, boolean preview) {
        Actor actor = member(org, actorId);
        requireDecider(actor, "탐지");
        Instant asOf = parseAsOf(asOfText);
        return tx.execute(status -> {
            cdp.lockOrganization(org);
            Instant cutoff = Instant.now();
            Timestamp last = db.queryForObject("SELECT max(as_of) FROM issue_detection_runs WHERE organization_id=?", Timestamp.class, org);
            Instant lastSaved = last == null ? null : last.toInstant();
            boolean save = !preview && (lastSaved == null || !asOf.isBefore(lastSaved));
            Rules rules = rules(org);
            List<Hit> hits = evaluate(org, asOf, cutoff, rules);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("asOf", asOf.toString());
            view.put("preview", !save);
            if (!save && !preview) view.put("previewReason", "AS_OF_BEFORE_LAST_SAVED");
            List<Map<String, Object>> items = new ArrayList<>();
            Long runId = null;
            if (save) {
                Map<String, Object> summary = Map.of("hits", hits.size());
                runId = db.queryForObject("""
                        INSERT INTO issue_detection_runs(organization_id, as_of, cutoff, requested_by, rule_settings, result)
                        VALUES (?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb)) RETURNING id""", Long.class,
                        org, Timestamp.from(asOf), Timestamp.from(cutoff), actorId, write(rules), write(summary));
            }
            for (Hit hit : hits) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("subjectType", hit.key().subject());
                item.put("attribute", hit.key().attribute());
                item.put("productId", hit.key().productId());
                item.put("rules", hit.rules());
                item.put("sourceCount", hit.sources());
                item.put("customerCount", hit.customers());
                if (save) {
                    Long open = openIssue(org, hit.key());
                    boolean created = open == null;
                    long issueId = created ? createIssue(org, hit, runId, actorId) : open;
                    for (Evidence e : hit.evidence()) {
                        db.update("""
                                INSERT INTO issue_observation_links(organization_id, issue_id, observation_id, source_id, run_id)
                                VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING""", org, issueId, e.observationId(), e.sourceId(), runId);
                    }
                    db.update("""
                            INSERT INTO issue_detection_hits(organization_id, run_id, issue_id, rules, source_count, customer_count, created)
                            VALUES (?,?,?,CAST(? AS varchar[]),?,?,?)""", org, runId, issueId, pgArray(hit.rules()),
                            hit.sources(), hit.customers(), created);
                    item.put("issueId", issueId);
                    item.put("created", created);
                }
                items.add(item);
            }
            view.put("runId", runId);
            view.put("items", items);
            return view;
        });
    }

    /**
     * 과거 탐지 실행의 재계산(D30, AC-VOC-23): 그 실행의 asOf·기록 시점·규칙 설정으로 다시 판정해 저장된 결과와 비교한다.
     * 읽기 전용이며 Issue·링크를 바꾸지 않는다. 그 사이 교정·새 원천이 있어도 기록 시점 이후 것은 보지 않는다.
     */
    public Map<String, Object> recalculate(long org, long actorId, long runId) {
        requireDecider(member(org, actorId), "재계산");
        List<Map<String, Object>> runs = db.queryForList("SELECT as_of, cutoff, rule_settings::text AS rules FROM issue_detection_runs WHERE organization_id=? AND id=?", org, runId);
        if (runs.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "탐지 실행을 찾을 수 없습니다.");
        Instant asOf = ((Timestamp) runs.get(0).get("as_of")).toInstant();
        Instant cutoff = ((Timestamp) runs.get(0).get("cutoff")).toInstant();
        Rules rules;
        try {
            rules = json.readValue((String) runs.get(0).get("rules"), Rules.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Map<Key, Map<String, Object>> stored = new HashMap<>();
        db.query("""
                SELECT i.subject_type, i.attribute, i.product_id, h.rules, h.source_count, h.customer_count FROM issue_detection_hits h
                JOIN issues i ON i.id=h.issue_id WHERE h.organization_id=? AND h.run_id=?""", rs -> {
            long p = rs.getLong(3);
            Long product = rs.wasNull() ? null : p;
            Key key = new Key(rs.getString(1), rs.getString(2), product);
            stored.put(key, Map.of("rules", List.of((String[]) rs.getArray(4).getArray()), "sourceCount", rs.getInt(5), "customerCount", rs.getInt(6)));
        }, org, runId);
        List<Map<String, Object>> items = new ArrayList<>();
        boolean same = true;
        Set<Key> seen = new HashSet<>();
        for (Hit hit : evaluate(org, asOf, cutoff, rules)) {
            seen.add(hit.key());
            Map<String, Object> original = stored.get(hit.key());
            boolean equal = original != null && original.get("rules").equals(hit.rules())
                    && original.get("sourceCount").equals(hit.sources()) && original.get("customerCount").equals(hit.customers());
            same &= equal;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("subjectType", hit.key().subject());
            item.put("attribute", hit.key().attribute());
            item.put("productId", hit.key().productId());
            item.put("rules", hit.rules());
            item.put("sourceCount", hit.sources());
            item.put("customerCount", hit.customers());
            item.put("original", original);
            item.put("same", equal);
            items.add(item);
        }
        for (var e : stored.entrySet()) {
            if (seen.contains(e.getKey())) continue;
            same = false;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("subjectType", e.getKey().subject());
            item.put("attribute", e.getKey().attribute());
            item.put("productId", e.getKey().productId());
            item.put("rules", List.of());
            item.put("original", e.getValue());
            item.put("same", false);
            items.add(item);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("runId", runId);
        view.put("asOf", asOf.toString());
        view.put("cutoff", cutoff.toString());
        view.put("same", same);
        view.put("items", items);
        return view;
    }

    /**
     * D32 지표: 근거 중 RelayOps 상담(Case) 원천의 고객 해결 확인 비율과 "관련 재문의"(고객이 그 종료 Case에서 이어 연 새 Case, 종료 뒤 7일 안) 비율.
     * M-12(사람이 같은 문제를 확인한 비율)와 다른 값이다.
     */
    Map<String, Object> resolution(long org, long issueId) {
        Map<String, Object> r = db.queryForMap("""
                WITH cases AS (
                  SELECT DISTINCT c.id, c.status, c.resolution_outcome,
                         (SELECT max(h.created_at) FROM conversation_status_history h WHERE h.conversation_id=c.id AND h.to_status='CLOSED') AS closed_at
                  FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id
                  JOIN conversations c ON c.id=s.conversation_id AND c.organization_id=s.organization_id
                  WHERE l.organization_id=? AND l.issue_id=?)
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE status='CLOSED') AS closed,
                       count(*) FILTER (WHERE resolution_outcome='CONFIRMED_RESOLVED') AS confirmed,
                       count(*) FILTER (WHERE status='CLOSED' AND EXISTS (SELECT 1 FROM conversations n WHERE n.related_conversation_id=cases.id
                                        AND n.created_at <= cases.closed_at + interval '7 days')) AS recontacts
                FROM cases""", org, issueId);
        int total = ((Number) r.get("total")).intValue(), closed = ((Number) r.get("closed")).intValue();
        int confirmed = ((Number) r.get("confirmed")).intValue(), recontacts = ((Number) r.get("recontacts")).intValue();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("relayopsCases", total);
        v.put("closedCases", closed);
        v.put("confirmedResolved", confirmed);
        v.put("resolvedRate", closed == 0 ? null : Math.round(confirmed * 1000.0 / closed) / 1000.0);
        v.put("recontacts", recontacts);
        v.put("recontactRate", closed == 0 ? null : Math.round(recontacts * 1000.0 / closed) / 1000.0);
        v.put("note", "사람이 같은 문제를 확인한 비율(M-12)과 다른 값");
        return v;
    }

    /** 규칙 판정(결정론). 저장하지 않는다. */
    List<Hit> evaluate(long org, Instant asOf, Instant cutoff, Rules rules) {
        Instant from = asOf.minus(Duration.ofDays(Math.max(rules.productRepeatDays(),
                Math.max(rules.window() + rules.baselineWeeks() * 7L, rules.surgeDays() + rules.surgeCompareWeeks() * 7L))));
        List<Evidence> all = load(org, from, asOf, cutoff);
        Map<Key, Instant> decided = decidedKeys(org, cutoff);
        Map<Key, List<Evidence>> byKey = new TreeMap<>(Comparator.comparing(Key::subject).thenComparing(Key::attribute)
                .thenComparing(k -> k.productId() == null ? -1L : k.productId()));
        for (Evidence e : all) {
            Key key = new Key(e.subject(), e.attribute(), PRODUCT_SUBJECTS.contains(e.subject()) ? e.productId() : null);
            Instant after = decided.get(key);
            if (after != null && !e.occurredAt().isAfter(after)) continue; // 반려·종결 키는 결정 뒤 원천만(D30)
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }
        List<Hit> hits = new ArrayList<>();
        for (var entry : byKey.entrySet()) {
            Key key = entry.getKey();
            List<Evidence> ev = entry.getValue();
            boolean productUnknown = PRODUCT_SUBJECTS.contains(key.subject()) && key.productId() == null;
            List<String> fired = new ArrayList<>();
            List<Evidence> used = new ArrayList<>();
            // REPEAT
            if (!productUnknown) {
                if (key.productId() != null) {
                    List<Evidence> w = within(ev, asOf, rules.productRepeatDays());
                    if (sources(w) >= rules.repeatSources() && customers(w) >= rules.repeatCustomers()) { fired.add("REPEAT"); used.addAll(w); }
                } else {
                    List<Evidence> w = within(ev, asOf, rules.window());
                    Instant baseEnd = asOf.minus(Duration.ofDays(rules.window()));
                    long baseSources = sources(ev.stream().filter(e -> e.occurredAt().isAfter(baseEnd.minus(Duration.ofDays(rules.baselineWeeks() * 7L)))
                            && !e.occurredAt().isAfter(baseEnd)).toList());
                    double lambda = baseSources / (rules.baselineWeeks() * 7.0) * rules.window();
                    int threshold = Math.max(rules.repeatSources(), poissonThreshold(lambda, rules.baselineProbability()));
                    if (sources(w) >= threshold && customers(w) >= rules.repeatCustomers()) { fired.add("REPEAT"); used.addAll(w); }
                }
                // SURGE
                List<Evidence> s = within(ev, asOf, rules.surgeDays());
                if (sources(s) >= rules.surgeSources() && customers(s) >= rules.surgeCustomers()) {
                    Instant compareEnd = asOf.minus(Duration.ofDays(rules.surgeDays()));
                    long prior = sources(ev.stream().filter(e -> e.occurredAt().isAfter(compareEnd.minus(Duration.ofDays(rules.surgeCompareWeeks() * 7L)))
                            && !e.occurredAt().isAfter(compareEnd)).toList());
                    double weekly = prior / (double) rules.surgeCompareWeeks();
                    if (weekly == 0 || sources(s) >= rules.surgeMultiplier() * weekly) { fired.add("SURGE"); used.addAll(s); }
                }
            }
            // HIGH_SEVERITY: CRITICAL 원천 또는 올린 심각도 HIGH 이상 원천(속성 기본값만으로는 세지 않음)
            List<Evidence> h = within(ev, asOf, rules.window());
            List<Evidence> critical = h.stream().filter(Evidence::critical).toList();
            List<Evidence> raised = h.stream().filter(Evidence::raisedHigh).toList();
            if (sources(critical) >= rules.criticalSources() || sources(raised) >= rules.highSources()) {
                fired.add("HIGH_SEVERITY");
                used.addAll(raised);
            }
            if (fired.isEmpty()) continue;
            List<Evidence> distinct = used.stream().collect(java.util.stream.Collectors.toMap(Evidence::observationId, e -> e, (a, b) -> a, LinkedHashMap::new))
                    .values().stream().sorted(Comparator.comparing(Evidence::observationId)).toList();
            hits.add(new Hit(key, fired, distinct, (int) sources(distinct), (int) customers(distinct)));
        }
        return hits;
    }

    /** λ인 포아송에서 P(X ≥ k) ≤ p인 가장 작은 k (D29 "평소 대비"). */
    static int poissonThreshold(double lambda, double p) {
        if (lambda <= 0) return 1;
        double term = Math.exp(-lambda), cdf = term;
        int k = 0;
        while (1 - cdf > p && k < 10_000) {
            k++;
            term *= lambda / k;
            cdf += term;
        }
        return k + 1;
    }

    private static List<Evidence> within(List<Evidence> ev, Instant asOf, int days) {
        Instant start = asOf.minus(Duration.ofDays(days));
        return ev.stream().filter(e -> e.occurredAt().isAfter(start) && !e.occurredAt().isAfter(asOf)).toList();
    }

    private static long sources(List<Evidence> ev) {
        return ev.stream().map(Evidence::sourceId).distinct().count();
    }

    private static long customers(List<Evidence> ev) {
        return ev.stream().map(Evidence::customer).filter(c -> c > 0).distinct().count();
    }

    private List<Evidence> load(long org, Instant from, Instant asOf, Instant cutoff) {
        String sql = "SELECT cv.*, COALESCE((SELECT a.canonical_customer_id FROM customer_aliases a WHERE a.organization_id=cv.organization_id"
                + " AND a.alias_customer_id=s2.customer_id ORDER BY a.id DESC LIMIT 1), s2.customer_id, 0) AS canonical"
                + " FROM (" + VocService.currentValuesAt(cutoff) + ") cv JOIN voc_sources s2 ON s2.id=cv.source_id"
                + " WHERE cv.organization_id=? AND NOT cv.dismissed AND cv.occurred_at > ? AND cv.occurred_at <= ? AND cv.created_at <= ?"
                + " ORDER BY cv.id";
        List<Evidence> out = new ArrayList<>();
        db.query(sql, rs -> {
            String polarity = rs.getString("polarity");
            String severity = rs.getString("severity");
            String subject = rs.getString("subject_type"), attribute = rs.getString("attribute");
            int rank = VocAxes.SEVERITIES.indexOf(severity == null ? "NONE" : severity);
            boolean negative = "NEGATIVE".equals(polarity);
            if (!negative && rank < VocAxes.SEVERITIES.indexOf("HIGH")) return; // D27
            VocAxes.Axis axis = axes.axis(subject, attribute);
            int base = negative && axis != null && axis.defaultSeverity() != null ? VocAxes.SEVERITIES.indexOf(axis.defaultSeverity()) : 0;
            boolean raisedHigh = rank >= VocAxes.SEVERITIES.indexOf("HIGH") && rank > base;
            long productValue = rs.getLong("product_id");
            Long productId = rs.wasNull() ? null : productValue; // wasNull은 바로 앞에 읽은 열 기준이라 곧바로 확인한다
            out.add(new Evidence(rs.getLong("id"), rs.getLong("source_id"), rs.getTimestamp("occurred_at").toInstant(), subject, attribute,
                    productId, rs.getLong("canonical"), severity, raisedHigh, "CRITICAL".equals(severity)));
        }, org, Timestamp.from(from), Timestamp.from(asOf), Timestamp.from(cutoff));
        return out;
    }

    /** 기록 시점(cutoff)에 반려·종결 상태였던 키와 그 결정 기준 시각(D30). 과거 실행 재계산은 그 cutoff로 되돌려 읽는다. */
    private Map<Key, Instant> decidedKeys(long org, Instant cutoff) {
        Map<Key, Instant> out = new HashMap<>();
        db.query("""
                SELECT i.subject_type, i.attribute, i.product_id, h.to_status, h.decided_as_of FROM issues i
                JOIN LATERAL (SELECT x.to_status, x.decided_as_of FROM issue_status_history x
                              WHERE x.issue_id=i.id AND x.organization_id=i.organization_id AND x.created_at <= ?
                              ORDER BY x.id DESC LIMIT 1) h ON TRUE
                WHERE i.organization_id=? AND h.to_status IN ('REJECTED','CLOSED')""", rs -> {
            long p = rs.getLong(3);
            Long product = rs.wasNull() ? null : p;
            Key key = new Key(rs.getString(1), rs.getString(2), product);
            Instant at = rs.getTimestamp(5).toInstant();
            out.merge(key, at, (x, y) -> x.isAfter(y) ? x : y);
        }, Timestamp.from(cutoff), org);
        return out;
    }

    private Long openIssue(long org, Key key) {
        List<Long> ids = db.queryForList("""
                SELECT id FROM issues WHERE organization_id=? AND subject_type=? AND attribute=? AND product_id IS NOT DISTINCT FROM CAST(? AS bigint)
                  AND status IN ('CANDIDATE','CONFIRMED')""", Long.class, org, key.subject(), key.attribute(), key.productId());
        return ids.isEmpty() ? null : ids.get(0);
    }

    private long createIssue(long org, Hit hit, long runId, long actorId) {
        String product = hit.key().productId() == null ? null
                : db.queryForObject("SELECT name FROM products WHERE id=?", String.class, hit.key().productId());
        // 제목은 사람이 읽는 이름으로 만든다(예: "미니 블렌더 · 불량·파손 반복"). 코드는 subject_type·attribute·rules 열에 따로 남는다
        String subjectLabel = product == null ? taxonomy.subjectName(hit.key().subject()) : product;
        String title = subjectLabel + " · " + taxonomy.attributeName(hit.key().subject(), hit.key().attribute()) + " "
                + String.join("·", hit.rules().stream().map(r -> RULE_LABEL.getOrDefault(r, r)).toList());
        Long id = db.queryForObject("""
                INSERT INTO issues(organization_id, subject_type, attribute, product_id, title, status, rules, created_run_id)
                VALUES (?,?,?,?,?, 'CANDIDATE', CAST(? AS varchar[]), ?) RETURNING id""", (rs, n) -> rs.getLong(1),
                org, hit.key().subject(), hit.key().attribute(), hit.key().productId(), title, pgArray(hit.rules()), runId);
        db.update("INSERT INTO issue_status_history(organization_id, issue_id, from_status, to_status, decided_by) VALUES (?,?,NULL,'CANDIDATE',?)",
                org, id, actorId);
        return id;
    }

    private static String pgArray(List<String> values) {
        return "{" + String.join(",", values) + "}";
    }

    /** 결정(D30·D31): CONFIRMED·REJECTED(후보에서), CLOSED(확정에서). decidedAsOf는 마지막 근거 발생 이후·지금 이전. */
    public Map<String, Object> decide(long org, long actorId, long issueId, String decision, String reason, String decidedAsOfText) {
        Actor actor = member(org, actorId);
        requireDecider(actor, "결정");
        if (!Set.of("CONFIRMED", "REJECTED", "CLOSED").contains(decision)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION", "decision은 CONFIRMED·REJECTED·CLOSED입니다.");
        }
        if (!"CONFIRMED".equals(decision) && (reason == null || reason.isBlank())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", "반려·종결에는 사유가 필요합니다.");
        }
        Instant decidedAsOf = parseAsOf(decidedAsOfText);
        return tx.execute(status -> {
            cdp.lockOrganization(org);
            List<Map<String, Object>> rows = db.queryForList("SELECT status FROM issues WHERE organization_id=? AND id=?", org, issueId);
            if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Issue를 찾을 수 없습니다.");
            String current = (String) rows.get(0).get("status");
            boolean allowed = ("CANDIDATE".equals(current) && !"CLOSED".equals(decision)) || ("CONFIRMED".equals(current) && "CLOSED".equals(decision));
            if (!allowed) throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATUS_TRANSITION", current + "에서 " + decision + "으로 바꿀 수 없습니다.");
            Timestamp lastEvidence = db.queryForObject("""
                    SELECT max(s.occurred_at) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id
                    WHERE l.organization_id=? AND l.issue_id=?""", Timestamp.class, org, issueId);
            if (lastEvidence != null && decidedAsOf.isBefore(lastEvidence.toInstant())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DECIDED_AS_OF", "decidedAsOf는 마지막 근거 발생 시각 이후여야 합니다.");
            }
            if ("CONFIRMED".equals(decision) && validEvidence(org, issueId) == 0) {
                throw new ApiException(HttpStatus.CONFLICT, "ISSUE_HAS_NO_EVIDENCE", "현재 유효 근거가 없어 확정할 수 없습니다.");
            }
            db.update("UPDATE issues SET status=? WHERE organization_id=? AND id=?", decision, org, issueId);
            db.update("""
                    INSERT INTO issue_status_history(organization_id, issue_id, from_status, to_status, reason, decided_as_of, decided_by)
                    VALUES (?,?,?,?,?,?,?)""", org, issueId, current, decision, reason, Timestamp.from(decidedAsOf), actorId);
            return detail(org, issueId);
        });
    }

    /** 현재 유효 근거 수(D31): 키 일치·의견 아님 아님. */
    int validEvidence(long org, long issueId) {
        Integer n = db.queryForObject("SELECT count(*) FROM (" + VocService.CURRENT_VALUES + """
                ) cv JOIN issue_observation_links l ON l.observation_id=cv.id AND l.organization_id=cv.organization_id
                JOIN issues i ON i.id=l.issue_id AND i.organization_id=l.organization_id
                WHERE l.organization_id=? AND l.issue_id=? AND NOT cv.dismissed
                  AND cv.subject_type=i.subject_type AND cv.attribute=i.attribute
                """, Integer.class, org, issueId);
        // 직원이 확인한 흐름 메시지 뒤 문의도 근거(부록 B-8 "기존 개선 계보 연결 첫 구현")
        Integer inquiries = db.queryForObject("SELECT count(*) FROM issue_inquiry_links WHERE organization_id=? AND issue_id=?", Integer.class, org, issueId);
        return (n == null ? 0 : n) + (inquiries == null ? 0 : inquiries);
    }

    /** 목록(출력물 설계 1.3): 상태(후보→확정→반려·종결), 최고 심각도 내림차순, 원천 수 내림차순, id. 기본은 열린 Issue만. */
    public Map<String, Object> list(long org, long actorId, String status, Integer page, Integer size) {
        Actor actor = member(org, actorId);
        int p = page == null || page < 0 ? 0 : page, s = size == null || size < 1 || size > 100 ? 20 : size;
        boolean all = "ALL".equals(status);
        String where = all ? "" : " AND i.status IN ('CANDIDATE','CONFIRMED')";
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : db.queryForList("""
                SELECT i.id FROM issues i WHERE i.organization_id=?""" + where + """
                 ORDER BY CASE i.status WHEN 'CANDIDATE' THEN 0 WHEN 'CONFIRMED' THEN 1 ELSE 2 END,
                         (SELECT max(array_position(ARRAY['NONE','LOW','MEDIUM','HIGH','CRITICAL']::varchar[], ax.severity))
                          FROM issue_observation_links l JOIN voc_observation_axes ax ON ax.observation_id=l.observation_id
                          WHERE l.issue_id=i.id) DESC NULLS LAST,
                         (SELECT count(DISTINCT source_id) FROM issue_observation_links l WHERE l.issue_id=i.id) DESC, i.id
                LIMIT ? OFFSET ?""", Long.class, org, s, p * s)) {
            items.add(detail(org, id));
        }
        Integer total = db.queryForObject("SELECT count(*) FROM issues i WHERE i.organization_id=?" + where, Integer.class, org);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("items", items);
        view.put("page", p);
        view.put("size", s);
        view.put("total", total == null ? 0 : total);
        List<Map<String, Object>> runs = db.queryForList("SELECT id, as_of, created_at, result FROM issue_detection_runs WHERE organization_id=? ORDER BY id DESC LIMIT 1", org);
        view.put("lastRun", runs.isEmpty() ? null : Map.of("id", runs.get(0).get("id"),
                "asOf", ((Timestamp) runs.get(0).get("as_of")).toInstant().toString(), "status", "SUCCEEDED",
                "finishedAt", ((Timestamp) runs.get(0).get("created_at")).toInstant().toString()));
        view.put("inputCount", db.queryForObject("SELECT count(*) FROM voc_observations WHERE organization_id=?", Integer.class, org));
        view.put("canDecide", actor.isManager() || actor.role() == Actor.Role.CX_MANAGER);
        return view;
    }

    /** 상세의 근거 원천 목록(출력물 설계 S3). 기획자에게는 가린 발췌(10.4). 교정으로 빠진 조각도 보여 주고 표시한다. */
    public Map<String, Object> evidence(long org, long actorId, long issueId) {
        Actor actor = member(org, actorId);
        get(org, actorId, issueId);
        boolean masked = actor.role() == Actor.Role.PLANNER;
        List<Map<String, Object>> items = db.query("SELECT cv.id, cv.source_id, cv.source_type, cv.quote, cv.occurred_at, cv.dismissed, cv.severity,"
                + " cv.subject_type, cv.attribute, (cv.subject_type=i.subject_type AND cv.attribute=i.attribute) AS key_match FROM ("
                + VocService.CURRENT_VALUES + ") cv JOIN issue_observation_links l ON l.observation_id=cv.id AND l.organization_id=cv.organization_id"
                + " JOIN issues i ON i.id=l.issue_id WHERE l.organization_id=? AND l.issue_id=? ORDER BY cv.occurred_at DESC, cv.id", (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("observationId", rs.getLong(1));
            m.put("sourceId", rs.getLong(2));
            m.put("sourceType", rs.getString(3));
            String quote = rs.getString(4);
            m.put("quote", masked ? voc.maskText(org, rs.getLong(2), quote) : quote);
            m.put("masked", masked);
            m.put("occurredAt", rs.getTimestamp(5).toInstant().toString());
            m.put("severity", rs.getString(7));
            m.put("valid", !rs.getBoolean(6) && rs.getBoolean(10));
            return m;
        }, org, issueId);
        return Map.of("items", items, "total", items.size());
    }

    public Map<String, Object> get(long org, long actorId, long issueId) {
        member(org, actorId);
        Integer n = db.queryForObject("SELECT count(*) FROM issues WHERE organization_id=? AND id=?", Integer.class, org, issueId);
        if (n == null || n == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Issue를 찾을 수 없습니다.");
        return detail(org, issueId);
    }

    Map<String, Object> detail(long org, long issueId) {
        Map<String, Object> row = db.queryForMap("SELECT id, subject_type, attribute, product_id, title, status, rules FROM issues WHERE organization_id=? AND id=?", org, issueId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("issueId", row.get("id"));
        view.put("title", row.get("title"));
        view.put("status", row.get("status"));
        view.put("subjectType", row.get("subject_type"));
        view.put("attribute", row.get("attribute"));
        view.put("productId", row.get("product_id"));
        view.put("rules", row.get("rules") == null ? List.of() : List.of((String[]) arr(row.get("rules"))));
        Map<String, Object> metrics = db.queryForMap("""
                SELECT count(DISTINCT l.source_id) AS sources,
                       count(DISTINCT COALESCE((SELECT a.canonical_customer_id FROM customer_aliases a WHERE a.organization_id=s.organization_id
                             AND a.alias_customer_id=s.customer_id ORDER BY a.id DESC LIMIT 1), s.customer_id)) AS customers
                FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id WHERE l.organization_id=? AND l.issue_id=?""", org, issueId);
        view.put("sourceCount", ((Number) metrics.get("sources")).intValue());
        view.put("customerCount", ((Number) metrics.get("customers")).intValue());
        Map<String, Object> byType = new LinkedHashMap<>();
        db.query("""
                SELECT s.source_type, count(DISTINCT s.id) FROM issue_observation_links l JOIN voc_sources s ON s.id=l.source_id
                WHERE l.organization_id=? AND l.issue_id=? GROUP BY 1 ORDER BY 1""", rs -> { byType.put(rs.getString(1), rs.getLong(2)); }, org, issueId);
        view.put("sourceBreakdown", byType);
        view.put("maxSeverity", db.query("""
                SELECT ax.severity FROM issue_observation_links l JOIN voc_observation_axes ax ON ax.observation_id=l.observation_id
                WHERE l.organization_id=? AND l.issue_id=? ORDER BY array_position(ARRAY['NONE','LOW','MEDIUM','HIGH','CRITICAL']::varchar[], ax.severity) DESC LIMIT 1""",
                rs -> rs.next() ? rs.getString(1) : null, org, issueId));
        List<Map<String, Object>> hit = db.queryForList("""
                SELECT h.run_id, r.as_of, h.rules, h.source_count, h.customer_count FROM issue_detection_hits h JOIN issue_detection_runs r ON r.id=h.run_id
                WHERE h.organization_id=? AND h.issue_id=? ORDER BY h.id DESC LIMIT 1""", org, issueId);
        if (!hit.isEmpty()) {
            Map<String, Object> h = hit.get(0);
            view.put("lastHit", Map.of("runId", h.get("run_id"), "asOf", ((Timestamp) h.get("as_of")).toInstant().toString(),
                    "sourceCount", h.get("source_count"), "customerCount", h.get("customer_count")));
        }
        view.put("resolution", resolution(org, issueId));
        int valid = validEvidence(org, issueId);
        view.put("validEvidenceCount", valid);
        view.put("hasNoEvidence", valid == 0);
        return view;
    }

    private static Object arr(Object sqlArray) {
        try {
            return ((java.sql.Array) sqlArray).getArray();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Actor member(long org, long actorId) {
        List<String> roles = db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    /** D33: 탐지·확정·반려·종결은 팀장·CS/CX 관리자. */
    private static void requireDecider(Actor actor, String what) {
        if (!(actor.isManager() || actor.role() == Actor.Role.CX_MANAGER)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "반복 문제 " + what + "은 팀장·CS/CX 관리자만 할 수 있습니다.");
        }
    }

    private static Instant parseAsOf(String value) {
        if (value == null || value.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_REQUIRED", "asOf가 필요합니다.");
        try {
            Instant asOf = OffsetDateTime.parse(value).toInstant();
            if (asOf.isAfter(Instant.now())) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_IN_FUTURE", "asOf는 지금보다 늦을 수 없습니다.");
            return asOf;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AS_OF", "asOf 형식이 올바르지 않습니다.");
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
