package com.relayops.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 고객 화면과 콘솔은 다른 앱이고 서버는 하나다(ADR-055, CONTRACTS 3절).
 * 고객 경로에 작업자 신원이 오거나 콘솔 경로에 고객 신원이 오면 컨트롤러에 닿기 전에 403 SURFACE_MISMATCH로 거절한다.
 * f0 검증 설정에서는 머리글 신원을 쓰지 않고 서버 세션으로만 정하므로 이 필터를 두지 않는다(F0 준비 문서 3-1절).
 */
@Component
@Profile("!f0")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SurfaceGuardFilter extends OncePerRequestFilter {
    static final String ACTOR_HEADER = "X-Actor-Id";
    static final String CUSTOMER_HEADER = "X-Customer-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean mismatch = (path.startsWith("/api/customer/") && request.getHeader(ACTOR_HEADER) != null)
                || (path.startsWith("/api/console/") && request.getHeader(CUSTOMER_HEADER) != null);
        if (!mismatch) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":\"SURFACE_MISMATCH\",\"message\":\"이 화면에서 쓸 수 없는 신원입니다.\"}");
    }
}
