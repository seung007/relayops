package com.relayops.crm.flow;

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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.regex.Pattern;

/** 흐름 기간 보고 주소(부록 B-10). 마케팅 담당자·대표·운영 관리자, 기간은 회사 시간대 날짜 from~to(포함, 최대 366일). 읽기만. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/reports")
class FlowReportController {
    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute flowPeriodReportRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/reports/flow-period"), "FLOW_PERIOD_REPORT_READ", FlowController.RESULTS);
        }
    }

    private final StaffSessions sessions;
    private final FlowPeriodReport reports;

    FlowReportController(StaffSessions sessions, FlowPeriodReport reports) {
        this.sessions = sessions;
        this.reports = reports;
    }

    @GetMapping("/flow-period")
    ResponseEntity<?> period(@RequestParam(value = "from", required = false) String from, @RequestParam(value = "to", required = false) String to,
                             HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        if (!FlowController.RESULTS.contains(membership.get().role())) {
            return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        }
        LocalDate start;
        LocalDate end;
        try {
            start = LocalDate.parse(from);
            end = LocalDate.parse(to);
        } catch (DateTimeParseException | NullPointerException e) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "from·to는 YYYY-MM-DD 날짜입니다.");
        }
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) + 1 > FlowPeriodReport.MAX_DAYS) {
            return error(request, HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "기간은 from ≤ to, 최대 366일입니다.");
        }
        return ResponseEntity.ok(reports.report(membership.get().organizationId(), start, end, Instant.now()));
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
