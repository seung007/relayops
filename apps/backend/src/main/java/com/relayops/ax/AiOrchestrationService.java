package com.relayops.ax;

import com.relayops.security.AiCallGate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ddaiga.HumanOnlyTenants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class AiOrchestrationService {
    private static final Logger log = LoggerFactory.getLogger(AiOrchestrationService.class);

    /** AI 호출 실패를 Java 경로 입력으로 바꾼 결과 (CONTRACTS 4.2.1) */
    record Failure(String code, String stage, JsonNode detail) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final AxRoutingService routing;
    private final ContextSnapshotService snapshots;
    private final TransactionTemplate newTransaction;
    private final RestClient client;
    private final boolean enabled;
    private final HumanOnlyTenants humanOnly;

    public AiOrchestrationService(JdbcTemplate db, ObjectMapper json, AxRoutingService routing,
                                  ContextSnapshotService snapshots, PlatformTransactionManager transactions,
                                  @Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
                                  @Value("${relayops.ai.enabled:false}") boolean enabled,
                                  AiCallGate aiCalls, HumanOnlyTenants humanOnly) {
        this.db = db;
        this.humanOnly = humanOnly;
        this.json = json;
        this.routing = routing;
        this.snapshots = snapshots;
        this.newTransaction = new TransactionTemplate(transactions);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.enabled = aiCalls.permitsCsAnalysis(enabled);
        this.client = client(baseUrl, Duration.ofSeconds(12));
    }

    static RestClient client(String baseUrl, Duration readTimeout) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(2));
        requestFactory.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    /**
     * 응답 없이 끝난 호출을 분류한다. SimpleClientHttpRequestFactory는 읽기 시간 초과를 응답 상태를 읽는 단계에서
     * ResourceAccessException이 아닌 RestClientException으로 감싸 던지므로 원인 예외까지 본다.
     * 잘못된 JSON 본문은 네트워크 오류가 아니므로 호출 계약 실패로 남긴다.
     */
    static Failure classifyTransport(RestClientException exception) {
        if (exception instanceof ResourceAccessException) return new Failure("PROVIDER_FAILURE", "PROVIDER", null);
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException || cause instanceof java.net.SocketException) {
                return new Failure("PROVIDER_FAILURE", "PROVIDER", null);
            }
        }
        return new Failure("INVALID_AI_OUTPUT", "CALL_CONTRACT", null);
    }

    /**
     * 최신 고객 메시지를 분석한다. 호출자의 트랜잭션 안에서 불리면 커밋 뒤로 미룬다.
     * CONTRACTS 4.2.2: Python 호출 중에는 DB 잠금을 잡지 않는다. 분석 전에 맥락 스냅샷을 짧은 트랜잭션으로 남기고,
     * 응답을 받은 뒤 별도의 짧은 트랜잭션에서 현재 값과 비교해 발송한다.
     */
    public AxRoutingService.Decision analyzeLatest(long organizationId, long conversationId) {
        if (!enabled) {
            return null;
        }
        // 사람 전용 고객사(설계서 2부 10장)의 글은 상담 분석·경로 판정으로 보내지 않는다(자동 답변·재질문이 생기지 않게)
        if (humanOnly.isHumanOnly(organizationId)) {
            return null;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        runAnalysis(organizationId, conversationId);
                    } catch (RuntimeException exception) {
                        log.error("AI 분석 후처리 실패 case={}", conversationId, exception);
                    }
                }
            });
            return null;
        }
        return runAnalysis(organizationId, conversationId);
    }

    private AxRoutingService.Decision runAnalysis(long organizationId, long conversationId) {
        Prepared prepared = newTransaction.execute(status -> prepare(organizationId, conversationId));
        Context context = prepared.context();
        JsonNode analysis;
        try {
            client.put().uri("/ai/policies").body(prepared.policySync()).retrieve().toBodilessEntity();
            analysis = client.post()
                    .uri("/ai/analyze")
                    .body(context.analysisRequest())
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException exception) {
            return routeFailure(organizationId, conversationId, prepared,
                    classifyFailure(exception.getStatusCode().value(), exception.getResponseBodyAsString(), json));
        } catch (RestClientException exception) {
            return routeFailure(organizationId, conversationId, prepared, classifyTransport(exception));
        }

        Map<String, Object> routeRequest = new LinkedHashMap<>();
        routeRequest.put("triggerMessageId", context.triggerMessageId());
        routeRequest.put("orderId", context.orderId());
        routeRequest.put("contextSnapshotId", prepared.snapshotId());
        routeRequest.put("requestedOperation", requestedOperation(analysis));
        routeRequest.put("idempotencyKey", "case-" + conversationId + "-message-" + context.triggerMessageId());
        routeRequest.put("analysis", analysis);
        return newTransaction.execute(status -> routing.route(organizationId, conversationId, json.valueToTree(routeRequest)));
    }

    private AxRoutingService.Decision routeFailure(long organizationId, long conversationId, Prepared prepared,
                                                   Failure failure) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("runId", "failure-case-" + conversationId + "-snapshot-" + prepared.snapshotId());
        request.put("triggerMessageId", prepared.context().triggerMessageId());
        request.put("orderId", prepared.context().orderId());
        request.put("contextSnapshotId", prepared.snapshotId());
        request.put("failureCode", failure.code());
        request.put("failureStage", failure.stage());
        if (failure.detail() != null) request.put("failureDetail", failure.detail());
        return newTransaction.execute(status -> routing.route(organizationId, conversationId, json.valueToTree(request)));
    }

    /**
     * Python 오류 응답을 실패 코드·단계로 바꾼다. 검사 로직이 만든 422 본문만 답변 오류로 인정하고,
     * 알 수 없는 본문(예: FastAPI 요청 검증 오류)은 내용 오류로 추측하지 않고 호출 계약 실패로 기록한다.
     */
    static Failure classifyFailure(int status, String body, ObjectMapper json) {
        if (status >= 500) return new Failure("PROVIDER_FAILURE", "PROVIDER", null);
        if (status == 422 && body != null && !body.isBlank()) {
            try {
                JsonNode error = json.readTree(body).path("error");
                String stage = error.path("stage").asText("");
                if ("INVALID_AI_OUTPUT".equals(error.path("code").asText(""))
                        && ("SCHEMA".equals(stage) || "CONTENT".equals(stage))) {
                    return new Failure("INVALID_AI_OUTPUT", stage, error);
                }
            } catch (Exception ignored) {
                // 해석할 수 없는 본문은 아래의 호출 계약 실패로 기록한다
            }
        }
        return new Failure("INVALID_AI_OUTPUT", "CALL_CONTRACT", null);
    }

    private Prepared prepare(long organizationId, long conversationId) {
        Context context = context(organizationId, conversationId);
        long snapshotId = snapshots.capture(organizationId, conversationId, context.triggerMessageId(), context.orderId());
        return new Prepared(context, snapshotId, policySync(organizationId));
    }

    private Map<String, Object> policySync(long organizationId) {
        List<Map<String, Object>> policies = db.queryForList("""
                SELECT pd.id AS policy_id, pv.id AS policy_version_id, pv.version,
                       pd.title, pv.body, pie.index_version
                FROM policy_versions pv
                JOIN policy_documents pd ON pd.id = pv.policy_id AND pd.organization_id = pv.organization_id
                JOIN policy_index_entries pie ON pie.policy_version_id = pv.id
                    AND pie.organization_id = pv.organization_id AND pie.status = 'ACTIVE'
                WHERE pv.organization_id = ? AND pv.status = 'APPROVED'
                  AND pv.effective_from <= CURRENT_TIMESTAMP
                  AND (pv.effective_until IS NULL OR pv.effective_until > CURRENT_TIMESTAMP)
                ORDER BY pv.id
                """, organizationId);
        String indexVersion = policies.isEmpty() ? "empty" : String.valueOf(policies.get(0).get("index_version"));
        List<Map<String, Object>> payloadPolicies = policies.stream().map(row -> Map.<String, Object>of(
                "policyId", number(row, "policy_id"),
                "policyVersionId", number(row, "policy_version_id"),
                "version", "v" + number(row, "version"),
                "title", row.get("title"),
                "body", row.get("body"),
                "sourceRef", "policy://" + number(row, "policy_id") + "/v" + number(row, "version")
        )).toList();
        // 회사별 색인(부록 B-8 "회사별 정책 색인 첫 구현"): Python은 이 회사 행만 바꾸고 이 회사 행만 검색한다.
        return Map.of("organizationId", Long.toString(organizationId), "indexVersion", indexVersion, "policies", payloadPolicies);
    }

    private Context context(long organizationId, long conversationId) {
        Map<String, Object> conversation = db.queryForMap("""
                SELECT c.customer_id, cu.tier, cu.automation_excluded
                FROM conversations c JOIN customers cu ON cu.id = c.customer_id AND cu.organization_id = c.organization_id
                WHERE c.organization_id = ? AND c.id = ?
                """, organizationId, conversationId);
        List<Map<String, Object>> messageRows = db.queryForList("""
                SELECT id, sender_type, body, created_at FROM messages
                WHERE organization_id = ? AND conversation_id = ? AND is_internal = FALSE AND deleted_at IS NULL
                ORDER BY id
                """, organizationId, conversationId);
        List<Map<String, Object>> messages = messageRows.stream().map(row -> Map.<String, Object>of(
                "id", number(row, "id"),
                "senderType", row.get("sender_type"),
                "body", row.get("body"),
                "createdAt", row.get("created_at").toString()
        )).toList();
        long triggerMessageId = messageRows.stream()
                .filter(row -> "CUSTOMER".equals(row.get("sender_type")))
                .mapToLong(row -> number(row, "id")).max().orElseThrow();

        List<Map<String, Object>> orders = db.queryForList("""
                SELECT o.id, o.order_number, o.status, p.status AS payment_status,
                       f.status AS fulfillment_status, f.tracking_number, f.carrier, f.expected_ship_date, f.shipped_at,
                       o.status = 'PAID' AND p.status = 'PAID' AND f.status = 'READY' AS cancellable
                FROM orders o JOIN payments p ON p.order_id = o.id AND p.organization_id = o.organization_id
                JOIN fulfillments f ON f.order_id = o.id AND f.organization_id = o.organization_id
                WHERE o.organization_id = ? AND o.customer_id = ? ORDER BY o.id DESC LIMIT 1
                """, organizationId, number(conversation, "customer_id"));
        Map<String, Object> order = null;
        Long orderId = null;
        if (!orders.isEmpty()) {
            Map<String, Object> row = orders.get(0);
            orderId = number(row, "id");
            order = new LinkedHashMap<>();
            order.put("id", orderId);
            order.put("orderNumber", row.get("order_number"));
            order.put("status", row.get("status"));
            order.put("paymentStatus", row.get("payment_status"));
            order.put("fulfillmentStatus", row.get("fulfillment_status"));
            order.put("trackingNumber", row.get("tracking_number"));
            order.put("carrier", row.get("carrier"));
            order.put("expectedShipDate", row.get("expected_ship_date") == null ? null : row.get("expected_ship_date").toString());
            order.put("shippedAt", row.get("shipped_at") == null ? null
                    : ((java.sql.Timestamp) row.get("shipped_at")).toInstant().toString());
            order.put("cancellable", row.get("cancellable"));
        }

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("organizationId", Long.toString(organizationId));
        request.put("conversationId", conversationId);
        request.put("messages", messages);
        request.put("customer", Map.of(
                "id", number(conversation, "customer_id"),
                "tier", conversation.get("tier"),
                "authenticated", true,
                "automationExcluded", conversation.get("automation_excluded")
        ));
        request.put("order", order);
        request.put("legalJudgment", Map.of());
        request.put("policyQuery", policyQuery(latestCustomerBody(messageRows)));
        return new Context(triggerMessageId, orderId, request);
    }

    private String requestedOperation(JsonNode analysis) {
        return analysis != null && "REQUEST_CANCELLATION_APPROVAL".equals(analysis.path("recommendedAction").asText())
                ? "FULL_ORDER_CANCELLATION" : null;
    }

    private String latestCustomerBody(List<Map<String, Object>> rows) {
        for (int index = rows.size() - 1; index >= 0; index--) {
            if ("CUSTOMER".equals(rows.get(index).get("sender_type"))) {
                return String.valueOf(rows.get(index).get("body"));
            }
        }
        return "";
    }

    /**
     * 정책 검색어. 검색은 모든 낱말이 들어간 정책만 찾으므로, 설계서 7절 정책 제목(V9)에 실제로 있는 낱말로 좁힌다.
     * 유형 판정은 AI가 하고, 이 검색어는 근거 후보를 모으는 데만 쓴다.
     */
    static String policyQuery(String body) {
        if (containsAny(body, "취소", "없던 일", "안 받게")) return "취소";
        if (containsAny(body, "환불")) return "환불";
        if (containsAny(body, "배송비", "배송료", "배송 요금", "배송요금")) return "배송 요금";
        if (containsAny(body, "반품", "교환", "철회")) return "반품";
        if (containsAny(body, "배송", "택배", "송장", "도착", "어디쯤", "발송", "출고")) return "배송";
        return body;
    }

    private static boolean containsAny(String value, String... candidates) {
        for (String candidate : candidates) {
            if (value.contains(candidate)) return true;
        }
        return false;
    }

    private long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private record Context(long triggerMessageId, Long orderId, Map<String, Object> analysisRequest) {
    }

    private record Prepared(Context context, long snapshotId, Map<String, Object> policySync) {
    }
}
