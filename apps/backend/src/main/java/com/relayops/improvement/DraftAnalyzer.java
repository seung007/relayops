package com.relayops.improvement;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/** 개선 제안 AI 초안 호출(CONTRACTS 10.3 `POST /ai/improvements/proposals`). 시험에서는 가짜로 바꾼다. */
public interface DraftAnalyzer {
    record Result(JsonNode body, String failureCode) {}

    Result draft(Map<String, Object> request);
}
