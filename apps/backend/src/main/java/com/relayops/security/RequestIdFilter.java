package com.relayops.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.UUID;

/**
 * 요청마다 서버가 요청 번호를 정해 응답 머리글 X-Request-Id에 싣는다. 오류 본문의 requestId도 같은 값이다(설계서 부록 B-8 오류 형식).
 * 클라이언트가 보낸 번호는 쓰지 않는다. 보안 필터보다 먼저 돌아야 보안 필터의 401·403·429에도 같은 번호가 붙는다.
 * 같은 번호를 로그 문맥(MDC requestId)에도 넣고, 요청마다 접근 로그 한 줄(경로 틀·상태·걸린 시간)을 남긴다(관측 R5).
 * 접근 로그에는 원래 주소·질의 문자열·본문·머리글 값을 쓰지 않는다. 로거 relayops.access 수준으로 끌 수 있다.
 * 순서: 요청 관측 필터(HIGHEST_PRECEDENCE + 1) 바로 뒤라 추적 번호(traceId)가 같은 줄에 붙고, 보안 필터(-100)보다는 여전히 앞이다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class RequestIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Request-Id";
    public static final String MDC_KEY = "requestId";
    static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";
    private static final Logger access = LoggerFactory.getLogger("relayops.access");

    public static String current(HttpServletRequest request) {
        Object value = request.getAttribute(ATTRIBUTE);
        if (value instanceof String id) return id;
        String id = UUID.randomUUID().toString();
        request.setAttribute(ATTRIBUTE, id);
        return id;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = current(request);
        response.setHeader(HEADER, id);
        MDC.put(MDC_KEY, id);
        long started = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            if (access.isInfoEnabled() && !request.getRequestURI().startsWith("/actuator")) {
                Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                access.info("http_request {} {} {} {}ms", request.getMethod(), route == null ? "-" : route, response.getStatus(),
                        (System.nanoTime() - started) / 1_000_000);
            }
            MDC.remove(MDC_KEY);
        }
    }
}
