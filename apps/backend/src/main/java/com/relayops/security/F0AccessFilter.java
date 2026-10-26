package com.relayops.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * F0 검증 설정의 허용 목록(F0 준비 문서 3-3절). 목록 밖 주소는 고객·내부·actuator 기타 주소를 포함해 컨트롤러 전에 막는다.
 * 로그인한 세션이 없으면 401 UNAUTHENTICATED, 있으면 403 FEATURE_NOT_ENABLED. 이 주소들은 아무 상태도 바꾸지 않으므로 CSRF 검사보다 먼저 판정한다.
 * 이는 F0 검증 환경의 규칙이며 실제 고객 인증 정책이 아니다. 기본 설정에서는 이 필터가 없다.
 * 업무 묶음 설정(예: crm)을 함께 켜면 그 묶음이 연 업무 주소({@link OpenedRoute})도 통과시킨다. f0만 켜면 목록은 그대로다.
 */
final class F0AccessFilter extends OncePerRequestFilter {
    static final Set<String> ALLOWED = Set.of(
            "GET /api/console/auth/csrf",
            "POST /api/console/auth/login",
            "POST /api/console/auth/organization",
            "GET /api/console/me",
            "POST /api/console/auth/logout",
            "GET /actuator/health",
            "GET /actuator/health/liveness",
            "GET /actuator/health/readiness");

    private final StaffSessions sessions;
    private final List<OpenedRoute> openedRoutes;

    F0AccessFilter(StaffSessions sessions, List<OpenedRoute> openedRoutes) {
        this.sessions = sessions;
        this.openedRoutes = List.copyOf(openedRoutes);
    }

    static boolean allowedInF0(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return ALLOWED.contains(request.getMethod() + " " + path);
    }

    boolean allowed(HttpServletRequest request) {
        return allowedInF0(request) || openedRoutes.stream().anyMatch(route -> route.matches(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (allowed(request)) {
            chain.doFilter(request, response);
            return;
        }
        if (sessions.resolve(request).isEmpty()) {
            ApiErrors.write(request, response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요합니다.");
        } else {
            ApiErrors.write(request, response, HttpServletResponse.SC_FORBIDDEN, "FEATURE_NOT_ENABLED", "F0 검증 설정에서 열지 않은 기능입니다.");
        }
    }
}
