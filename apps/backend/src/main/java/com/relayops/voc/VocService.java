package com.relayops.voc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.cdp.PersonalMasker;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MVP 2 첫 조각 (ADR-051, CONTRACTS 9): 종료 Case 수집 → 의견 조각 분석 → 원문 구간 검사 → 사람 교정.
 *
 * <p>원문은 수집 시점 복사본이 기준이다. Python은 제안만 하고, 저장 여부는 {@link #evaluate}가 정한다.
 * AI 원래 분류와 교정은 덮어쓰지 않고, 현재 값은 마지막 교정을 적용해 계산한다(NFR-013).
 */
@Service
public class VocService {
    public static final String SOURCE_SYSTEM = "RELAYOPS_CONVERSATION";
    static final int MAX_OBSERVATIONS = 10;
    static final String SEPARATOR = "\n\n";

    public record CollectResult(int created, int skippedDuplicates) {}

    public record ExtractBatchResult(int succeeded, int partial, int failed) {}

    public record Labels(String subjectType, String attribute, String polarity) {}

    public record RunView(long id, String status, String provider, String model, String promptVersion,
                          String taxonomyVersion, int proposedCount, int savedCount, JsonNode rejectedItems,
                          String failureCode, Long latencyMs, Instant createdAt) {}

    public record CorrectionView(long id, String type, Labels previous, Labels next, String reason,
                                 long actorId, Instant createdAt) {}

    public record ObservationView(long id, long sourceId, Long conversationId, Long messageId, String sourceType,
                                  String origin, int spanStart, int spanEnd, String quote, Labels current,
                                  Labels original, boolean dismissed, boolean corrected, Double confidence,
                                  String reason, Instant occurredAt, Instant createdAt,
                                  List<CorrectionView> corrections) {}

    public record ObservationPage(List<ObservationView> items, long total, int page, int size) {}

    public record SourceView(long id, String sourceType, String sourceRecordId, String originalText,
                             JsonNode messageSegments, Instant occurredAt, Instant collectedAt,
                             Long conversationId, Long customerId, Long orderId,
                             List<ObservationView> observations, List<RunView> runs) {}

    public record ObservationFilter(String subjectType, String attribute, String polarity, String origin,
                                    boolean includeDismissed, Instant from, Instant to) {}

    /** 원문 구간 검사를 통과한 제안 */
    record Proposal(int start, int end, String quote, Labels labels, Double confidence) {}

    /** 한 번의 분석 결과를 저장 전에 판정한 값 (CONTRACTS 9.3) */
    record Outcome(String status, String failureCode, String provider, String model, String promptVersion,
                   int proposedCount, List<Proposal> accepted, ArrayNode rejected, long latencyMs) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final VocTaxonomy taxonomy;
    private final VocAnalyzer analyzer;
    private final TransactionTemplate tx;
    private final Map<Long, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final PersonalMasker masker;

    public VocService(JdbcTemplate db, ObjectMapper json, VocTaxonomy taxonomy, VocAnalyzer analyzer,
                      PlatformTransactionManager transactions, PersonalMasker masker) {
        this.db = db;
        this.masker = masker;
        this.json = json;
        this.taxonomy = taxonomy;
        this.analyzer = analyzer;
        this.tx = new TransactionTemplate(transactions);
    }

    // ── 수집 ─────────────────────────────────────────────────────────────

    /** 아직 수집하지 않은 종료 Case를 Case id 순으로 골라 고객 메시지를 이어 붙인 글을 원천 1건으로 남긴다. */
    public CollectResult collect(long org, long actorId, Integer limit) {
        requireManager(member(org, actorId));
        int size = bound(limit, 1, 500, 200);
        List<Map<String, Object>> cases = db.queryForList("""
                SELECT c.id, c.customer_id FROM conversations c
                WHERE c.organization_id=? AND c.status='CLOSED'
                  AND NOT EXISTS (SELECT 1 FROM voc_sources s WHERE s.organization_id=c.organization_id
                                  AND s.source_system=? AND s.source_record_id='conversation:' || c.id)
                  AND EXISTS (SELECT 1 FROM messages m WHERE m.organization_id=c.organization_id
                              AND m.conversation_id=c.id AND m.sender_type='CUSTOMER'
                              AND m.deleted_at IS NULL AND NOT m.is_internal)
                ORDER BY c.id LIMIT ?
                """, org, SOURCE_SYSTEM, size);
        int created = 0;
        int skipped = 0;
        for (Map<String, Object> row : cases) {
            long caseId = number(row.get("id"));
            List<Map<String, Object>> messages = db.queryForList("""
                    SELECT id, body, created_at FROM messages
                    WHERE organization_id=? AND conversation_id=? AND sender_type='CUSTOMER'
                      AND deleted_at IS NULL AND NOT is_internal
                    ORDER BY created_at, id
                    """, org, caseId);
            StringBuilder text = new StringBuilder();
            ArrayNode segments = json.createArrayNode();
            int position = 0;
            for (Map<String, Object> message : messages) {
                if (!text.isEmpty()) {
                    text.append(SEPARATOR);
                    position += SEPARATOR.length();
                }
                String body = (String) message.get("body");
                int length = body.codePointCount(0, body.length());
                segments.addObject().put("messageId", number(message.get("id")))
                        .put("start", position).put("end", position + length);
                text.append(body);
                position += length;
            }
            int inserted = db.update("""
                    INSERT INTO voc_sources(organization_id, source_type, source_system, source_record_id, original_text,
                                            message_segments, occurred_at, conversation_id, customer_id, order_id)
                    VALUES (?, 'SUPPORT_REQUEST', ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?)
                    ON CONFLICT (organization_id, source_system, source_record_id) DO NOTHING
                    """, org, SOURCE_SYSTEM, "conversation:" + caseId, text.toString(), segments.toString(),
                    messages.get(0).get("created_at"), caseId, row.get("customer_id"), orderFor(org, caseId));
            if (inserted == 1) created++;
            else skipped++;
        }
        return new CollectResult(created, skipped);
    }

    /** 가장 최근 취소 요청 주문 → 가장 최근 분석 주문 → 없음 (ADR-051 결정 3) */
    private Long orderFor(long org, long caseId) {
        List<Long> claim = db.queryForList("""
                SELECT cc.order_id FROM cancellation_claims cc
                JOIN task_runs t ON t.id=cc.task_id AND t.organization_id=cc.organization_id
                WHERE cc.organization_id=? AND t.conversation_id=? ORDER BY cc.id DESC LIMIT 1
                """, Long.class, org, caseId);
        if (!claim.isEmpty()) return claim.get(0);
        List<Long> analysis = db.queryForList("""
                SELECT order_id FROM ax_analysis_runs
                WHERE organization_id=? AND conversation_id=? AND order_id IS NOT NULL ORDER BY id DESC LIMIT 1
                """, Long.class, org, caseId);
        return analysis.isEmpty() ? null : analysis.get(0);
    }

    // ── 분석 ─────────────────────────────────────────────────────────────

    /** 실행 기록이 한 번도 없는 원천만 오래된 순으로 분석한다. 실패한 원천은 단건으로만 다시 돌린다. */
    public ExtractBatchResult extractBatch(long org, long actorId, Integer limit) {
        requireManager(member(org, actorId));
        int size = bound(limit, 1, 10, 3);
        ReentrantLock lock = lockFor(org);
        if (!lock.tryLock()) throw conflict("VOC_EXTRACTION_RUNNING", "다른 의견 분석이 실행 중입니다.");
        try {
            List<Long> sources = db.queryForList("""
                    SELECT s.id FROM voc_sources s
                    WHERE s.organization_id=? AND NOT EXISTS (
                        SELECT 1 FROM voc_extraction_runs r WHERE r.organization_id=s.organization_id AND r.source_id=s.id)
                    ORDER BY s.id LIMIT ?
                    """, Long.class, org, size);
            int succeeded = 0;
            int partial = 0;
            int failed = 0;
            for (long sourceId : sources) {
                switch (extract(org, sourceId).status()) {
                    case "SUCCEEDED" -> succeeded++;
                    case "PARTIAL" -> partial++;
                    default -> failed++;
                }
            }
            return new ExtractBatchResult(succeeded, partial, failed);
        } finally {
            lock.unlock();
        }
    }

    public RunView extractSource(long org, long actorId, long sourceId) {
        requireManager(member(org, actorId));
        sourceRow(org, sourceId);
        ReentrantLock lock = lockFor(org);
        if (!lock.tryLock()) throw conflict("VOC_EXTRACTION_RUNNING", "다른 의견 분석이 실행 중입니다.");
        try {
            if (hasSuccess(org, sourceId)) {
                throw conflict("VOC_ALREADY_EXTRACTED", "이미 분석에 성공한 원천입니다.");
            }
            return extract(org, sourceId);
        } finally {
            lock.unlock();
        }
    }

    private RunView extract(long org, long sourceId) {
        Map<String, Object> source = sourceRow(org, sourceId);
        String text = (String) source.get("original_text");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sourceId", sourceId);
        request.put("sourceType", source.get("source_type"));
        request.put("text", text);
        Map<String, Object> context = new LinkedHashMap<>();
        Object conversationId = source.get("conversation_id");
        if (conversationId != null) {
            List<String> csType = db.queryForList("""
                    SELECT cs_type FROM ax_analysis_runs
                    WHERE organization_id=? AND conversation_id=? AND cs_type IS NOT NULL ORDER BY id DESC LIMIT 1
                    """, String.class, org, conversationId);
            if (!csType.isEmpty()) context.put("csType", csType.get(0));
        }
        request.put("context", context);
        request.put("taxonomy", taxonomy.requestPayload());
        request.put("maxObservations", MAX_OBSERVATIONS);
        Outcome outcome = evaluate(text, analyzer.analyze(request), taxonomy, json);
        Long runId = tx.execute(status -> save(org, sourceId, outcome));
        return run(org, runId);
    }

    /**
     * CONTRACTS 9.3 판정. 형식·개수·분류 체계 버전이 틀리면 실행 전체가 실패다.
     * 조각별로 구간 범위 → 원문 일치 → 분류 값 → 중복을 차례로 보고 통과한 것만 저장 대상으로 남긴다.
     */
    static Outcome evaluate(String text, VocAnalyzer.Result result, VocTaxonomy taxonomy, ObjectMapper json) {
        ArrayNode rejected = json.createArrayNode();
        if (result.failureCode() != null) {
            return new Outcome("FAILED", result.failureCode(), null, null, null, 0, List.of(), rejected, result.latencyMs());
        }
        JsonNode body = result.body();
        if (body == null || !body.isObject() || !body.path("observations").isArray()) {
            return new Outcome("FAILED", "INVALID_AI_OUTPUT", null, null, null, 0, List.of(), rejected, result.latencyMs());
        }
        String provider = textOrNull(body.get("provider"));
        String model = textOrNull(body.get("model"));
        String prompt = textOrNull(body.get("promptVersion"));
        JsonNode observations = body.get("observations");
        int proposed = observations.size();
        if (!taxonomy.version().equals(textOrNull(body.get("taxonomyVersion")))) {
            return new Outcome("FAILED", "VOC_TAXONOMY_MISMATCH", provider, model, prompt, proposed, List.of(), rejected,
                    result.latencyMs());
        }
        if (proposed > MAX_OBSERVATIONS) {
            return new Outcome("FAILED", "VOC_TOO_MANY", provider, model, prompt, proposed, List.of(), rejected,
                    result.latencyMs());
        }
        int length = text.codePointCount(0, text.length());
        List<Proposal> accepted = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < proposed; index++) {
            JsonNode node = observations.get(index);
            Integer start = integer(node.get("spanStart"));
            Integer end = integer(node.get("spanEnd"));
            String reason = null;
            String quote = textOrNull(node.get("quote"));
            Labels labels = new Labels(textOrNull(node.get("subjectType")), textOrNull(node.get("attribute")),
                    textOrNull(node.get("polarity")));
            if (start == null || end == null || start < 0 || end <= start || end > length) {
                reason = "VOC_SPAN_OUT_OF_RANGE";
            } else if (!substring(text, start, end).equals(quote)) {
                reason = "VOC_SPAN_MISMATCH";
            } else if (!taxonomy.valid(labels.subjectType(), labels.attribute(), labels.polarity())) {
                reason = "VOC_INVALID_LABEL";
            } else if (!seen.add(start + ":" + end + ":" + labels)) {
                reason = "VOC_DUPLICATE";
            }
            if (reason != null) {
                ObjectNode item = rejected.addObject();
                item.put("index", index);
                item.put("reason", reason);
                item.set("proposal", node);
                continue;
            }
            JsonNode confidence = node.get("confidence");
            Double value = confidence != null && confidence.isNumber()
                    && confidence.asDouble() >= 0 && confidence.asDouble() <= 1 ? confidence.asDouble() : null;
            accepted.add(new Proposal(start, end, quote, labels, value));
        }
        String status;
        String failure = null;
        if (rejected.isEmpty()) status = "SUCCEEDED";
        else if (!accepted.isEmpty()) status = "PARTIAL";
        else {
            status = "FAILED";
            failure = "VOC_ALL_REJECTED";
        }
        return new Outcome(status, failure, provider, model, prompt, proposed, accepted, rejected, result.latencyMs());
    }

    private Long save(long org, long sourceId, Outcome outcome) {
        Long runId = db.queryForObject("""
                INSERT INTO voc_extraction_runs(organization_id, source_id, provider, model, prompt_version, taxonomy_version,
                                                status, proposed_count, saved_count, rejected_items, failure_code, latency_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) RETURNING id
                """, Long.class, org, sourceId, outcome.provider(), outcome.model(), outcome.promptVersion(),
                taxonomy.version(), outcome.status(), outcome.proposedCount(), outcome.accepted().size(),
                outcome.rejected().toString(), outcome.failureCode(), outcome.latencyMs());
        for (Proposal proposal : outcome.accepted()) {
            Long observationId = db.queryForObject("""
                    INSERT INTO voc_observations(organization_id, source_id, run_id, origin, span_start, span_end, quote)
                    VALUES (?, ?, ?, 'AI', ?, ?, ?) RETURNING id
                    """, Long.class, org, sourceId, runId, proposal.start(), proposal.end(), proposal.quote());
            db.update("""
                    INSERT INTO voc_classifications(organization_id, observation_id, taxonomy_version, subject_type,
                                                    attribute, polarity, confidence, origin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'AI')
                    """, org, observationId, taxonomy.version(), proposal.labels().subjectType(),
                    proposal.labels().attribute(), proposal.labels().polarity(), proposal.confidence());
        }
        return runId;
    }

    // ── 조회 ─────────────────────────────────────────────────────────────

    public ObservationPage observations(long org, long actorId, ObservationFilter filter, Integer page, Integer size) {
        boolean masked = member(org, actorId).role() == Actor.Role.PLANNER;
        int pageNumber = page == null || page < 0 ? 0 : page;
        int pageSize = bound(size, 1, 200, 50);
        List<Object> args = new ArrayList<>();
        args.add(org);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (!filter.includeDismissed()) where.append(" AND NOT v.dismissed");
        if (filter.subjectType() != null) { where.append(" AND v.subject_type=?"); args.add(filter.subjectType()); }
        if (filter.attribute() != null) { where.append(" AND v.attribute=?"); args.add(filter.attribute()); }
        if (filter.polarity() != null) { where.append(" AND v.polarity=?"); args.add(filter.polarity()); }
        if (filter.origin() != null) { where.append(" AND v.origin=?"); args.add(filter.origin()); }
        if (filter.from() != null) { where.append(" AND v.occurred_at >= ?"); args.add(Timestamp.from(filter.from())); }
        if (filter.to() != null) { where.append(" AND v.occurred_at < ?"); args.add(Timestamp.from(filter.to())); }
        args.add(pageSize);
        args.add((long) pageNumber * pageSize);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.*, count(*) OVER() AS total FROM (" + CURRENT_VALUES + " WHERE o.organization_id=?) v"
                        + where + " ORDER BY v.occurred_at DESC, v.id LIMIT ? OFFSET ?", args.toArray());
        // 마지막 페이지 뒤를 요청하면 창 함수 값이 없으므로 전체 건수를 따로 센다(화면이 0건으로 오해하지 않게)
        long total = !rows.isEmpty() ? number(rows.get(0).get("total"))
                : pageNumber == 0 ? 0 : db.queryForObject("SELECT count(*) FROM (" + CURRENT_VALUES
                        + " WHERE o.organization_id=?) v" + where, Long.class, args.subList(0, args.size() - 2).toArray());
        List<ObservationView> items = rows.stream().map(row -> observation(row, null))
                .map(view -> masked ? maskQuote(org, view) : view).toList();
        return new ObservationPage(items, total, pageNumber, pageSize);
    }

    public SourceView source(long org, long actorId, long sourceId) {
        boolean masked = member(org, actorId).role() == Actor.Role.PLANNER;
        Map<String, Object> row = sourceRow(org, sourceId);
        List<Map<String, Object>> observationRows = db.queryForList(
                "SELECT v.* FROM (" + CURRENT_VALUES + " WHERE o.organization_id=? AND o.source_id=?) v ORDER BY v.span_start, v.id",
                org, sourceId);
        List<ObservationView> observations = observationRows.stream()
                .map(observation -> observation(observation, corrections(org, number(observation.get("id")))))
                .map(view -> masked ? maskQuote(org, view) : view).toList();
        List<RunView> runs = db.queryForList("SELECT id FROM voc_extraction_runs WHERE organization_id=? AND source_id=? ORDER BY id",
                Long.class, org, sourceId).stream().map(id -> run(org, id)).toList();
        return new SourceView(sourceId, (String) row.get("source_type"), (String) row.get("source_record_id"),
                masked ? maskText(org, sourceId, (String) row.get("original_text")) : (String) row.get("original_text"),
                jsonNode(row.get("message_segments")), instant(row.get("occurred_at")),
                instant(row.get("collected_at")), longOrNull(row.get("conversation_id")), longOrNull(row.get("customer_id")),
                longOrNull(row.get("order_id")), observations, runs);
    }

    /** 기획자에게는 개인정보 형태와 고객 이름 일치를 가린 원문을 준다(CONTRACTS 10.4, AC-VOC-24). 길이는 그대로라 구간이 맞는다. */
    private String maskText(long org, long sourceId, String text) {
        List<String> names = db.queryForList("""
                SELECT c.name FROM voc_sources s JOIN customers c ON c.id=s.customer_id AND c.organization_id=s.organization_id
                WHERE s.organization_id=? AND s.id=?
                """, String.class, org, sourceId);
        List<String> hashes = db.queryForList("""
                SELECT r.name_hash FROM voc_sources s
                JOIN identity_links l ON l.organization_id=s.organization_id AND l.customer_id=s.customer_id
                JOIN source_customer_records r ON r.id=l.record_id AND r.organization_id=l.organization_id
                WHERE s.organization_id=? AND s.id=? AND r.name_hash IS NOT NULL
                """, String.class, org, sourceId);
        return masker.mask(text, names, new HashSet<>(hashes));
    }

    private ObservationView maskQuote(long org, ObservationView v) {
        return new ObservationView(v.id(), v.sourceId(), v.conversationId(), v.messageId(), v.sourceType(), v.origin(),
                v.spanStart(), v.spanEnd(), maskText(org, v.sourceId(), v.quote()), v.current(), v.original(), v.dismissed(),
                v.corrected(), v.confidence(), v.reason(), v.occurredAt(), v.createdAt(), v.corrections());
    }

    /** 원래 분류 + 마지막 값 바꾸기 + 마지막 교정 종류로 현재 값을 계산한다. */
    private static final String CURRENT_VALUES = """
            SELECT o.id, o.source_id, o.origin, o.span_start, o.span_end, o.quote, o.reason, o.created_at,
                   s.occurred_at, s.conversation_id, s.source_type, s.message_segments,
                   k.subject_type AS original_subject_type, k.attribute AS original_attribute,
                   k.polarity AS original_polarity, k.confidence,
                   COALESCE(rl.new_subject_type, k.subject_type) AS subject_type,
                   COALESCE(rl.new_attribute, k.attribute) AS attribute,
                   COALESCE(rl.new_polarity, k.polarity) AS polarity,
                   COALESCE(lc.correction_type = 'DISMISS', FALSE) AS dismissed,
                   (lc.id IS NOT NULL) AS corrected
            FROM voc_observations o
            JOIN voc_sources s ON s.id=o.source_id AND s.organization_id=o.organization_id
            JOIN voc_classifications k ON k.observation_id=o.id AND k.organization_id=o.organization_id
            LEFT JOIN LATERAL (SELECT x.id, x.correction_type FROM classification_corrections x
                               WHERE x.organization_id=o.organization_id AND x.observation_id=o.id
                               ORDER BY x.id DESC LIMIT 1) lc ON TRUE
            LEFT JOIN LATERAL (SELECT x.new_subject_type, x.new_attribute, x.new_polarity FROM classification_corrections x
                               WHERE x.organization_id=o.organization_id AND x.observation_id=o.id
                                 AND x.correction_type='RELABEL'
                               ORDER BY x.id DESC LIMIT 1) rl ON TRUE
            """;

    private ObservationView observation(Map<String, Object> row, List<CorrectionView> corrections) {
        int start = (int) number(row.get("span_start"));
        Object confidence = row.get("confidence");
        return new ObservationView(number(row.get("id")), number(row.get("source_id")),
                longOrNull(row.get("conversation_id")), messageAt(jsonNode(row.get("message_segments")), start),
                (String) row.get("source_type"), (String) row.get("origin"), start, (int) number(row.get("span_end")),
                (String) row.get("quote"),
                new Labels((String) row.get("subject_type"), (String) row.get("attribute"), (String) row.get("polarity")),
                new Labels((String) row.get("original_subject_type"), (String) row.get("original_attribute"),
                        (String) row.get("original_polarity")),
                Boolean.TRUE.equals(row.get("dismissed")), Boolean.TRUE.equals(row.get("corrected")),
                confidence == null ? null : ((Number) confidence).doubleValue(), (String) row.get("reason"),
                instant(row.get("occurred_at")), instant(row.get("created_at")), corrections);
    }

    private List<CorrectionView> corrections(long org, long observationId) {
        return db.queryForList("""
                SELECT * FROM classification_corrections WHERE organization_id=? AND observation_id=? ORDER BY id
                """, org, observationId).stream().map(row -> new CorrectionView(number(row.get("id")),
                (String) row.get("correction_type"),
                new Labels((String) row.get("previous_subject_type"), (String) row.get("previous_attribute"),
                        (String) row.get("previous_polarity")),
                "DISMISS".equals(row.get("correction_type")) ? null
                        : new Labels((String) row.get("new_subject_type"), (String) row.get("new_attribute"),
                        (String) row.get("new_polarity")),
                (String) row.get("reason"), number(row.get("actor_id")), instant(row.get("created_at")))).toList();
    }

    private RunView run(long org, long runId) {
        Map<String, Object> row = db.queryForMap("SELECT * FROM voc_extraction_runs WHERE organization_id=? AND id=?", org, runId);
        return new RunView(runId, (String) row.get("status"), (String) row.get("provider"), (String) row.get("model"),
                (String) row.get("prompt_version"), (String) row.get("taxonomy_version"),
                (int) number(row.get("proposed_count")), (int) number(row.get("saved_count")),
                jsonNode(row.get("rejected_items")), (String) row.get("failure_code"), longOrNull(row.get("latency_ms")),
                instant(row.get("created_at")));
    }

    // ── 교정 ─────────────────────────────────────────────────────────────

    /** 값 바꾸기(RELABEL) 또는 의견 아님(DISMISS). 원래 분류는 그대로 두고 교정을 추가만 한다. */
    public ObservationView correct(long org, long actorId, long observationId, String type, String subjectType,
                                   String attribute, String polarity, String reason) {
        Actor actor = member(org, actorId);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.* FROM (" + CURRENT_VALUES + " WHERE o.organization_id=? AND o.id=?) v", org, observationId);
        if (rows.isEmpty()) throw notFound();
        Map<String, Object> current = rows.get(0);
        requireCorrector(actor, longOrNull(current.get("conversation_id")));
        String trimmed = requireReason(reason);
        if (!"RELABEL".equals(type) && !"DISMISS".equals(type)) {
            throw badRequest("VOC_INVALID_CORRECTION", "교정 종류는 RELABEL 또는 DISMISS입니다.");
        }
        Labels saved = "RELABEL".equals(type) ? new Labels(subjectType, attribute, polarity) : null;
        if (saved != null && !taxonomy.valid(subjectType, attribute, polarity)) {
            throw badRequest("VOC_INVALID_LABEL", "분류 값 목록에 없는 대상·속성·감정 신호입니다.");
        }
        tx.executeWithoutResult(status -> {
            // 같은 조각의 교정을 줄 세운다. 행 잠금은 UPDATE Trigger를 부르지 않는다.
            // 잠근 뒤 현재 값을 다시 읽어야 동시에 들어온 두 번째 "의견 아님"이 409가 되고 이전 값이 정확하다.
            db.queryForList("SELECT id FROM voc_observations WHERE organization_id=? AND id=? FOR UPDATE",
                    org, observationId);
            Map<String, Object> locked = db.queryForMap(
                    "SELECT v.* FROM (" + CURRENT_VALUES + " WHERE o.organization_id=? AND o.id=?) v", org, observationId);
            boolean dismissed = Boolean.TRUE.equals(locked.get("dismissed"));
            Labels previous = new Labels((String) locked.get("subject_type"), (String) locked.get("attribute"),
                    (String) locked.get("polarity"));
            if (saved != null && !dismissed && saved.equals(previous)) {
                throw badRequest("VOC_NO_CHANGE", "현재 값과 같습니다.");
            }
            if (saved == null && dismissed) throw conflict("VOC_ALREADY_DISMISSED", "이미 의견 아님으로 처리했습니다.");
            db.update("""
                    INSERT INTO classification_corrections(organization_id, observation_id, correction_type, taxonomy_version,
                        previous_subject_type, previous_attribute, previous_polarity,
                        new_subject_type, new_attribute, new_polarity, reason, actor_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, org, observationId, type, taxonomy.version(), previous.subjectType(), previous.attribute(),
                    previous.polarity(), saved == null ? null : saved.subjectType(), saved == null ? null : saved.attribute(),
                    saved == null ? null : saved.polarity(), trimmed, actorId);
            audit(org, observationId, "voc.observation.corrected", actorId, trimmed,
                    Map.of("type", type, "previous", previous, "next", saved == null ? Map.of() : saved));
        });
        return observationView(org, observationId);
    }

    /** AI가 놓친 의견을 사람이 추가한다. 성공한 AI 분석이 있는 원천에만 허용한다(중복 방지). */
    public ObservationView addHuman(long org, long actorId, long sourceId, Integer spanStart, Integer spanEnd,
                                    String subjectType, String attribute, String polarity, String reason) {
        Actor actor = member(org, actorId);
        Map<String, Object> source = sourceRow(org, sourceId);
        requireCorrector(actor, longOrNull(source.get("conversation_id")));
        String trimmed = requireReason(reason);
        if (!hasSuccess(org, sourceId)) {
            throw conflict("VOC_NOT_EXTRACTED", "AI 분석이 끝난 원천에만 의견을 추가할 수 있습니다.");
        }
        String text = (String) source.get("original_text");
        int length = text.codePointCount(0, text.length());
        if (spanStart == null || spanEnd == null || spanStart < 0 || spanEnd <= spanStart || spanEnd > length) {
            throw badRequest("VOC_SPAN_OUT_OF_RANGE", "원문 구간이 원문 범위를 벗어났습니다.");
        }
        if (!taxonomy.valid(subjectType, attribute, polarity)) {
            throw badRequest("VOC_INVALID_LABEL", "분류 값 목록에 없는 대상·속성·감정 신호입니다.");
        }
        String quote = substring(text, spanStart, spanEnd);
        Long observationId = tx.execute(status -> {
            Long id = db.queryForObject("""
                    INSERT INTO voc_observations(organization_id, source_id, origin, span_start, span_end, quote, reason, created_by)
                    VALUES (?, ?, 'HUMAN', ?, ?, ?, ?, ?) RETURNING id
                    """, Long.class, org, sourceId, spanStart, spanEnd, quote, trimmed, actorId);
            db.update("""
                    INSERT INTO voc_classifications(organization_id, observation_id, taxonomy_version, subject_type,
                                                    attribute, polarity, origin)
                    VALUES (?, ?, ?, ?, ?, ?, 'HUMAN')
                    """, org, id, taxonomy.version(), subjectType, attribute, polarity);
            audit(org, id, "voc.observation.added", actorId, trimmed,
                    Map.of("sourceId", sourceId, "spanStart", spanStart, "spanEnd", spanEnd));
            return id;
        });
        return observationView(org, observationId);
    }

    private ObservationView observationView(long org, long observationId) {
        Map<String, Object> row = db.queryForMap(
                "SELECT v.* FROM (" + CURRENT_VALUES + " WHERE o.organization_id=? AND o.id=?) v", org, observationId);
        return observation(row, corrections(org, observationId));
    }

    private void audit(long org, long observationId, String eventType, long actorId, String reason, Map<String, ?> payload) {
        try {
            db.update("""
                    INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id,
                                             reason, payload)
                    VALUES (?, 'VOC_OBSERVATION', ?, ?, 'USER', ?, ?, CAST(? AS jsonb))
                    """, org, observationId, eventType, actorId, reason, json.writeValueAsString(payload));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("감사 이력을 만들 수 없습니다.", exception);
        }
    }

    // ── 공통 ─────────────────────────────────────────────────────────────

    public void requireMember(long org, long actorId) {
        member(org, actorId);
    }

    private Actor member(long org, long actorId) {
        List<String> roles = db.queryForList(
                "SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        }
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    private static void requireManager(Actor actor) {
        if (!actor.isManager()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "운영 관리자 권한 또는 팀장만 실행할 수 있습니다.");
        }
    }

    /** REQUIREMENTS 5절 "VOC 분류 교정": 팀장·운영 관리자는 전체, 상담사는 현재 담당 Case의 의견만 */
    private void requireCorrector(Actor actor, Long conversationId) {
        // CS/CX 관리자도 교정한다(CONTRACTS 10.4, 설계 v6 D3). 기획자는 교정하지 않는다
        if (actor.isManager() || actor.role() == Actor.Role.CX_MANAGER) return;
        if (actor.role() == Actor.Role.AGENT && conversationId != null) {
            List<Long> assignee = db.queryForList(
                    "SELECT assigned_user_id FROM conversations WHERE organization_id=? AND id=? AND assigned_user_id IS NOT NULL",
                    Long.class, actor.organizationId(), conversationId);
            if (!assignee.isEmpty() && assignee.get(0).equals(actor.actorId())) return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "담당 Case의 의견만 교정할 수 있습니다.");
    }

    private Map<String, Object> sourceRow(long org, long sourceId) {
        List<Map<String, Object>> rows = db.queryForList("SELECT * FROM voc_sources WHERE organization_id=? AND id=?", org, sourceId);
        if (rows.isEmpty()) throw notFound();
        return rows.get(0);
    }

    private boolean hasSuccess(long org, long sourceId) {
        Integer count = db.queryForObject("""
                SELECT count(*) FROM voc_extraction_runs
                WHERE organization_id=? AND source_id=? AND status IN ('SUCCEEDED', 'PARTIAL')
                """, Integer.class, org, sourceId);
        return count != null && count > 0;
    }

    private ReentrantLock lockFor(long org) {
        return locks.computeIfAbsent(org, key -> new ReentrantLock());
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.isBlank()) throw badRequest("VOC_REASON_REQUIRED", "사유를 입력해 주세요.");
        String trimmed = reason.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > 300) {
            throw badRequest("VOC_REASON_TOO_LONG", "사유는 300자 이하로 입력해 주세요.");
        }
        return trimmed;
    }

    /** 코드 포인트 기준 [start, end) */
    static String substring(String text, int start, int end) {
        int from = text.offsetByCodePoints(0, start);
        int to = text.offsetByCodePoints(from, end - start);
        return text.substring(from, to);
    }

    /** 조각이 시작하는 위치의 원래 메시지. 메시지 사이 빈 줄에서 시작하면 다음 메시지 */
    static Long messageAt(JsonNode segments, int start) {
        if (segments == null || !segments.isArray()) return null;
        for (JsonNode segment : segments) {
            if (start < segment.path("end").asInt()) return segment.path("messageId").asLong();
        }
        return null;
    }

    private JsonNode jsonNode(Object value) {
        if (value == null) return null;
        try {
            return json.readTree(value.toString());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("JSON 열을 읽을 수 없습니다.", exception);
        }
    }

    private static Integer integer(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt() ? node.intValue() : null;
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    private static int bound(Integer value, int min, int max, int fallback) {
        if (value == null) return fallback;
        if (value < min || value > max) {
            throw badRequest("INVALID_REQUEST", "limit/size는 " + min + "~" + max + " 사이여야 합니다.");
        }
        return value;
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static Long longOrNull(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.time.OffsetDateTime offset) return offset.toInstant();
        return Instant.parse(value.toString());
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "VOC_NOT_FOUND", "대상을 찾을 수 없습니다.");
    }

    private static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }
}
