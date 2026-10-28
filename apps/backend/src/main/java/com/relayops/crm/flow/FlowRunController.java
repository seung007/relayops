package com.relayops.crm.flow;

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

/** 흐름 평가 하루 실행 주소(부록 B-8 "흐름 평가 하루 실행 첫 구현"). 권한은 고객 한 명 흐름 평가와 같은 ADMIN·MARKETER. */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class FlowRunController {
    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        RunReadable flowRunReadable() {
            return new RunReadable("crm.flow-evaluation.", "SCHEDULED", FlowController.EVALUATE);
        }

        @Bean
        OpenedRoute flowEvaluationRunRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/flow-evaluation-runs"), "FLOW_EVALUATE", FlowController.EVALUATE);
        }
    }

    private final StaffSessions sessions;
    private final DailyCustomerRuns runs;
    private final FlowEvaluationRuns job;

    private final Executor executor;

    FlowRunController(StaffSessions sessions, DailyCustomerRuns runs, FlowEvaluationRuns job, @Qualifier("crmRunExecutor") Executor executor) {
        this.sessions = sessions;
        this.runs = runs;
        this.job = job;
        this.executor = executor;
    }

    @PostMapping("/flow-evaluation-runs")
    ResponseEntity<?> run(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        if (!FlowController.EVALUATE.contains(membership.get().role())) {
            return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        }
        DailyCustomerRuns.Run run = runs.accept(job, membership.get().organizationId(), current.get().staff().id(), executor);
        if ("BLOCKED".equals(run.status())) {
            return error(request, HttpStatus.CONFLICT, run.errorCode(), "오늘 고객 상태 계산이 끝난 뒤에 흐름을 평가할 수 있습니다.");
        }
        return RunReplies.of(request, run);
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
