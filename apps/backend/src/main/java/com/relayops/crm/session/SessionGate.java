package com.relayops.crm.session;

import com.relayops.crm.state.CrmProfile;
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
 * 세션 업무 주소의 ①②단계(설계서 3부 1장 "서버가 확인하는 순서"): 세션 직원·고른 회사 → 역할. 객체 범위(③)와 칸 가림(④)은 주소마다 한다.
 * 신원·회사·역할은 세션에서만 읽고 요청 머리글·본문의 신원 칸은 읽지 않는다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
public class SessionGate {
    private final StaffSessions sessions;

    public SessionGate(StaffSessions sessions) {
        this.sessions = sessions;
    }

    /** 통과하면 denied = null. */
    public record Staff(long organizationId, long userId, String role, ResponseEntity<?> denied) {
        public boolean is(String value) {
            return value.equals(role);
        }
    }

    public Staff require(HttpServletRequest request, Set<String> roles) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return deny(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        if (membership.isEmpty()) return deny(request, HttpStatus.FORBIDDEN, "ORGANIZATION_NOT_SELECTED", "회사를 먼저 선택해 주세요.");
        if (!roles.contains(membership.get().role())) return deny(request, HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "이 역할은 이 작업을 할 수 없습니다.");
        return new Staff(membership.get().organizationId(), current.get().staff().id(), membership.get().role(), null);
    }

    public static ResponseEntity<?> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }

    private static Staff deny(HttpServletRequest request, HttpStatus status, String code, String message) {
        return new Staff(0, 0, null, error(request, status, code, message));
    }

    public static Long id(String value) {
        if (value == null) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
