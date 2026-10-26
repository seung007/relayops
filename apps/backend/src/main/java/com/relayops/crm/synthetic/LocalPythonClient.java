package com.relayops.crm.synthetic;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.ax.PolicyEvidenceVerifier;
import com.relayops.ax.PolicyIndexGenerations;
import com.relayops.crm.cstype.TypeSuggestions;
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

    public LocalPythonClient(@Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
                             @Value("${relayops.ai.service-token:}") String token, SyntheticEnvironmentGuard guard) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).defaultHeader(TOKEN_HEADER, token).build();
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
