package com.relayops.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import static org.assertj.core.api.Assertions.assertThat;

/** 직원 세션 쿠키의 Secure: HTTPS 요청 또는 신뢰 프록시(공개 입구)가 붙인 공개 HTTPS 표시만 믿는다. 로컬 HTTP는 그대로. */
class PublicHttpsCookieSerializerTest {
    final ClientAddress gateway = new ClientAddress("172.27.0.10");

    String setCookie(String remote, String publicHttps, boolean https, String forwardedProto) {
        DefaultCookieSerializer plain = new DefaultCookieSerializer();
        DefaultCookieSerializer secure = new DefaultCookieSerializer();
        secure.setUseSecureCookie(true);
        for (DefaultCookieSerializer c : new DefaultCookieSerializer[]{plain, secure}) {
            c.setCookieName("RELAYOPS_SESSION");
            c.setUseHttpOnlyCookie(true);
            c.setSameSite("Lax");
        }
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remote);
        request.setSecure(https);
        if (publicHttps != null) request.addHeader(PublicHttpsCookieSerializer.PUBLIC_HTTPS_HEADER, publicHttps);
        if (forwardedProto != null) request.addHeader("X-Forwarded-Proto", forwardedProto);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new PublicHttpsCookieSerializer(plain, secure, gateway).writeCookieValue(new CookieSerializer.CookieValue(request, response, "abc"));
        return response.getHeader("Set-Cookie");
    }

    @Test
    void secureOnlyForHttpsOrTheGatewayMark() {
        assertThat(setCookie("172.27.0.10", "1", false, null)).as("공개 입구가 확인한 요청").contains("Secure").contains("HttpOnly").contains("SameSite=Lax");
        assertThat(setCookie("127.0.0.1", null, true, null)).as("HTTPS 요청").contains("Secure");
        assertThat(setCookie("172.27.0.10", null, false, null)).as("로컬 HTTP(표시 없음)").doesNotContain("Secure").contains("HttpOnly");
        assertThat(setCookie("203.0.113.5", "1", false, null)).as("신뢰 프록시가 아닌 곳의 표시는 무시").doesNotContain("Secure");
        assertThat(setCookie("172.27.0.10", null, false, "https")).as("X-Forwarded-Proto만으로는 붙이지 않음").doesNotContain("Secure");
        assertThat(setCookie("172.27.0.10", "true", false, null)).as("값이 1이 아니면 무시").doesNotContain("Secure");
    }
}
