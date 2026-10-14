package com.relayops.summary;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/** 고객 누적 요약 분석기 호출(CONTRACTS 10.3 `POST /ai/customers/summary`). 시험에서 바꿔 끼운다. */
public interface SummaryAnalyzer {
    record Result(JsonNode body, String failureCode) {}

    Result summarize(Map<String, Object> request);
}
