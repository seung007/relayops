package com.relayops.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.util.List;

/**
 * 직원 세션 쿠키(설계서 6부 3장 "화면을 Vercel에 둘 때"). 요청이 HTTPS면 Secure(기본 동작 그대로). 공개 입구(게이트웨이)는 TLS를 앞단(터널·Vercel)에서
 * 끝내고 Java에는 HTTP로 넘기므로, 게이트웨이가 Vercel 출처 확인 값을 검사한 요청에만 {@value #PUBLIC_HTTPS_HEADER}: 1을 붙이고 Java는 그 값이
 * 신뢰 프록시 주소(`relayops.auth.trusted-proxies`)에서 왔을 때만 Secure를 붙인다. 브라우저가 보낸 X-Forwarded-Proto나 같은 머리글은 믿지 않는다
 * (화면 서버의 proxy.ts가 지우고, 신뢰 프록시가 아닌 곳에서 오면 무시). 로컬 HTTP 재현은 지금처럼 Secure 없이 동작한다.
 */
final class PublicHttpsCookieSerializer implements CookieSerializer {
    static final String PUBLIC_HTTPS_HEADER = "X-RelayOps-Public-Https";
    private final DefaultCookieSerializer plain;
    private final DefaultCookieSerializer secure;
    private final ClientAddress clientAddress;

    PublicHttpsCookieSerializer(DefaultCookieSerializer plain, DefaultCookieSerializer secure, ClientAddress clientAddress) {
        this.plain = plain;
        this.secure = secure;
        this.clientAddress = clientAddress;
    }

    static boolean publicHttps(HttpServletRequest request, ClientAddress clientAddress) {
        return "1".equals(request.getHeader(PUBLIC_HTTPS_HEADER)) && clientAddress.trusted(request.getRemoteAddr());
    }

    @Override
    public void writeCookieValue(CookieValue cookieValue) {
        (publicHttps(cookieValue.getRequest(), clientAddress) ? secure : plain).writeCookieValue(cookieValue);
    }

    @Override
    public List<String> readCookieValues(HttpServletRequest request) {
        return plain.readCookieValues(request);
    }
}
