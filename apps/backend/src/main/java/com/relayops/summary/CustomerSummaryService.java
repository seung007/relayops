package com.relayops.summary;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ddaiga.LocalAiGuard;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.cdp.CdpService;
import com.relayops.cdp.IdentityHasher;
import com.relayops.voc.VocService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 고객 누적 요약(FR-220, CONTRACTS 10.7, 설계 v6 D59). 사람이 요청할 때만 만들고 결과는 고치지 않고 쌓는다.
 * 입력은 기준 고객의 asOf까지 종료된 Case(최근 AI 상담 요약·해결 결과, 최대 20건)와 그 고객의 VOC 의견 조각(의견 아님 제외, 최대 60개).
 * 고객 가치·세그먼트·VIP 기준 충족은 넣지 않는다. 처리 경로·승인·법정 기한·자동 전송 코드는 이 패키지에 의존하지 않는다.
 */
@Service
public class CustomerSummaryService {
    static final List<String> FIELDS = List.of("situation", "needs", "problems", "actions", "outcomes");
    static final int MAX_CASES = 20;
    static final int MAX_OBSERVATIONS = 60;
    static final int MAX_LINES = 5;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final CdpService cdp;
    private final VocService voc;
    private final SummaryAnalyzer analyzer;
    private final TransactionTemplate tx;
    private final LocalAiGuard localAi;

    public CustomerSummaryService(JdbcTemplate db, ObjectMapper json, CdpService cdp, VocService voc, SummaryAnalyzer analyzer,
                                  PlatformTransactionManager transactions, LocalAiGuard localAi) {
        this.db = db;
        this.localAi = localAi;
        this.json = json;
        this.cdp = cdp;
        this.voc = voc;
        this.analyzer = analyzer;
        this.tx = new TransactionTemplate(transactions);
    }

    record Input(long customerId, Instant asOf, Instant cutoff, List<Map<String, Object>> cases,
                 List<Map<String, Object>> observations, Set<String> citable, String fingerprint) {}

    private void requireReader(long org, long actorId) {
        Actor actor = cdp.member(org, actorId);
        if (actor.role() == Actor.Role.PLANNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "기획자는 고객 누적 요약을 볼 수 없습니다.");
        }
    }

    private long requireCustomer(long org, long customerId) {
        Integer exists = db.queryForObject("SELECT count(*) FROM customers WHERE organization_id=? AND id=?", Integer.class, org, customerId);
        if (exists == null || exists == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "고객을 찾을 수 없습니다.");
        return cdp.canonical(org, customerId);
    }

    /** 요약 조회: 최신 성공 실행 + 현재 입력 지문이 다르면 inputChanged(10.7, 10.8.1). */
    public Map<String, Object> summary(long org, long actorId, long customerId) {
        requireReader(org, actorId);
        long canonical = requireCustomer(org, customerId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("customerId", canonical);
        List<Map<String, Object>> last = db.queryForList("""
                SELECT id, status, as_of, cutoff, created_at, failure_reason FROM customer_summary_runs
                WHERE organization_id=? AND customer_id=? ORDER BY id DESC LIMIT 1
                """, org, canonical);
        view.put("lastRun", last.isEmpty() ? null : runView(last.get(0)));
        List<Map<String, Object>> success = db.queryForList("""
                SELECT id, as_of, result, input_fingerprint FROM customer_summary_runs
                WHERE organization_id=? AND customer_id=? AND status='SUCCEEDED' ORDER BY id DESC LIMIT 1
                """, org, canonical);
        Map<String, Object> result = new LinkedHashMap<>();
        if (success.isEmpty()) {
            result.put("state", "NONE");
            view.put("result", result);
            view.put("summary", null);
            view.put("inputChanged", false);
        } else {
            Map<String, Object> row = success.get(0);
            JsonNode body = read(String.valueOf(row.get("result")));
            boolean empty = FIELDS.stream().allMatch(f -> body.path(f).isEmpty());
            result.put("state", empty ? "EMPTY" : "HAS_RESULT");
            result.put("runId", ((Number) row.get("id")).longValue());
            result.put("asOf", ((Timestamp) row.get("as_of")).toInstant().toString());
            view.put("result", result);
            view.put("summary", body);
            Instant asOf = ((Timestamp) row.get("as_of")).toInstant();
            view.put("inputChanged", !collect(org, canonical, asOf, Instant.now()).fingerprint().equals(row.get("input_fingerprint")));
        }
        view.put("inputCount", collect(org, canonical, Instant.now(), Instant.now()).citable().size());
        view.put("syntheticData", cdp.syntheticData(org));
        return view;
    }

    /** 요약 만들기. 인용 검사를 통과하지 못하면 실패 실행으로 남기고 화면은 직전 성공 요약을 보인다(AC-VOC-34). */
    public Map<String, Object> run(long org, long actorId, long customerId, String asOfText) {
        requireReader(org, actorId);
        localAi.requireLocal(org, "CUSTOMER_SUMMARY"); // 사람 전용 고객사 + 바깥 AI 설정이면 요약을 만들지 않는다(설계서 2부 10장)
        long canonical = requireCustomer(org, customerId);
        Instant asOf = parse(asOfText);
        if (asOf.isAfter(Instant.now())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_IN_FUTURE", "asOf는 지금보다 늦을 수 없습니다.");
        }
        Input input = tx.execute(status -> {
            cdp.lockOrganization(org);
            Instant cutoff = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
            return collect(org, canonical, asOf, cutoff);
        });
        Map<String, Object> request = new LinkedHashMap<>();
        String name = db.queryForObject("SELECT name FROM customers WHERE id=?", String.class, canonical);
        String normalized = IdentityHasher.normalizeName(name);
        request.put("customerRef", normalized == null ? "고객" : IdentityHasher.maskName(normalized));
        request.put("asOf", asOf.toString());
        request.put("cases", input.cases());
        request.put("observations", input.observations());
        SummaryAnalyzer.Result result = analyzer.summarize(request);
        String failure = result.failureCode() != null ? result.failureCode() : validate(result.body(), input.citable());
        JsonNode body = result.body();
        String stored = null;
        if (failure == null) {
            Map<String, Object> five = new LinkedHashMap<>();
            for (String field : FIELDS) five.put(field, body.path(field));
            stored = write(five);
        }
        Long runId = db.queryForObject("""
                INSERT INTO customer_summary_runs(organization_id, customer_id, as_of, cutoff, input_ids, input_fingerprint,
                    provider, model, prompt_version, status, result, failure_reason, requested_by)
                VALUES (?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,CAST(? AS jsonb),?,?) RETURNING id
                """, Long.class, org, canonical, Timestamp.from(asOf), Timestamp.from(input.cutoff()), write(input.citable()),
                input.fingerprint(), text(body, "provider"), text(body, "model"), text(body, "promptVersion"),
                failure == null ? "SUCCEEDED" : "FAILED", stored, failure, actorId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("runId", runId);
        view.put("status", failure == null ? "SUCCEEDED" : "FAILED");
        view.put("failureReason", failure);
        view.put("asOf", asOf.toString());
        view.put("inputCount", input.citable().size());
        return view;
    }

    /** 5칸, 칸마다 0~5줄, 줄마다 인용 1개 이상이고 모두 준 입력 안이어야 저장한다. */
    static String validate(JsonNode body, Set<String> citable) {
        if (body == null || !body.isObject()) return "INVALID_AI_OUTPUT";
        for (String field : FIELDS) {
            JsonNode lines = body.get(field);
            if (lines == null || !lines.isArray() || lines.size() > MAX_LINES) return "INVALID_AI_OUTPUT";
            for (JsonNode line : lines) {
                JsonNode citations = line.path("citations");
                if (!line.path("text").isTextual() || line.path("text").asText().isBlank()) return "INVALID_AI_OUTPUT";
                if (!citations.isArray() || citations.isEmpty()) return "SUMMARY_EMPTY_CITATION";
                for (JsonNode citation : citations) {
                    if (!citable.contains(citation.asText())) return "SUMMARY_CITATION_OUT_OF_INPUT";
                }
            }
        }
        return null;
    }

    private Input collect(long org, long canonical, Instant asOf, Instant cutoff) {
        Long[] group = cdp.aliasGroup(org, canonical).toArray(Long[]::new);
        List<Map<String, Object>> cases = db.query("""
                SELECT c.id, h.closed_at, c.resolution_outcome,
                       (SELECT a.summary FROM ax_analysis_runs a WHERE a.organization_id=c.organization_id AND a.conversation_id=c.id
                          AND a.summary IS NOT NULL AND a.created_at <= ? AND a.created_at <= ? ORDER BY a.id DESC LIMIT 1) AS summary
                FROM conversations c
                JOIN LATERAL (SELECT max(x.created_at) AS closed_at FROM conversation_status_history x
                              WHERE x.organization_id=c.organization_id AND x.conversation_id=c.id AND x.to_status='CLOSED') h ON TRUE
                WHERE c.organization_id=? AND c.customer_id = ANY(?) AND c.status='CLOSED' AND h.closed_at <= ? AND h.closed_at <= ?
                ORDER BY h.closed_at DESC, c.id DESC LIMIT ?
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("caseId", rs.getLong(1));
            m.put("closedAt", rs.getTimestamp(2).toInstant().toString());
            m.put("summary", rs.getString(4));
            m.put("resolution", rs.getString(3));
            return m;
        }, Timestamp.from(asOf), Timestamp.from(cutoff), org, group, Timestamp.from(asOf), Timestamp.from(cutoff), MAX_CASES);
        List<Map<String, Object>> observations = new ArrayList<>();
        // 교정·파생 축은 기록 시점(cutoff) 이하만 본다(설계 v6 D8)
        db.query("SELECT v.id, v.source_id, v.source_type, v.quote, v.subject_type, v.attribute, v.polarity FROM ("
                + VocService.currentValuesAt(cutoff) + """
                 WHERE o.organization_id=? AND s.customer_id = ANY(?) AND s.occurred_at <= ? AND s.collected_at <= ? AND o.created_at <= ?) v
                WHERE NOT v.dismissed ORDER BY v.occurred_at DESC, v.id DESC LIMIT ?
                """, rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceId", rs.getLong(2));
            m.put("sourceType", rs.getString(3));
            m.put("quote", voc.maskText(org, rs.getLong(2), rs.getString(4)));
            m.put("subject", rs.getString(5));
            m.put("attribute", rs.getString(6));
            m.put("sentiment", rs.getString(7));
            m.put("observationId", rs.getLong(1));
            observations.add(m);
        }, org, group, Timestamp.from(asOf), Timestamp.from(cutoff), Timestamp.from(cutoff), MAX_OBSERVATIONS);
        Set<String> citable = new TreeSet<>();
        StringBuilder fingerprint = new StringBuilder();
        for (Map<String, Object> c : cases) {
            citable.add("case:" + c.get("caseId"));
            fingerprint.append("case:").append(c.get("caseId")).append('|').append(c.get("resolution")).append('|').append(c.get("summary")).append('\n');
        }
        for (Map<String, Object> o : observations) {
            citable.add("source:" + o.get("sourceId"));
            fingerprint.append("obs:").append(o.get("observationId")).append('|').append(o.get("subject")).append('|')
                    .append(o.get("attribute")).append('|').append(o.get("sentiment")).append('\n');
            o.remove("observationId");
        }
        return new Input(canonical, asOf, cutoff, cases, observations, citable, sha256(fingerprint.toString()));
    }

    private Map<String, Object> runView(Map<String, Object> row) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", ((Number) row.get("id")).longValue());
        run.put("status", row.get("status"));
        run.put("asOf", ((Timestamp) row.get("as_of")).toInstant().toString());
        run.put("cutoff", ((Timestamp) row.get("cutoff")).toInstant().toString());
        run.put("finishedAt", ((Timestamp) row.get("created_at")).toInstant().toString());
        if (row.get("failure_reason") != null) run.put("failureReason", row.get("failure_reason"));
        return run;
    }

    private static Instant parse(String value) {
        if (value == null || value.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "AS_OF_REQUIRED", "asOf가 필요합니다.");
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            try { return Instant.parse(value); } catch (DateTimeParseException ignored) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AS_OF", "asOf 형식이 올바르지 않습니다.");
            }
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode node, String field) {
        return node == null || !node.path(field).isTextual() ? null : node.path(field).asText();
    }

    private JsonNode read(String value) {
        try { return json.readTree(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
