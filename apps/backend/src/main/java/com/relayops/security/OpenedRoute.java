package com.relayops.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 검증 설정(f0) 위에 업무 묶음 설정(예: crm)이 여는 업무 주소 하나. 서버 신원·회사·권한 검증을 통과한 경로만 이렇게 연다.
 * 허용 목록 필터는 이 주소를 컨트롤러로 보내고, 세션·회사·역할·범위 판정은 컨트롤러가 한다.
 * capability는 이 주소를 쓸 수 있는 역할에게 /me의 허용 기능으로 보인다.
 * customerToken이 참이면 직원 쿠키 세션이 아니라 머리글 토큰으로 신원을 정하는 고객 주소라 CSRF 검사에서 뺀다(역할 없음).
 */
public record OpenedRoute(String method, Pattern path, String capability, Set<String> roles, boolean customerToken) {
    public OpenedRoute(String method, Pattern path, String capability, Set<String> roles) {
        this(method, path, capability, roles, false);
    }

    public static OpenedRoute customer(String method, Pattern path) {
        return new OpenedRoute(method, path, "CUSTOMER_TOKEN", Set.of(), true);
    }

    public boolean matches(HttpServletRequest request) {
        String uri = request.getRequestURI().substring(request.getContextPath().length());
        return method.equals(request.getMethod()) && path.matcher(uri).matches();
    }
}
