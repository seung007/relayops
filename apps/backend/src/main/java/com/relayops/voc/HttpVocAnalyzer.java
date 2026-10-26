package com.relayops.voc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.security.AiCallGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.Map;

/**
 * 의견 분석 호출. 시간 제한은 MVP 1 분석(12초)과 따로 60초다(ADR-051 결정 7).
 * 422는 형식 오류, 그 밖의 응답 없음·5xx는 Provider 장애로 기록한다.
 */
@Component
public class HttpVocAnalyzer implements VocAnalyzer {
    private final RestClient client;
    private final ObjectMapper json;
    private final boolean enabled;

    public HttpVocAnalyzer(ObjectMapper json,
                           @Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
                           @Value("${relayops.ai.enabled:false}") boolean enabled,
                           @Value("${relayops.voc.timeout-seconds:60}") long timeoutSeconds, AiCallGate aiCalls) {
        this.json = json;
        this.enabled = aiCalls.permits(enabled);
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public Result analyze(Map<String, Object> request) {
        long started = System.nanoTime();
        if (!enabled) return Result.failed("PROVIDER_DISABLED", 0);
        try {
            String body = client.post().uri("/ai/voc/observations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(String.class);
            JsonNode node = json.readTree(body == null ? "null" : body);
            return Result.ok(node, elapsed(started));
        } catch (RestClientResponseException exception) {
            String code = exception.getStatusCode().value() == 422 ? "INVALID_AI_OUTPUT" : "PROVIDER_FAILURE";
            return Result.failed(code, elapsed(started));
        } catch (RestClientException exception) {
            return Result.failed("PROVIDER_FAILURE", elapsed(started));
        } catch (Exception exception) {
            return Result.failed("INVALID_AI_OUTPUT", elapsed(started));
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
