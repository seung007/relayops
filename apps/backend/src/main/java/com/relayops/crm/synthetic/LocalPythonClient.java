package com.relayops.crm.synthetic;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.ax.PolicyEvidenceVerifier;
import com.relayops.ax.PolicyIndexGenerations;
import com.relayops.crm.cstype.TypeSuggestions;
import com.relayops.security.RequestIdFilter;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 합성 설정의 로컬 Python 호출(부록 B-8 "CRM 합성 통합 검증 설정"·"정책 내용 검증 첫 구현", 5부 3장 "Java 쪽 예측·확정 기록").
 * 주소는 시작 검사가 loopback으로 막고, 서비스 자격증명 머리글을 붙인다. 유료 LLM·외부 호출은 하지 않는다.
 * 연결 3초·응답 5초를 넘기면 실패로 보고 부르는 쪽이 기존 경로(사람 판단·사용 중 판 유지)로 간다.
 */
@Component
@Profile(CrmSynthetic.WITH_F0_CRM)
public class LocalPythonClient implements PolicyIndexGenerations.Builder, TypeSuggestions.Classifier {
    static final String TOKEN_HEADER = "X-RelayOps-Service-Token";
    private final RestClient client;

    public LocalPythonClient(String baseUrl, String token, SyntheticEnvironmentGuard guard) {
        this(baseUrl, token, guard, RestClient.builder());
    }

    /** 서버의 RestClient.Builder를 받아 호출 지표(http.client.requests)와 추적 머리글(traceparent)이 붙게 한다(관측 R5). */
    @Autowired
    public LocalPythonClient(@Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
                             @Value("${relayops.ai.service-token:}") String token, SyntheticEnvironmentGuard guard, RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = builder.baseUrl(baseUrl).requestFactory(factory).defaultHeader(TOKEN_HEADER, token)
                // 같은 요청 번호를 Python 접근 로그에도 남겨 두 서비스 로그를 requestId 하나로 찾게 한다(관측 R5)
                .requestInterceptor((request, body, execution) -> {
                    String requestId = MDC.get(RequestIdFilter.MDC_KEY);
                    if (requestId != null) request.getHeaders().set(RequestIdFilter.HEADER, requestId);
                    return execution.execute(request, body);
                }).build();
    }

    @Override
    public PolicyIndexGenerations.Built build(long organizationId, String generationId, String manifestDigest, int expectedCount,
                                              List<PolicyIndexGenerations.Policy> policies) {
        JsonNode reply = client.put().uri("/ai/policy-generations/{org}/{gen}", organizationId, generationId).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("manifestDigest", manifestDigest, "expectedDocumentCount", expectedCount, "policies", policies))
                .retrieve().body(JsonNode.class);
        return new PolicyIndexGenerations.Built(reply.path("status").asText(), reply.path("documentCount").asInt(),
                reply.path("failureCode").isNull() ? null : reply.path("failureCode").asText(null));
    }

    public record Search(List<PolicyEvidenceVerifier.Hit> hits, int rejectedByRelevance) {}

    public Search search(long organizationId, String generationId, String query) {
        JsonNode reply = client.post().uri("/ai/policy-search").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("organizationId", Long.toString(organizationId), "generationId", generationId, "query", query, "limit", 3))
                .retrieve().body(JsonNode.class);
        List<PolicyEvidenceVerifier.Hit> hits = new ArrayList<>();
        reply.path("evidence").forEach(e -> hits.add(new PolicyEvidenceVerifier.Hit(e.path("policyId").asLong(), e.path("policyVersionId").asLong(),
                e.path("version").asText(), e.path("generationId").asText(), e.path("sourceRef").asText(), e.path("chunkNumber").asInt(),
                e.path("spanStart").asInt(), e.path("spanEnd").asInt(), e.path("chunkSha256").asText(), e.path("coverage").asDouble(),
                e.path("excerpt").asText())));
        return new Search(hits, reply.path("rejectedCount").asInt());
    }

    /** 사용 중 모델의 저장된 합성 평가 요약(Python이 묶음 파일에서 읽은 그대로). */
    public JsonNode evaluation() {
        return client.get().uri("/ai/cstype/evaluation").retrieve().body(JsonNode.class);
    }

    @Override
    public TypeSuggestions.Reply classify(TypeSuggestions.Request request) {
        JsonNode reply = client.post().uri("/ai/classify").contentType(MediaType.APPLICATION_JSON).body(request).retrieve().body(JsonNode.class);
        List<TypeSuggestions.Score> scores = new ArrayList<>();
        reply.path("scores").forEach(s -> scores.add(new TypeSuggestions.Score(s.path("type").asText(), s.path("score").asDouble())));
        return new TypeSuggestions.Reply(reply.path("requestId").asText(), reply.path("suggestedType").asText(), scores, reply.path("rejected").asBoolean(),
                reply.path("reason").isNull() ? null : reply.path("reason").asText(null), reply.path("modelVersion").asText(),
                reply.path("inputHash").asText(), reply.path("elapsedMs").asDouble());
    }
}
