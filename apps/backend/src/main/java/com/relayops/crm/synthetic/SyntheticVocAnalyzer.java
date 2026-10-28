package com.relayops.crm.synthetic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.voc.VocAnalyzer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * 합성 설정의 고객 의견 분석(부록 B-8 "CRM 합성 통합 검증 설정"). 순수 f0의 AI 호출 차단(AiCallGate)은 그대로 두고, 합성 설정에서만
 * 시작 검사(SyntheticEnvironmentGuard: 합성 회사만·loopback 또는 허용한 내부 이름·서비스 토큰)를 통과한 로컬 Python의 의견 분석을 부른다.
 * 유료 LLM으로 나가지 않게 응답의 분석기가 로컬 규칙 기준선(local-baseline)이나 세계 정답 분석기(world-gold)가 아니면 저장하지 않고 실패로 남긴다.
 */
@Component
@Primary
@Profile(CrmSynthetic.WITH_F0_CRM)
public class SyntheticVocAnalyzer implements VocAnalyzer {
    static final Set<String> LOCAL_PROVIDERS = Set.of("local-baseline", "world-gold");
    private final RestClient client;
    private final ObjectMapper json;

    public SyntheticVocAnalyzer(ObjectMapper json, SyntheticEnvironmentGuard guard,
                                @Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
                                @Value("${relayops.ai.service-token:}") String token,
                                @Value("${relayops.voc.timeout-seconds:60}") long timeoutSeconds) {
        this.json = json;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).defaultHeader(LocalPythonClient.TOKEN_HEADER, token).build();
    }

    @Override
    public Result analyze(Map<String, Object> request) {
        long started = System.nanoTime();
        try {
            String body = client.post().uri("/ai/voc/observations").contentType(MediaType.APPLICATION_JSON).body(request).retrieve().body(String.class);
            JsonNode node = json.readTree(body == null ? "null" : body);
            if (!LOCAL_PROVIDERS.contains(node.path("provider").asText())) return new Result(null, "PROVIDER_NOT_LOCAL", elapsed(started));
            return new Result(node, null, elapsed(started));
        } catch (RestClientResponseException exception) {
            return new Result(null, exception.getStatusCode().value() == 422 ? "INVALID_AI_OUTPUT" : "PROVIDER_FAILURE", elapsed(started));
        } catch (RestClientException exception) {
            return new Result(null, "PROVIDER_FAILURE", elapsed(started));
        } catch (Exception exception) {
            return new Result(null, "INVALID_AI_OUTPUT", elapsed(started));
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
