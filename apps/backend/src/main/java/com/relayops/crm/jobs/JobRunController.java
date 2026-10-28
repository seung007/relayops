package com.relayops.crm.jobs;

import com.relayops.crm.state.CrmProfile;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 긴 작업의 상태 조회(설계서 4부 "긴 작업은 202+runId"). 그 작업을 시작할 수 있는 역할만 읽고, 다른 회사·다른 작업의 실행은 404로 숨긴다.
 * 화면은 202 뒤 이 주소를 다시 불러 진행을 보이고, 연결이 끊겼다가 돌아와도 같은 runId로 이어 본다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/job-runs")
class JobRunController {
    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute jobRunReadRoute(List<RunReadable> readable) {
            Set<String> roles = readable.stream().flatMap(r -> r.roles().stream()).collect(Collectors.toUnmodifiableSet());
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/job-runs/[^/]+"), "JOB_RUN_READ", roles);
        }

        @Bean
        OpenedRoute jobRunUnfinishedRoute(List<RunReadable> readable) {
            Set<String> roles = readable.stream().filter(r -> "SCHEDULED".equals(r.purpose())).flatMap(r -> r.roles().stream())
                    .collect(Collectors.toUnmodifiableSet());
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/job-runs"), "JOB_RUN_RESUME", roles);
        }

        @Bean
        OpenedRoute jobRunResumeRoute(List<RunReadable> readable) {
            Set<String> roles = readable.stream().filter(r -> "SCHEDULED".equals(r.purpose())).flatMap(r -> r.roles().stream())
                    .collect(Collectors.toUnmodifiableSet());
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/job-runs/[^/]+/resume"), "JOB_RUN_RESUME", roles);
        }
    }

    private final StaffSessions sessions;
    private final DailyCustomerRuns runs;
    private final List<RunReadable> readable;
    private final List<DailyCustomerRuns.Job> jobs;
    private final java.util.concurrent.Executor executor;

    JobRunController(StaffSessions sessions, DailyCustomerRuns runs, List<RunReadable> readable, List<DailyCustomerRuns.Job> jobs,
                     @org.springframework.beans.factory.annotation.Qualifier(RunExecutorConfig.NAME) java.util.concurrent.Executor executor) {
        this.sessions = sessions;
        this.runs = runs;
        this.readable = readable;
        this.jobs = jobs;
        this.executor = executor;
    }

    /**
     * 정해진 하루 실행 하나를 이어 간다(명시 재개). 그 실행의 기준일·기준 시각·원천 경계를 그대로 쓰므로 자정을 넘겨도 어제 실행이 어제 것으로 끝난다.
     * 그 작업을 시작할 수 있는 역할만, 같은 회사 실행만. 정정 실행은 정정 주소의 재개를 쓴다.
     */
    @org.springframework.web.bind.annotation.PostMapping("/{id}/resume")
    ResponseEntity<?> resume(@PathVariable("id") String id, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        long org = membership.get().organizationId();
        Long runId;
        try {
            runId = Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
            runId = null;
        }
        Optional<DailyCustomerRuns.Status> found = runId == null ? Optional.empty() : runs.status(org, runId)
                .filter(s -> "SCHEDULED".equals(s.purpose()) && readable.stream().anyMatch(r -> r.allows(s.jobKey(), s.purpose(), role)));
        Optional<DailyCustomerRuns.Job> job = found.flatMap(s -> jobs.stream().filter(j -> j.key().equals(s.jobKey())).findFirst());
        if (job.isEmpty()) return error(request, HttpStatus.NOT_FOUND, "JOB_RUN_NOT_FOUND", "이어 갈 수 있는 실행이 없습니다.");
        DailyCustomerRuns.Run run = runs.resume(job.get(), org, runId, current.get().staff().id(), executor).orElse(null);
        if (run == null) return error(request, HttpStatus.NOT_FOUND, "JOB_RUN_NOT_FOUND", "이어 갈 수 있는 실행이 없습니다.");
        if ("BLOCKED".equals(run.status())) return error(request, HttpStatus.CONFLICT, run.errorCode(), "이 실행의 선행 조건이 아직 맞지 않습니다.");
        return RunReplies.of(request, run);
    }

    /** 오늘 이전에 끝나지 않은 하루 실행 중 이 역할이 이어 갈 수 있는 것(화면이 "어제 실행 이어 가기"를 띄움). */
    @GetMapping
    ResponseEntity<?> unfinished(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        long org = membership.get().organizationId();
        List<Map<String, Object>> items = jobs.stream().filter(j -> readable.stream().anyMatch(r -> r.allows(j.key(), "SCHEDULED", role)))
                .flatMap(j -> runs.unfinishedBefore(j.key(), org, runs.today(org)).stream())
                .map(id -> runs.status(org, id).orElseThrow())
                .map(s -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("runId", Long.toString(s.id()));
                    row.put("jobKey", s.jobKey());
                    row.put("basisDate", s.basisDate().toString());
                    row.put("status", s.status());
                    row.put("processedCount", s.processedCount());
                    row.put("resumeUrl", RunReplies.STATUS_PATH + s.id() + "/resume");
                    return row;
                }).toList();
        return ResponseEntity.ok(Map.of("items", items));
    }

    @GetMapping("/{id}")
    ResponseEntity<?> status(@PathVariable("id") String id, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        if (readable.stream().noneMatch(r -> r.roles().contains(role))) return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        Long runId;
        try {
            runId = Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
            runId = null;
        }
        Optional<DailyCustomerRuns.Status> found = runId == null ? Optional.empty() : runs.status(membership.get().organizationId(), runId)
                .filter(s -> readable.stream().anyMatch(r -> r.allows(s.jobKey(), s.purpose(), role)));
        if (found.isEmpty()) return error(request, HttpStatus.NOT_FOUND, "JOB_RUN_NOT_FOUND", "볼 수 있는 실행이 없습니다.");
        DailyCustomerRuns.Status s = found.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", Long.toString(s.id()));
        body.put("jobKey", s.jobKey());
        body.put("basisDate", s.basisDate().toString());
        body.put("purpose", s.purpose());
        body.put("revision", s.revision());
        body.put("status", s.status());
        DailyCustomerRuns.Attempt last = s.attempts().isEmpty() ? null : s.attempts().get(s.attempts().size() - 1);
        body.put("attemptNo", last == null ? 0 : last.attemptNo());
        body.put("errorCode", last == null || last.endedAt() == null ? null : last.errorCode());
        body.put("skipped", false);
        body.put("processedCount", s.processedCount());
        body.put("lastCustomerId", s.lastCustomerId() == null ? null : s.lastCustomerId().toString());
        body.put("heartbeatAt", s.heartbeatAt() == null ? null : s.heartbeatAt().toString());
        body.put("leaseUntil", s.leaseUntil() == null ? null : s.leaseUntil().toString());
        // 실행자가 사라졌으면(서버 재시작 등) 같은 시작 요청을 다시 보내면 저장된 커서 다음부터 이어 간다
        body.put("resumable", s.leaseExpired() || "FAILED".equals(s.status()));
        body.put("finishedAt", s.finishedAt() == null ? null : s.finishedAt().toString());
        body.put("attempts", s.attempts().stream().map(a -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("attemptNo", a.attemptNo());
            row.put("startedAt", a.startedAt().toString());
            row.put("endedAt", a.endedAt() == null ? null : a.endedAt().toString());
            row.put("result", a.result());
            row.put("errorCode", a.errorCode());
            return row;
        }).toList());
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
