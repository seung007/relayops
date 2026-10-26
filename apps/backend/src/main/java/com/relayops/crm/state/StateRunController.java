package com.relayops.crm.state;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.recovery.RecoveryRunController.RunResponse;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 오늘 회사 전체 상태 계산 실행(부록 B-8 "회사 전체 상태 정기 발행 첫 구현"). 운영 관리자의 기술 실행, 예약 tick과 같은 실행 행을 쓴다. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class StateRunController {
    static final Set<String> RUN = Set.of("ADMIN");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute stateRunRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/state-runs"), "STATE_RUN", RUN);
        }
    }

    private final StaffSessions sessions;
    private final DailyCustomerRuns runs;
    private final CustomerStateDailyRun job;

    StateRunController(StaffSessions sessions, DailyCustomerRuns runs, CustomerStateDailyRun job) {
        this.sessions = sessions;
        this.runs = runs;
        this.job = job;
    }

    @PostMapping("/state-runs")
    ResponseEntity<?> run(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        if (!RUN.contains(membership.get().role())) return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        DailyCustomerRuns.Run run = runs.runToday(job, membership.get().organizationId(), current.get().staff().id());
        if (run.busy()) return error(request, HttpStatus.CONFLICT, "JOB_RUNNING", "같은 날 실행이 진행 중입니다.");
        return ResponseEntity.ok(RunResponse.of(run)); // 실패도 실행 기록이라 본문으로 알린다(errorCode, 다음 호출이 이어 감)
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
