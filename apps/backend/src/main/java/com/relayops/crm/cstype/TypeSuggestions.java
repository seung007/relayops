package com.relayops.crm.cstype;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ax.CsRouteMap;
import com.relayops.crm.state.CrmProfile;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 상담 유형 모델 예측·직원 확정 기록(설계서 5부 3장 "Java 쪽 예측·확정 기록"). 입력을 고정해 요청하고, 응답을 요청과 대조하고,
 * 저장 직전에 상담이 바뀌었거나 직원 확정이 생겼으면 늦은 예측으로 덮지 않는다(STALE). 처리 경로·권한·자동 발송은 바꾸지 않는다.
 */
@Service
@Profile(CrmProfile.WITH_F0)
public class TypeSuggestions {
    public static final String TAXONOMY = "cs-route-map-v1";

    public record Request(String requestId, String organizationId, String sourceId, long sourceRevision, List<String> texts, String inputCutoff,
                          String taxonomyVersion, List<String> allowedModelVersions) {}

    public record Score(String type, double score) {}

    public record Reply(String requestId, String suggestedType, List<Score> scores, boolean rejected, String reason, String modelVersion,
                        String inputHash, double elapsedMs) {}

    @FunctionalInterface
    public interface Classifier {
        Reply classify(Request request);
    }

    /**
     * 회사 단위 제안 범위. 합성 설정에서만 빈이 있고(실제 회사 DB에는 없음), 전체 단계가 SHADOW인 모델을 그 회사에서만 SUGGEST로 본다.
     * 빈이 없으면 전체 단계 그대로다.
     */
    public interface StageScope {
        Optional<String> stage(long organizationId, String modelVersion);

        /** 화면에 함께 보일 합성 평가 요약(저장값 그대로). */
        Optional<Map<String, Object>> evaluation(long organizationId, String modelVersion);
    }

    public record Snapshot(long sourceRevision, String inputCutoff, List<String> texts) {}

    public enum Result { STORED, STALE, NO_INPUT, NO_ALLOWED_MODEL, CLASSIFIER_FAILED, MISMATCH }

    public record Outcome(Result result, Long predictionId, String status) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Optional<StageScope> scope;

    TypeSuggestions(JdbcTemplate db, TransactionTemplate transaction, ObjectMapper json, org.springframework.beans.factory.ObjectProvider<StageScope> scope) {
        this.db = db;
        this.transaction = transaction;
        this.json = json;
        this.scope = Optional.ofNullable(scope.getIfAvailable());
    }

    public Optional<StageScope> scope() {
        return scope;
    }

    /** 지금 이 회사에서 그 모델이 제안 단계인가(전체 단계, 합성 범위가 있으면 회사 범위). 이미 저장된 제안을 보이거나 받아들일 때 다시 본다. */
    public boolean suggesting(long organizationId, String modelVersion) {
        String stage = db.queryForList("SELECT stage FROM ml_model_versions WHERE model_version = ? AND taxonomy_version = ?", String.class,
                modelVersion, TAXONOMY).stream().findFirst().orElse(null);
        if (stage == null || "BLOCKED".equals(stage)) return false;
        if (scope.isPresent()) stage = scope.get().stage(organizationId, modelVersion).orElse(stage);
        return "SUGGEST".equals(stage);
    }

    public static boolean knownType(String type) {
        return CsRouteMap.CS_TYPES.contains(type) || CsRouteMap.UNKNOWN.equals(type);
    }

    /** 원천 판 = 삭제·내부 아닌 고객 글 중 가장 큰 글 번호. 글은 마지막 1~3개(오래된 순). */
    public Optional<Snapshot> snapshot(long organizationId, long conversationId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT id, body, created_at FROM messages
                WHERE organization_id = ? AND conversation_id = ? AND sender_type = 'CUSTOMER' AND NOT is_internal AND deleted_at IS NULL
                ORDER BY id DESC LIMIT 3""", organizationId, conversationId);
        if (rows.isEmpty()) return Optional.empty();
        List<String> texts = new ArrayList<>();
        for (int i = rows.size() - 1; i >= 0; i--) texts.add((String) rows.get(i).get("body"));
        Map<String, Object> last = rows.get(0);
        return Optional.of(new Snapshot(((Number) last.get("id")).longValue(), ((Timestamp) last.get("created_at")).toInstant().toString(), texts));
    }

    public long currentRevision(long organizationId, long conversationId) {
        return snapshot(organizationId, conversationId).map(Snapshot::sourceRevision).orElse(0L);
    }

    public Outcome suggest(long organizationId, long conversationId, Classifier classifier) {
        Optional<Snapshot> snapshot = snapshot(organizationId, conversationId);
        if (snapshot.isEmpty()) return new Outcome(Result.NO_INPUT, null, null);
        Map<String, String> stages = new java.util.HashMap<>();
        db.query("SELECT model_version, stage FROM ml_model_versions WHERE taxonomy_version = ? AND stage IN ('SHADOW', 'SUGGEST')",
                rs -> { stages.put(rs.getString(1), rs.getString(2)); }, TAXONOMY);
        if (stages.isEmpty()) return new Outcome(Result.NO_ALLOWED_MODEL, null, null);
        scope.ifPresent(s -> stages.replaceAll((model, stage) -> s.stage(organizationId, model).orElse(stage)));

        Snapshot input = snapshot.get();
        Request request = new Request(UUID.randomUUID().toString(), Long.toString(organizationId), Long.toString(conversationId), input.sourceRevision(),
                input.texts(), input.inputCutoff(), TAXONOMY, List.copyOf(new java.util.TreeSet<>(stages.keySet())));
        Instant requestedAt = Instant.now();
        Reply reply;
        try {
            reply = classifier.classify(request);
        } catch (RuntimeException failure) {
            return new Outcome(Result.CLASSIFIER_FAILED, null, null); // 기존 경로(사람 판단) 그대로
        }
        String expectedHash = inputHash(request.sourceId(), request.sourceRevision(), request.inputCutoff(), request.texts());
        if (reply == null || !request.requestId().equals(reply.requestId()) || !stages.containsKey(reply.modelVersion())
                || !expectedHash.equals(reply.inputHash()) || !knownType(reply.suggestedType())) {
            return new Outcome(Result.MISMATCH, null, null);
        }

        return transaction.execute(tx -> {
            db.queryForList("SELECT id FROM conversations WHERE organization_id = ? AND id = ? FOR UPDATE", organizationId, conversationId);
            boolean changed = currentRevision(organizationId, conversationId) != input.sourceRevision();
            boolean decidedSince = db.queryForObject("""
                    SELECT count(*) FROM ml_type_decisions WHERE organization_id = ? AND conversation_id = ? AND created_at >= ?""",
                    Integer.class, organizationId, conversationId, Timestamp.from(requestedAt)) > 0;
            String status = changed || decidedSince ? "STALE" : ("SUGGEST".equals(stages.get(reply.modelVersion())) ? "SUGGESTED" : "SHADOW");
            String scores;
            try {
                scores = json.writeValueAsString(reply.scores() == null ? List.of() : reply.scores());
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            List<Long> ids = db.queryForList("""
                    INSERT INTO ml_predictions(organization_id, conversation_id, source_revision, input_cutoff, input_hash, request_id, model_version,
                        suggested_type, scores, rejected, reason, elapsed_ms, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                    ON CONFLICT (organization_id, conversation_id, source_revision, model_version) DO NOTHING RETURNING id""", Long.class,
                    organizationId, conversationId, input.sourceRevision(), input.inputCutoff(), expectedHash, request.requestId(), reply.modelVersion(),
                    reply.suggestedType(), scores, reply.rejected(), reply.reason(), reply.elapsedMs(), status);
            Long id = ids.isEmpty() ? db.queryForObject("""
                    SELECT id FROM ml_predictions WHERE organization_id = ? AND conversation_id = ? AND source_revision = ? AND model_version = ?""",
                    Long.class, organizationId, conversationId, input.sourceRevision(), reply.modelVersion()) : ids.get(0);
            return new Outcome("STALE".equals(status) ? Result.STALE : Result.STORED, id, status);
        });
    }

    /** Python `app.cstype.model.input_hash`와 같은 규칙: json.dumps([sourceId, sourceRevision, inputCutoff, texts], ensure_ascii=False)의 sha256. */
    public static String inputHash(String sourceId, long sourceRevision, String inputCutoff, List<String> texts) {
        StringBuilder out = new StringBuilder("[");
        pyString(out, sourceId);
        out.append(", ").append(sourceRevision).append(", ");
        pyString(out, inputCutoff);
        out.append(", [");
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) out.append(", ");
            pyString(out, texts.get(i));
        }
        out.append("]]");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Python json 문자열 표기(ensure_ascii=False): 따옴표·역빗금·제어 문자만 이스케이프, 제어 문자는 소문자 \\u00xx. */
    private static void pyString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}
