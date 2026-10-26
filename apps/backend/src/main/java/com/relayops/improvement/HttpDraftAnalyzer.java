package com.relayops.improvement;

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

/** 의견 분석과 같은 Python 서버·같은 60초 제한. 422는 형식 오류, 그 밖은 장애로 초안 실행 기록에 남긴다. */
@Component
public class HttpDraftAnalyzer implements DraftAnalyzer {
    private final RestClient client;
    private final ObjectMapper json;
    private final boolean enabled;

    public HttpDraftAnalyzer(ObjectMapper json, @Value("${relayops.ai.base-url:http://localhost:8000}") String baseUrl,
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
    public Result draft(Map<String, Object> request) {
        if (!enabled) return new Result(null, "PROVIDER_DISABLED");
        try {
            String body = client.post().uri("/ai/improvements/proposals").contentType(MediaType.APPLICATION_JSON).body(request).retrieve().body(String.class);
            return new Result(json.readTree(body == null ? "null" : body), null);
        } catch (RestClientResponseException e) {
            return new Result(null, e.getStatusCode().value() == 422 ? "INVALID_AI_OUTPUT" : "PROVIDER_FAILURE");
        } catch (RestClientException e) {
            return new Result(null, "PROVIDER_FAILURE");
        } catch (Exception e) {
            return new Result(null, "INVALID_AI_OUTPUT");
        }
    }
}
