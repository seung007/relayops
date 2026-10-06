package com.relayops.voc;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/** Java → Python `POST /ai/voc/observations` (CONTRACTS 9.2). 시험에서는 가짜 구현으로 바꿔 끼운다. */
public interface VocAnalyzer {
    Result analyze(Map<String, Object> request);

    /**
     * @param body        응답 본문. 실패면 null
     * @param failureCode 실패 사유. 성공이면 null
     * @param latencyMs   호출 시간
     */
    record Result(JsonNode body, String failureCode, long latencyMs) {
        static Result ok(JsonNode body, long latencyMs) {
            return new Result(body, null, latencyMs);
        }

        static Result failed(String code, long latencyMs) {
            return new Result(null, code, latencyMs);
        }
    }
}
