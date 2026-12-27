package com.relayops.ddaiga;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.crm.cstype.TypeSuggestions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 사이트로 돌려보내기(설계서 2부 10장). 상담사 공개 답(사람이 쓴 AGENT 글, 내부 메모 아님)은 고정 replyRef로, 유형 제안·상담사 확정은 고정 labelRef로 보낸다.
 * 답은 지금 값(본문·지움·고친 시각·상태)의 지문이 마지막으로 200을 받은 지문과 다를 때만 보내서 고침·지움·종료가 한 번씩만 반영된다. 분류는 한 번만 보낸다.
 * 연결 실패·시간 초과·5xx·503은 늘어나는 간격으로 다시, 400·404는 그 항목만 멈추고, 401은 두 방향 모두 멈춘다.
 * AI가 쓴 글·시스템 글·내부 메모는 보내는 표에 들어가지 않는다.
 */
@Component
public class DdaigaOutbound {
    private static final Logger log = LoggerFactory.getLogger(DdaigaOutbound.class);
    static final int BODY_MAX = 4000;
    static final int BATCH = 200;
    static final Duration FIRST_RETRY = Duration.ofSeconds(30);
    static final Duration MAX_RETRY = Duration.ofMinutes(30);

    public record Result(String code, int sent, int retried, int stopped) {}

    private enum Outcome { SENT, RETRY, STOP_ITEM, HALT }

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DdaigaSiteClient site;
    private final DdaigaSyncLog syncLog;
    private final HumanOnlyTenants tenants;

    /** 보내는 본문 전용. 앱 기본 설정은 null 칸을 빼지만, 약속의 답 본문은 editedAt을 null로라도 늘 싣는다. */
    private final ObjectMapper payloads = new ObjectMapper();

    public DdaigaOutbound(JdbcTemplate db, ObjectMapper json, DdaigaSiteClient site, DdaigaSyncLog syncLog, HumanOnlyTenants tenants) {
        this.db = db;
        this.json = json;
        this.site = site;
        this.syncLog = syncLog;
        this.tenants = tenants;
    }

    /** n번째 실패 뒤 기다릴 시간: 30초에서 두 배씩, 최대 30분. */
    static Duration backoff(int failedAttempts) {
        long seconds = FIRST_RETRY.toSeconds() << Math.min(10, Math.max(0, failedAttempts - 1));
        return Duration.ofSeconds(Math.min(seconds, MAX_RETRY.toSeconds()));
    }

    public Result runOnce() {
        Long org = tenants.organizationId(HumanOnlyTenants.DDAIGA).orElse(null);
        if (org == null) return new Result("NO_TENANT", 0, 0, 0);
        String halted = syncLog.outboundHalted(org);
        if (halted != null) return new Result("HALTED_" + halted, 0, 0, 0);
        enroll(org);
        int[] counts = new int[3];
        String code = sendReplies(org, counts);
        if ("OK".equals(code)) code = sendLabels(org, counts);
        return new Result(code, counts[0], counts[1], counts[2]);
    }

    /** 보낼 표에 새 공개 답과 새 분류를 더한다. 이미 있으면 그대로(고정 번호 유지). */
    void enroll(long org) {
        db.update("""
                INSERT INTO ddaiga_outbound_replies(message_id, organization_id, conversation_id)
                SELECT m.id, m.organization_id, m.conversation_id FROM messages m
                JOIN ddaiga_conversations dc ON dc.conversation_id = m.conversation_id AND dc.organization_id = m.organization_id
                WHERE m.organization_id = ? AND m.sender_type = 'AGENT' AND m.generated_by = 'HUMAN' AND NOT m.is_internal AND m.sender_id IS NOT NULL
                ON CONFLICT (message_id) DO NOTHING""", org);
        db.update("""
                INSERT INTO ddaiga_outbound_labels(organization_id, source, source_id, conversation_id)
                SELECT p.organization_id, 'ai', p.id, p.conversation_id FROM ml_predictions p
                JOIN ddaiga_conversations dc ON dc.conversation_id = p.conversation_id AND dc.organization_id = p.organization_id
                WHERE p.organization_id = ? AND p.status IN ('SHADOW', 'SUGGESTED')
                ON CONFLICT (source, source_id) DO NOTHING""", org);
        db.update("""
                INSERT INTO ddaiga_outbound_labels(organization_id, source, source_id, conversation_id)
                SELECT d.organization_id, 'human', d.id, d.conversation_id FROM ml_type_decisions d
                JOIN ddaiga_conversations dc ON dc.conversation_id = d.conversation_id AND dc.organization_id = d.organization_id
                WHERE d.organization_id = ?
                ON CONFLICT (source, source_id) DO NOTHING""", org);
    }

    private String sendReplies(long org, int[] counts) {
        // 상태: 닫힌 상담의 가장 늦은 공개 답만 closed, 나머지는 answered. 고친 시각 = 고친 시각과 지운 시각 중 늦은 것.
        // 사이트는 가장 늦은 답(고친 시각, 없으면 쓴 시각)의 상태를 문의 상태로 쓴다. 번호가 아니라 그 시각으로 골라야 앞의 답을 나중에 고친 상담도 끝난다
        List<Map<String, Object>> due = db.queryForList("""
                WITH pub AS (
                    SELECT m.id, m.body, m.created_at, greatest(m.edited_at, m.deleted_at) AS edited_at, m.deleted_at IS NOT NULL AS deleted,
                           CASE WHEN c.status = 'CLOSED' AND m.id = first_value(m.id) OVER (PARTITION BY m.conversation_id
                                     ORDER BY coalesce(greatest(m.edited_at, m.deleted_at), m.created_at) DESC, m.id DESC) THEN 'closed' ELSE 'answered' END AS status
                    FROM messages m JOIN conversations c ON c.id = m.conversation_id AND c.organization_id = m.organization_id
                    WHERE m.organization_id = ? AND m.sender_type = 'AGENT' AND m.generated_by = 'HUMAN' AND NOT m.is_internal AND m.sender_id IS NOT NULL
                      AND m.conversation_id IN (SELECT conversation_id FROM ddaiga_conversations WHERE organization_id = ?)
                ), wanted AS (
                    SELECT p.*, md5(p.body || '|' || p.deleted::text || '|' || coalesce(extract(epoch FROM p.edited_at)::text, '') || '|' || p.status) AS fingerprint
                    FROM pub p
                )
                SELECT r.message_id, r.reply_ref::text AS reply_ref, r.failed_attempts, dc.inquiry_ref::text AS inquiry_ref,
                       w.body, w.created_at, w.edited_at, w.deleted, w.status, w.fingerprint
                FROM ddaiga_outbound_replies r
                JOIN wanted w ON w.id = r.message_id
                JOIN ddaiga_conversations dc ON dc.conversation_id = r.conversation_id
                WHERE r.organization_id = ? AND r.stopped_reason IS NULL AND r.next_attempt_at <= now()
                  AND w.fingerprint IS DISTINCT FROM r.sent_fingerprint
                ORDER BY r.message_id LIMIT ?""", org, org, org, BATCH);
        for (Map<String, Object> row : due) {
            long messageId = ((Number) row.get("message_id")).longValue();
            String body = (String) row.get("body");
            if (body.codePointCount(0, body.length()) > BODY_MAX) {
                stopReply(org, messageId, "BODY_TOO_LONG", null);
                syncLog.append(org, DdaigaSyncLog.Direction.REPLY, 1, "STOP_BODY_TOO_LONG", null, 0);
                counts[2]++;
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("replyRef", row.get("reply_ref"));
            payload.put("inquiryRef", row.get("inquiry_ref"));
            payload.put("body", body);
            payload.put("createdAt", ((Timestamp) row.get("created_at")).toInstant().toString());
            payload.put("editedAt", row.get("edited_at") == null ? null : ((Timestamp) row.get("edited_at")).toInstant().toString());
            payload.put("deleted", Boolean.TRUE.equals(row.get("deleted")));
            payload.put("status", row.get("status"));
            long started = System.nanoTime();
            DdaigaSiteClient.Reply reply;
            try {
                reply = site.postReply(write(payload));
            } catch (IOException transport) {
                retryReply(org, messageId, ((Number) row.get("failed_attempts")).intValue(), null);
                syncLog.append(org, DdaigaSyncLog.Direction.REPLY, 1, "RETRY_TRANSPORT", null, elapsed(started));
                counts[1]++;
                return "RETRY";
            }
            Outcome outcome = classify(reply.status());
            syncLog.append(org, DdaigaSyncLog.Direction.REPLY, 1, code(outcome, reply.status()), reply.status(), elapsed(started));
            switch (outcome) {
                case SENT -> {
                    db.update("""
                            UPDATE ddaiga_outbound_replies SET sent_fingerprint = ?, failed_attempts = 0, last_http_status = ?, last_sent_at = now()
                            WHERE message_id = ?""", row.get("fingerprint"), reply.status(), messageId);
                    counts[0]++;
                }
                case RETRY -> {
                    retryReply(org, messageId, ((Number) row.get("failed_attempts")).intValue(), reply.status());
                    counts[1]++;
                    return "RETRY"; // 사이트가 힘든 동안 나머지를 몰아 보내지 않는다
                }
                case STOP_ITEM -> {
                    stopReply(org, messageId, "HTTP_" + reply.status(), reply.status());
                    log.error("ddaiga reply stopped: site answered {} (message {})", reply.status(), messageId);
                    counts[2]++;
                }
                case HALT -> {
                    halt(org);
                    return "HALT_HTTP_401";
                }
            }
        }
        return "OK";
    }

    private String sendLabels(long org, int[] counts) {
        List<Map<String, Object>> due = db.queryForList("""
                SELECT l.id, l.label_ref::text AS label_ref, l.source, l.failed_attempts, dc.inquiry_ref::text AS inquiry_ref,
                       p.suggested_type, p.scores::text AS scores, p.rejected, p.reason AS ai_reason, p.model_version, p.created_at AS predicted_at,
                       d.decided_type, d.created_at AS decided_at
                FROM ddaiga_outbound_labels l
                JOIN ddaiga_conversations dc ON dc.conversation_id = l.conversation_id
                LEFT JOIN ml_predictions p ON l.source = 'ai' AND p.id = l.source_id
                LEFT JOIN ml_type_decisions d ON l.source = 'human' AND d.id = l.source_id
                WHERE l.organization_id = ? AND l.sent_at IS NULL AND l.stopped_reason IS NULL AND l.next_attempt_at <= now()
                ORDER BY l.id LIMIT ?""", org, BATCH);
        for (Map<String, Object> row : due) {
            long id = ((Number) row.get("id")).longValue();
            boolean ai = "ai".equals(row.get("source"));
            String type = (String) (ai ? row.get("suggested_type") : row.get("decided_type"));
            if (type == null || !TypeSuggestions.knownType(type)) {
                stopLabel(id, "INVALID_TYPE", null);
                syncLog.append(org, DdaigaSyncLog.Direction.LABEL, 1, "STOP_INVALID_TYPE", null, 0);
                counts[2]++;
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("labelRef", row.get("label_ref"));
            payload.put("inquiryRef", row.get("inquiry_ref"));
            payload.put("source", ai ? "ai" : "human");
            payload.put("type", type);
            if (ai) {
                Double confidence = confidence(json, (String) row.get("scores"), type);
                if (confidence != null) payload.put("confidence", confidence);
                payload.put("rejected", Boolean.TRUE.equals(row.get("rejected")));
                if (row.get("ai_reason") != null) payload.put("reason", row.get("ai_reason"));
                payload.put("modelVersion", row.get("model_version"));
            }
            // 상담사 확정의 사유는 직원 안쪽 기록이라 보내지 않는다. category는 아직 쓰지 않는 칸이라 넣지 않는다
            payload.put("createdAt", ((Timestamp) (ai ? row.get("predicted_at") : row.get("decided_at"))).toInstant().toString());
            long started = System.nanoTime();
            DdaigaSiteClient.Reply reply;
            try {
                reply = site.postLabel(write(payload));
            } catch (IOException transport) {
                retryLabel(id, ((Number) row.get("failed_attempts")).intValue(), null);
                syncLog.append(org, DdaigaSyncLog.Direction.LABEL, 1, "RETRY_TRANSPORT", null, elapsed(started));
                counts[1]++;
                return "RETRY";
            }
            Outcome outcome = classify(reply.status());
            syncLog.append(org, DdaigaSyncLog.Direction.LABEL, 1, code(outcome, reply.status()), reply.status(), elapsed(started));
            switch (outcome) {
                case SENT -> {
                    db.update("UPDATE ddaiga_outbound_labels SET sent_at = now(), failed_attempts = 0, last_http_status = ? WHERE id = ?", reply.status(), id);
                    counts[0]++;
                }
                case RETRY -> {
                    retryLabel(id, ((Number) row.get("failed_attempts")).intValue(), reply.status());
                    counts[1]++;
                    return "RETRY";
                }
                case STOP_ITEM -> {
                    stopLabel(id, "HTTP_" + reply.status(), reply.status());
                    log.error("ddaiga label stopped: site answered {} (label {})", reply.status(), id);
                    counts[2]++;
                }
                case HALT -> {
                    halt(org);
                    return "HALT_HTTP_401";
                }
            }
        }
        return "OK";
    }

    /** 제안 유형의 점수(없으면 가장 큰 점수), 0~1로 자른다. 점수가 없으면 넣지 않는다. */
    static Double confidence(ObjectMapper json, String scores, String type) {
        if (scores == null) return null;
        try {
            JsonNode list = json.readTree(scores);
            Double best = null;
            for (JsonNode score : list) {
                double value = score.path("score").asDouble(Double.NaN);
                if (Double.isNaN(value)) continue;
                if (type.equals(score.path("type").asText())) return Math.max(0, Math.min(1, value));
                best = best == null ? value : Math.max(best, value);
            }
            return best == null ? null : Math.max(0, Math.min(1, best));
        } catch (IOException e) {
            return null;
        }
    }

    private static Outcome classify(int status) {
        if (status >= 200 && status < 300) return Outcome.SENT;
        if (status == 401) return Outcome.HALT;
        if (status >= 500 || status == 429 || status == 408) return Outcome.RETRY;
        return Outcome.STOP_ITEM;
    }

    private static String code(Outcome outcome, int status) {
        return switch (outcome) {
            case SENT -> "OK";
            case RETRY -> "RETRY_HTTP_" + status;
            case STOP_ITEM -> "STOP_HTTP_" + status;
            case HALT -> "HALT_HTTP_401";
        };
    }

    private void halt(long org) {
        syncLog.haltAll(org, "AUTH_401");
        log.error("ddaiga sync halted: site answered 401 (check DDAIGA_SYNC_SECRET)");
    }

    private void retryReply(long org, long messageId, int failedAttempts, Integer status) {
        db.update("""
                UPDATE ddaiga_outbound_replies SET failed_attempts = failed_attempts + 1, retries_total = retries_total + 1,
                       next_attempt_at = now() + make_interval(secs => ?), last_http_status = ? WHERE message_id = ?""",
                (double) backoff(failedAttempts + 1).toSeconds(), status, messageId);
    }

    private void stopReply(long org, long messageId, String reason, Integer status) {
        db.update("UPDATE ddaiga_outbound_replies SET stopped_reason = ?, last_http_status = ? WHERE message_id = ?", reason, status, messageId);
    }

    private void retryLabel(long id, int failedAttempts, Integer status) {
        db.update("""
                UPDATE ddaiga_outbound_labels SET failed_attempts = failed_attempts + 1, retries_total = retries_total + 1,
                       next_attempt_at = now() + make_interval(secs => ?), last_http_status = ? WHERE id = ?""",
                (double) backoff(failedAttempts + 1).toSeconds(), status, id);
    }

    private void stopLabel(long id, String reason, Integer status) {
        db.update("UPDATE ddaiga_outbound_labels SET stopped_reason = ?, last_http_status = ? WHERE id = ?", reason, status, id);
    }

    private String write(Map<String, Object> payload) {
        try {
            return payloads.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
