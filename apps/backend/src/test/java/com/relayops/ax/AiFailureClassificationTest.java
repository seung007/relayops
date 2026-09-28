package com.relayops.ax;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class AiFailureClassificationTest { // CONTRACTS 4.2.1
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void checkerErrorsKeepTheirStage() {
        String body = """
                {"error":{"code":"INVALID_AI_OUTPUT","stage":"CONTENT","checkerVersion":"content-check-v1",
                 "details":[{"field":"draftResponse","reason":"확인된 배송 상태와 답변이 다름"}]}}
                """;
        AiOrchestrationService.Failure failure = AiOrchestrationService.classifyFailure(422, body, json);
        assertThat(failure.code()).isEqualTo("INVALID_AI_OUTPUT");
        assertThat(failure.stage()).isEqualTo("CONTENT");
        assertThat(failure.detail().path("checkerVersion").asText()).isEqualTo("content-check-v1");
    }

    @Test
    void unknownBodiesAreCallContractFailuresNotContentErrors() {
        String fastApiValidation = "{\"detail\":[{\"loc\":[\"body\",\"messages\",0,\"id\"],\"msg\":\"Field required\"}]}";
        assertThat(AiOrchestrationService.classifyFailure(422, fastApiValidation, json).stage()).isEqualTo("CALL_CONTRACT");
        assertThat(AiOrchestrationService.classifyFailure(422, "not json", json).stage()).isEqualTo("CALL_CONTRACT");
        assertThat(AiOrchestrationService.classifyFailure(400, null, json).stage()).isEqualTo("CALL_CONTRACT");
    }

    @Test
    void slowProviderTimeoutIsProviderFailureNotCallContract() throws Exception {
        // 실제 운영과 같은 방식으로 만든 클라이언트로, 읽기 제한보다 늦게 답하는 서버를 호출한다
        HttpServer slow = server(exchange -> {
            try { Thread.sleep(2500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            respond(exchange, "{}");
        });
        try {
            RestClientException thrown = call(slow, Duration.ofMillis(500));
            assertThat(AiOrchestrationService.classifyTransport(thrown).stage()).isEqualTo("PROVIDER");
            assertThat(AiOrchestrationService.classifyTransport(thrown).code()).isEqualTo("PROVIDER_FAILURE");
        } finally {
            slow.stop(0);
        }
    }

    @Test
    void malformedJsonStaysCallContract() throws Exception {
        HttpServer broken = server(exchange -> respond(exchange, "{\"intent\":\"CANCEL_ORDER\",\"confidence\":\"high\""));
        try {
            RestClientException thrown = call(broken, Duration.ofSeconds(5));
            assertThat(AiOrchestrationService.classifyTransport(thrown).stage()).isEqualTo("CALL_CONTRACT");
        } finally {
            broken.stop(0);
        }
    }

    private static HttpServer server(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ai/analyze", handler);
        server.setExecutor(Executors.newSingleThreadExecutor());
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static RestClientException call(HttpServer server, Duration readTimeout) {
        RestClient client = AiOrchestrationService.client("http://127.0.0.1:" + server.getAddress().getPort(), readTimeout);
        try {
            client.post().uri("/ai/analyze").body(Map.of("conversationId", 1)).retrieve().body(JsonNode.class);
        } catch (RestClientException exception) {
            return exception;
        }
        throw new AssertionError("호출이 실패해야 합니다");
    }

    @Test
    void serverErrorsAreProviderFailures() {
        AiOrchestrationService.Failure failure = AiOrchestrationService.classifyFailure(503,
                "{\"detail\":{\"error\":{\"code\":\"PROVIDER_FAILURE\"}}}", json);
        assertThat(failure.code()).isEqualTo("PROVIDER_FAILURE");
        assertThat(failure.stage()).isEqualTo("PROVIDER");
    }
}
