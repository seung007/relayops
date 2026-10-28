package com.relayops.crm.state;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.jobs.RunReadable;
import com.relayops.security.ApiErrors;
import com.relayops.security.OpenedRoute;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/** 과거 날짜 정정 실행 주소(부록 B-8 "과거 날짜 정정 실행 첫 구현"). 실행은 운영 관리자, 결과 보기는 대표·운영 관리자. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/state-corrections")
class StateCorrectionController {
    static final Set<String> RUN = Set.of("ADMIN");
    static final Set<String> READ = Set.of("ADMIN", "OWNER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        RunReadable correctionRunReadable() {
            return new RunReadable(CustomerStateCorrections.JOB_KEY, "CORRECTION", READ);
        }

        @Bean
        OpenedRoute stateCorrectionStartRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/state-corrections"), "STATE_CORRECTION_RUN", RUN);
        }

        @Bean
        OpenedRoute stateCorrectionResumeRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/state-corrections/[^/]+/resume"), "STATE_CORRECTION_RUN", RUN);
        }

        @Bean
        OpenedRoute stateCorrectionReadRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/state-corrections/[^/]+"), "STATE_CORRECTION_READ", READ);
        }
    }

    private final StaffSessions sessions;
    private final CustomerStateCorrections corrections;

    private final Executor executor;

    StateCorrectionController(StaffSessions sessions, CustomerStateCorrections corrections, @Qualifier("crmRunExecutor") Executor executor) {
        this.sessions = sessions;
        this.corrections = corrections;
        this.executor = executor;
    }

    record Staff(long organizationId, long userId, ResponseEntity<?> denied) {}

    private Staff staff(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다."));
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요."));
        if (!roles.contains(membership.get().role())) return new Staff(0, 0, error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다."));
        return new Staff(membership.get().organizationId(), current.get().staff().id(), null);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record BatchView(String id, String fromDate, String toDate, int revision, String status, int datesDone, String failedDate, boolean resumable,
                     String statusUrl) {
        static BatchView of(CustomerStateCorrections.Batch batch) {
            return new BatchView(Long.toString(batch.id()), batch.fromDate().toString(), batch.toDate().toString(), batch.revision(), batch.status(),
                    batch.datesDone(), batch.failedDate() == null ? null : batch.failedDate().toString(), batch.resumable(), PATH + batch.id());
        }
    }

    static final String PATH = "/api/console/crm/state-corrections/";

    /** 새로 접수해 실행기에 넘겼으면 202와 상태 주소, 실행기가 가득 찼으면 503(같은 묶음을 이어 가기로 다시 요청). */
    private static ResponseEntity<?> accepted(HttpServletRequest request, CustomerStateCorrections.Batch batch) {
        if (batch.refusal() == CustomerStateCorrections.Refusal.EXECUTOR_BUSY) {
            Map<String, Object> body = ApiErrors.body(request, "EXECUTOR_BUSY", "지금 돌고 있는 작업이 많습니다. 잠시 뒤 이 묶음을 이어 가기로 다시 요청해 주세요.");
            body.put("correctionId", Long.toString(batch.id()));
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "30").body(body);
        }
        if ("RUNNING".equals(batch.status())) return ResponseEntity.accepted().location(URI.create(PATH + batch.id())).body(BatchView.of(batch));
        return ResponseEntity.ok(BatchView.of(batch));
    }

    @PostMapping
    ResponseEntity<?> start(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Staff staff = staff(request, RUN);
        if (staff.denied() != null) return staff.denied();
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        LocalDate from;
        try {
            from = LocalDate.parse(body == null || !body.hasNonNull("fromDate") ? "" : body.get("fromDate").asText());
        } catch (DateTimeParseException e) {
            from = null;
        }
        if (from == null || reason.isEmpty()) return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "fromDate(YYYY-MM-DD)와 reason이 필요합니다.");
        boolean confirm = body.hasNonNull("confirmLongRange") && body.get("confirmLongRange").asBoolean();
        CustomerStateCorrections.Batch batch = corrections.accept(staff.organizationId(), from, reason, confirm, staff.userId(), executor);
        if (batch.refusal() != null) {
            return switch (batch.refusal()) {
                case FROM_DATE_IN_FUTURE, RANGE_TOO_LONG -> error(request, HttpStatus.BAD_REQUEST, batch.refusal().name(), "정정할 수 없는 기간입니다.");
                case RANGE_CONFIRMATION_REQUIRED -> error(request, HttpStatus.CONFLICT, batch.refusal().name(), "30일이 넘는 정정은 confirmLongRange로 확인해 주세요.");
                case CORRECTION_RUNNING -> error(request, HttpStatus.CONFLICT, batch.refusal().name(), "진행 중인 정정이 있습니다.");
                case EXECUTOR_BUSY -> accepted(request, batch);
            };
        }
        return accepted(request, batch);
    }

    @PostMapping("/{id}/resume")
    ResponseEntity<?> resume(@PathVariable("id") String id, HttpServletRequest request) {
        Staff staff = staff(request, RUN);
        if (staff.denied() != null) return staff.denied();
        Long correction = parse(id);
        Optional<CustomerStateCorrections.Batch> before = correction == null ? Optional.empty() : corrections.load(staff.organizationId(), correction);
        // 이어 갈 수 없는 묶음(진행 중·성공)은 지금 모습을 그대로 돌려준다
        if (before.isPresent() && !before.get().resumable()) return ResponseEntity.ok(BatchView.of(before.get()));
        return (before.isEmpty() ? Optional.<CustomerStateCorrections.Batch>empty()
                : corrections.resumeAccept(staff.organizationId(), correction, staff.userId(), executor))
                .<ResponseEntity<?>>map(batch -> accepted(request, batch))
                .orElseGet(() -> error(request, HttpStatus.NOT_FOUND, "CORRECTION_NOT_FOUND", "정정 실행이 없습니다."));
    }

    @GetMapping("/{id}")
    ResponseEntity<?> view(@PathVariable("id") String id, HttpServletRequest request) {
        Staff staff = staff(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long correction = parse(id);
        return (correction == null ? Optional.<CustomerStateCorrections.Batch>empty() : corrections.load(staff.organizationId(), correction))
                .<ResponseEntity<?>>map(batch -> ResponseEntity.ok(BatchView.of(batch)))
                .orElseGet(() -> error(request, HttpStatus.NOT_FOUND, "CORRECTION_NOT_FOUND", "정정 실행이 없습니다."));
    }

    private static Long parse(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
