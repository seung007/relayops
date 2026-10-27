package com.relayops.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** 오류 본문 {code,message,requestId,details}. 컨트롤러 오류와 보안 필터 오류가 같은 모양을 쓴다(설계서 부록 B-8). */
public final class ApiErrors {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,47}");

    private ApiErrors() {
    }

    public static Map<String, Object> body(HttpServletRequest request, String code, String message) {
        // 업무 거절(4xx 코드)과 서버 오류(5xx)를 대시보드에서 나누려고 코드별로 센다. 코드는 정해진 대문자 상수만 이름표로 쓴다(관측 R5).
        Metrics.counter("relayops.api.errors", "code", code != null && CODE.matcher(code).matches() ? code : "OTHER").increment();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("requestId", RequestIdFilter.current(request));
        body.put("details", Map.of());
        return body;
    }

    public static void write(HttpServletRequest request, HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setHeader(RequestIdFilter.HEADER, RequestIdFilter.current(request));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(JSON.writeValueAsString(body(request, code, message)));
    }
}
