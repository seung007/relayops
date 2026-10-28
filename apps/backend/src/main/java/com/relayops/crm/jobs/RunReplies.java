package com.relayops.crm.jobs;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.relayops.security.ApiErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.util.Map;

/**
 * 하루 실행 요청의 응답 모양 하나(설계서 4부 "긴 작업은 202+runId"). 새로 접수하면 202와 상태 주소, 같은 날 이미 끝났으면 200(skipped),
 * 다른 실행자가 돌고 있으면 409와 그 runId, 실행기가 가득 차면 503과 Retry-After. 실패도 실행 기록이라 본문으로 알린다.
 */
public final class RunReplies {
    public static final String STATUS_PATH = "/api/console/crm/job-runs/";
    static final int RETRY_AFTER_SECONDS = 30;

    private RunReplies() {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunResponse(String runId, String basisDate, String status, int attemptNo, int processedCount, String lastCustomerId, boolean skipped,
                              String errorCode, String statusUrl) {
        public static RunResponse of(DailyCustomerRuns.Run run) {
            return new RunResponse(Long.toString(run.id()), run.basisDate().toString(), run.status(), run.attemptNo(), run.processedCount(),
                    run.lastCustomerId() == null ? null : run.lastCustomerId().toString(), run.skipped(), run.errorCode(),
                    run.id() == 0 ? null : STATUS_PATH + run.id());
        }
    }

    /** BLOCKED은 작업마다 문구가 달라 호출한 쪽이 먼저 처리한다. */
    public static ResponseEntity<?> of(HttpServletRequest request, DailyCustomerRuns.Run run) {
        if (run.busy()) {
            Map<String, Object> body = ApiErrors.body(request, "JOB_RUNNING", "같은 날 실행이 진행 중입니다. 상태 주소로 진행을 확인해 주세요.");
            body.put("runId", Long.toString(run.id()));
            body.put("statusUrl", STATUS_PATH + run.id());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        if ("EXECUTOR_BUSY".equals(run.errorCode())) {
            Map<String, Object> body = ApiErrors.body(request, "EXECUTOR_BUSY", "지금 돌고 있는 작업이 많습니다. 잠시 뒤 같은 요청을 다시 보내면 이어 갑니다.");
            body.put("runId", Long.toString(run.id()));
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", Integer.toString(RETRY_AFTER_SECONDS)).body(body);
        }
        if ("RUNNING".equals(run.status())) return ResponseEntity.accepted().location(URI.create(STATUS_PATH + run.id())).body(RunResponse.of(run));
        return ResponseEntity.ok(RunResponse.of(run));
    }
}
