package com.relayops.security;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * F0 직원 인증 주소 5개(설계서 부록 B-8, F0 준비 문서 3-2절). f0 설정에서만 열린다.
 * 회사·직원·역할은 서버 세션과 지금 소속 행으로만 정한다. 머리글(X-Organization-Id·X-Actor-Id)과 본문의 신원·역할은 읽지 않는다.
 * 변경 요청의 검사 순서: CSRF(보안 필터) → 실패 제한(예약) → 인증 → 실패 제한(확정) → 소속(F0 준비 문서 3-6절).
 * 허용 기능(capabilities)은 업무 묶음 설정이 연 주소({@link OpenedRoute}) 중 지금 역할이 쓸 수 있는 것이다. f0만 켜면 언제나 빈 목록이다.
 */
@RestController
@Profile(F0Profile.NAME)
@RequestMapping("/api/console")
public class AuthController {
    private final StaffDirectory directory;
    private final StaffSessions sessions;
    private final AuthRecorder recorder;
    private final PasswordEncoder passwords;
    private final CsrfTokenRepository csrfTokens;
    private final List<OpenedRoute> openedRoutes;
    private final List<CapabilityCondition> conditions;
    private final String dummyHash;
    private final ClientAddress clientAddress;

    public AuthController(StaffDirectory directory, StaffSessions sessions, AuthRecorder recorder,
                          PasswordEncoder passwords, CsrfTokenRepository csrfTokens, ObjectProvider<OpenedRoute> openedRoutes,
                          ClientAddress clientAddress, ObjectProvider<CapabilityCondition> conditions) {
        this.directory = directory;
        this.clientAddress = clientAddress;
        this.sessions = sessions;
        this.recorder = recorder;
        this.passwords = passwords;
        this.csrfTokens = csrfTokens;
        this.openedRoutes = openedRoutes.orderedStream().toList();
        this.conditions = conditions.orderedStream().toList();
        // 없는 계정에도 같은 계산을 해서 응답 시간으로 계정 존재를 알 수 없게 한다.
        this.dummyHash = passwords.encode("relayops-f0-no-such-account");
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record UserView(String id, String displayName, String email) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OrganizationView(String id, String name, String role) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LoginResponse(UserView user, List<OrganizationView> organizations, OrganizationView selectedOrganization,
                                List<String> capabilities) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record MeResponse(UserView user, OrganizationView organization, String role, List<String> capabilities) {}

    public record CsrfResponse(String token, String headerName) {}

    @GetMapping("/auth/csrf")
    CsrfResponse csrf(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return new CsrfResponse(token.getToken(), token.getHeaderName());
    }

    @PostMapping("/auth/login")
    ResponseEntity<?> login(@RequestBody(required = false) JsonNode body, HttpServletRequest request, HttpServletResponse response) {
        String requestId = RequestIdFilter.current(request);
        String email = text(body, "email").map(value -> value.trim().toLowerCase(Locale.ROOT)).orElse("");
        String password = text(body, "password").orElse("");
        String accountKey = recorder.accountKey(email);
        String ipKey = recorder.ipKey(clientAddress.resolve(request));

        // 실패 제한: 비밀번호 확인 전에 계정·IP 자리를 예약하고, 확인 뒤 예약 행만 결과로 확정한다(F0 인수 보강, 설계서 부록 B-4).
        AuthRecorder.Gate gate = recorder.reserve(accountKey, ipKey);
        if (gate.verdict() != AuthRecorder.Verdict.RESERVED) {
            // LIMITED: 확정 실패가 한도(15분 제한). BUSY: 예약이 한도를 채워 짧게 다시 판정해도 자리가 없음(실패로 기록하지 않음).
            String reason = gate.verdict() == AuthRecorder.Verdict.LIMITED ? "RATE_LIMITED" : "RESERVATIONS_FULL";
            recorder.event("LOGIN_RATE_LIMITED", null, null, accountKey, ipKey, reason, requestId);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(gate.retryAfterSeconds()))
                    .body(ApiErrors.body(request, "LOGIN_RATE_LIMITED", "로그인 시도가 많아 잠시 뒤에 다시 시도해 주세요."));
        }

        Optional<StaffDirectory.Staff> found;
        boolean matches = false;
        boolean settled = false;
        try {
            found = email.isEmpty() ? Optional.empty() : directory.byEmail(email);
            if (found.isPresent() && found.get().passwordHash() != null) {
                matches = passwords.matches(password, found.get().passwordHash());
            } else {
                passwords.matches(password, dummyHash);
            }
            boolean succeeded = matches && found.get().enabled();
            recorder.settle(gate, succeeded ? AuthRecorder.Outcome.SUCCEEDED : AuthRecorder.Outcome.FAILED);
            settled = true;
        } finally {
            // 확인 도중 예외로 결론이 나지 않으면 중단으로 확정한다. 서버가 죽은 경우는 예약 만료가 처리한다.
            if (!settled) recorder.settle(gate, AuthRecorder.Outcome.ABANDONED);
        }
        if (!matches || !found.get().enabled()) {
            recorder.event("LOGIN_FAILED", found.map(StaffDirectory.Staff::id).orElse(null), null, accountKey, ipKey,
                    found.isPresent() && !found.get().enabled() && matches ? "USER_DISABLED" : "INVALID_CREDENTIALS", requestId);
            return error(request, HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "이메일 또는 비밀번호가 맞지 않습니다.");
        }

        StaffDirectory.Staff staff = found.get();
        sessions.signIn(request, staff.id());
        // 로그인 전 CSRF 토큰은 로그인 뒤에 쓸 수 없다. 로그인 뒤 GET /auth/csrf로 새 토큰을 받는다(F0 준비 문서 3-6절).
        csrfTokens.saveToken(null, request, response);

        List<StaffDirectory.Membership> memberships = directory.activeMemberships(staff.id());
        OrganizationView selected = null;
        if (memberships.size() == 1) {
            sessions.selectOrganization(request, memberships.get(0).organizationId());
            selected = view(memberships.get(0));
        }
        recorder.event("LOGIN_SUCCEEDED", staff.id(), selected == null ? null : memberships.get(0).organizationId(),
                accountKey, ipKey, null, requestId);
        return ResponseEntity.ok(new LoginResponse(user(staff), memberships.stream().map(AuthController::view).toList(),
                selected, capabilities(selected == null ? null : selected.role(), selected == null ? 0 : memberships.get(0).organizationId())));
    }

    @PostMapping("/auth/organization")
    ResponseEntity<?> selectOrganization(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return unauthenticated(request);
        long userId = current.get().staff().id();
        Optional<StaffDirectory.Membership> membership = text(body, "organizationId").flatMap(AuthController::parseId)
                .flatMap(organizationId -> directory.activeMembership(userId, organizationId));
        if (membership.isEmpty()) {
            recorder.event("ORGANIZATION_DENIED", userId, null, null, null, "NOT_A_MEMBER", RequestIdFilter.current(request));
            return error(request, HttpStatus.FORBIDDEN, "ORGANIZATION_FORBIDDEN", "이 회사를 선택할 수 없습니다.");
        }
        sessions.selectOrganization(request, membership.get().organizationId());
        recorder.event("ORGANIZATION_SELECTED", userId, membership.get().organizationId(), null, null, null, RequestIdFilter.current(request));
        return ResponseEntity.ok(new MeResponse(user(current.get().staff()), view(membership.get()), membership.get().role(),
                capabilities(membership.get().role(), membership.get().organizationId())));
    }

    @GetMapping("/me")
    ResponseEntity<?> me(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) return unauthenticated(request);
        Optional<StaffDirectory.Membership> membership = current.get().membership();
        return ResponseEntity.ok(new MeResponse(user(current.get().staff()), membership.map(AuthController::view).orElse(null),
                membership.map(StaffDirectory.Membership::role).orElse(null),
                capabilities(membership.map(StaffDirectory.Membership::role).orElse(null), membership.map(StaffDirectory.Membership::organizationId).orElse(0L))));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<?> logout(HttpServletRequest request) {
        Optional<StaffSessions.Current> current = sessions.resolve(request);
        if (current.isEmpty()) {
            sessions.signOut(request);
            return unauthenticated(request);
        }
        recorder.event("LOGOUT", current.get().staff().id(), current.get().membership().map(StaffDirectory.Membership::organizationId).orElse(null),
                null, null, null, RequestIdFilter.current(request));
        sessions.signOut(request);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> unreadable(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 본문을 읽을 수 없습니다.");
    }

    private static ResponseEntity<Map<String, Object>> unauthenticated(HttpServletRequest request) {
        return error(request, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiErrors.body(request, code, message));
    }

    private List<String> capabilities(String role, long organizationId) {
        if (role == null) return List.of();
        return openedRoutes.stream().filter(route -> route.roles().contains(role)).map(OpenedRoute::capability).distinct()
                .filter(capability -> conditions.stream().allMatch(c -> c.allows(capability, role, organizationId))).sorted().toList();
    }

    private static UserView user(StaffDirectory.Staff staff) {
        return new UserView(Long.toString(staff.id()), staff.displayName(), staff.email());
    }

    private static OrganizationView view(StaffDirectory.Membership membership) {
        return new OrganizationView(Long.toString(membership.organizationId()), membership.organizationName(), membership.role());
    }

    private static Optional<String> text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field) || !body.get(field).isValueNode()) return Optional.empty();
        return Optional.of(body.get(field).asText());
    }

    private static Optional<Long> parseId(String value) {
        try {
            return Optional.of(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
