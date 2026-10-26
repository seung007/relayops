package com.relayops.crm.state;

import com.relayops.security.ApiErrors;
import com.relayops.security.StaffDirectory;
import com.relayops.security.StaffSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;

/**
 * 고객 단위 업무 주소의 공통 판정(설계서 3부 1장 "서버가 확인하는 순서" ①~③). 칸 투영(④)은 주소마다 한다.
 * ① 세션 직원·고른 회사 → ② 역할 → ③ 고객 범위(다른 회사·없는 고객 404, AGENT는 근거 고객만).
 */
@Component
@Profile(CrmProfile.WITH_F0)
public class CustomerAccess {
    private final StaffSessions sessions;
    private final CustomerStateService states;

    public CustomerAccess(StaffSessions sessions, CustomerStateService states) {
        this.sessions = sessions;
        this.states = states;
    }

    /** 통과하면 denied = null. */
    public record Access(long organizationId, long customerId, long userId, String role, ResponseEntity<?> denied) {}

    public Access check(String id, HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return denied(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return denied(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        String role = membership.get().role();
        if (!roles.contains(role)) return denied(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 고객 정보를 볼 수 없습니다.");
        long organizationId = membership.get().organizationId();
        long userId = current.get().staff().id();
        Long customerId = parseId(id);
        if (customerId == null || !states.customerExists(organizationId, customerId)
                || ("AGENT".equals(role) && !states.agentHasBasis(organizationId, customerId, userId))) {
            return denied(request, HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "볼 수 있는 고객이 없습니다.");
        }
        return new Access(organizationId, customerId, userId, role, null);
    }

    private static Access denied(HttpServletRequest request, HttpStatus status, String code, String message) {
        return new Access(0, 0, 0, null, ResponseEntity.status(status).body(ApiErrors.body(request, code, message)));
    }

    private static Long parseId(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
