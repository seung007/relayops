package com.relayops.commerce;

public interface CommerceAdapter {
    enum Outcome { SUCCEEDED, RETRYABLE_ERROR, PERMANENT_ERROR, OUTCOME_UNKNOWN, NOT_FOUND }
    record Result(Outcome outcome, String errorCode, int attempts) {
        public Result(Outcome outcome, String errorCode) { this(outcome,errorCode,0); }
    }
    Result cancel(long organizationId, long orderId, long amount, String key);
    Result result(long organizationId, long orderId, long amount, String key);
}
