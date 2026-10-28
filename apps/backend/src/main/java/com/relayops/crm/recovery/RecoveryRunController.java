package com.relayops.crm.recovery;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.jobs.RunReadable;
import com.relayops.crm.jobs.RunReplies;
import com.relayops.crm.state.CrmProfile;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/** 회복 평가 하루 실행 주소(부록 B-8 "회복 평가 하루 실행 첫 구현"). 권한은 고객 한 명 평가와 같은 ADMIN·MANAGER. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
public class RecoveryRunController {
    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        RunReadable recoveryRunReadable() {
            return new RunReadable("crm.recovery-evaluation", "SCHEDULED", RecoveryController.EVALUATE);
        }

        @Bean
        OpenedRoute recoveryEvaluationRunRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/recovery-evaluation-runs"), "RECOVERY_EVALUATE", RecoveryController.EVALUATE);
        }
    }

    private final StaffSessions sessions;
    private final DailyCustomerRuns runs;
    private final RecoveryEvaluationRuns job;

    private final Executor executor;

    RecoveryRunController(StaffSessions sessions, DailyCustomerRuns runs, RecoveryEvaluationRuns job, @Qualifier("crmRunExecutor") Executor executor) {
        this.sessions = sessions;
        this.runs = runs;
        this.job = job;
        this.executor = executor;
    }


    @PostMapping("/recovery-evaluation-runs")
    ResponseEntity<?> run(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        if (!RecoveryController.EVALUATE.contains(membership.get().role())) {
            return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        }
        return RunReplies.of(request, runs.accept(job, membership.get().organizationId(), current.get().staff().id(), executor));
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
