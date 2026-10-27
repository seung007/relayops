package com.relayops.crm.recovery;

import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 추가된 회복 근거의 고객 확인 요청(부록 B-8 "직원 확인 위험 근거와 회복 근거 갱신 첫 구현"). CS 팀장, 또는 그 고객 근거가 있는 CS·고객경험 담당자.
 * 서버가 판·동의·주의 표시·시간 창을 확인하고 FAKE 메시지 하나만 남긴다. 요청한 직원에게 토큰 원문을 돌려주지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm/recovery-entries")
class RecoveryConfirmationRequestController {
    static final Set<String> ROLES = Set.of("MANAGER", "AGENT");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute recoveryConfirmationRequestRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/recovery-entries/[^/]+/confirmation-requests"),
                    "RECOVERY_CONFIRMATION_REQUEST", ROLES);
        }
    }

    private final StaffSessions sessions;
    private final RecoveryService recovery;
    private final CustomerStateService states;
    private final JdbcTemplate db;

    RecoveryConfirmationRequestController(StaffSessions sessions, RecoveryService recovery, CustomerStateService states, JdbcTemplate db) {
        this.sessions = sessions;
        this.recovery = recovery;
        this.states = states;
        this.db = db;
    }

    @PostMapping("/{id}/confirmation-requests")
    ResponseEntity<?> request(@PathVariable("id") String id, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        if (!ROLES.contains(role)) return error(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 확인을 요청할 수 없습니다.");
        long org = membership.get().organizationId();
        long user = current.get().staff().id();
        Long entryId;
        try {
            entryId = Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
            return error(request, HttpStatus.NOT_FOUND, "RECOVERY_NOT_FOUND", "볼 수 있는 회복 진입이 없습니다.");
        }
        Long customer = db.queryForList("SELECT customer_id FROM crm_recovery_entries WHERE organization_id = ? AND id = ?", Long.class, org, entryId)
                .stream().findFirst().orElse(null);
        if (customer == null || ("AGENT".equals(role) && !states.agentHasBasis(org, customer, user))) {
            return error(request, HttpStatus.NOT_FOUND, "RECOVERY_NOT_FOUND", "볼 수 있는 회복 진입이 없습니다.");
        }
        RecoveryService.ConfirmationRequest result = recovery.requestConfirmation(org, entryId, user);
        if (result.failure() != null) {
            Map<String, Object> body = new LinkedHashMap<>(ApiErrors.body(request, result.failure().name(), switch (result.failure()) {
                case NOT_FOUND -> "볼 수 있는 회복 진입이 없습니다.";
                case CONTROL_GROUP -> "대조군에는 회복 메시지를 보내지 않습니다.";
                case FIRST_MESSAGE_NOT_ACCEPTED -> "첫 회복 메시지가 접수되지 않아 추가 확인을 요청할 수 없습니다.";
                case NOTHING_NEW -> "이미 확인을 요청한 근거 판입니다.";
                case BASIS_NOT_READY -> "추가된 근거 상담이 아직 처리 준비 전입니다.";
                case CONSENT_NOT_GRANTED -> "메시지 동의가 없어 보낼 수 없습니다.";
                case CAUTION_FLAG -> "주의 표시 고객이라 보낼 수 없습니다.";
                case OUTSIDE_SEND_WINDOW -> "보낼 수 있는 시간(10시~18시)이 아닙니다.";
                case OBSERVATION_CLOSED -> "회복 관측 기간이 끝나 확인을 요청할 수 없습니다.";
            }));
            if (result.nextAllowedAt() != null) body.put("nextAllowedAt", result.nextAllowedAt().toString());
            HttpStatus status = result.failure() == RecoveryService.RequestFailure.NOT_FOUND ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT;
            return ResponseEntity.status(status).body(body);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("entryId", Long.toString(result.entryId()));
        view.put("basisRevision", result.basisRevision());
        view.put("messageStatus", result.messageStatus());
        view.put("dataKind", "FAKE");
        return ResponseEntity.ok(view);
    }

    private static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }
}
