package com.relayops.ax;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
    void serverErrorsAreProviderFailures() {
        AiOrchestrationService.Failure failure = AiOrchestrationService.classifyFailure(503,
                "{\"detail\":{\"error\":{\"code\":\"PROVIDER_FAILURE\"}}}", json);
        assertThat(failure.code()).isEqualTo("PROVIDER_FAILURE");
        assertThat(failure.stage()).isEqualTo("PROVIDER");
    }
}
