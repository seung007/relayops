package com.relayops.security;

import jakarta.servlet.DispatcherType;
import com.relayops.observability.ManagementPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.time.Duration;

/**
 * F0 검증 설정(profile f0)의 보안 규칙(설계서 부록 B-4, F0 준비 문서 3-3·3-6절).
 * <ul>
 *   <li>서버 세션: Spring Session JDBC(공식 스키마 V25). 쿠키 HttpOnly·SameSite=Lax, HTTPS 요청이거나 공개 입구가 확인한 요청이면 Secure({@link PublicHttpsCookieSerializer}), 유휴 30분. 절대 8시간은 {@link StaffSessions}.</li>
 *   <li>비밀번호: Spring Security의 Argon2id 인코더.</li>
 *   <li>CSRF: 세션에 둔 토큰. 로그인 전 GET /auth/csrf → login → 로그인 뒤 GET /auth/csrf 다시.</li>
 *   <li>허용 목록 밖 주소는 {@link F0AccessFilter}가 CSRF보다 먼저 막는다. 보안 필터의 401·403도 {code,message,requestId,details}.</li>
 * </ul>
 */
@Configuration
@Profile(F0Profile.NAME)
@EnableJdbcHttpSession
public class F0SecurityConfig {
    @Bean
    PasswordEncoder staffPasswordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    CsrfTokenRepository staffCsrfTokenRepository() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    CookieSerializer staffSessionCookie(ClientAddress clientAddress) {
        // Secure: 요청이 HTTPS이거나, 공개 입구가 확인한 요청(신뢰 프록시에서 온 공개 HTTPS 표시)일 때. 그 밖(로컬 HTTP)은 붙이지 않는다.
        return new PublicHttpsCookieSerializer(sessionCookie(null), sessionCookie(true), clientAddress);
    }

    private static DefaultCookieSerializer sessionCookie(Boolean secure) {
        DefaultCookieSerializer cookie = new DefaultCookieSerializer();
        cookie.setCookieName("RELAYOPS_SESSION");
        cookie.setCookiePath("/");
        cookie.setUseHttpOnlyCookie(true);
        cookie.setSameSite("Lax");
        if (secure != null) cookie.setUseSecureCookie(secure);
        return cookie;
    }

    @Bean
    SessionRepositoryCustomizer<JdbcIndexedSessionRepository> staffSessionIdleTimeout(
            @Value("${relayops.auth.idle-timeout:PT30M}") Duration idleTimeout) {
        return repository -> repository.setDefaultMaxInactiveInterval(idleTimeout);
    }

    @Bean
    SecurityFilterChain f0Security(HttpSecurity http, StaffSessions sessions, CsrfTokenRepository csrfTokens,
                                   ObjectProvider<OpenedRoute> openedRoutes, ManagementPort management) throws Exception {
        java.util.List<OpenedRoute> routes = openedRoutes.orderedStream().toList();
        F0AccessFilter access = new F0AccessFilter(sessions, routes, management);
        java.util.List<OpenedRoute> tokenRoutes = routes.stream().filter(OpenedRoute::customerToken).toList();
        return http
                .addFilterBefore(access, CsrfFilter.class)
                // 고객 토큰 주소는 쿠키 신원이 아니라 머리글 토큰 신원이라 CSRF 검사에서 뺀다(부록 B-8 "고객 해결 확인·37일 결과 첫 구현").
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens)
                        .ignoringRequestMatchers(request -> tokenRoutes.stream().anyMatch(route -> route.matches(request))))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.FORWARD).permitAll()
                        .requestMatchers(access::allowed).permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) ->
                                ApiErrors.write(request, response, 401, "UNAUTHENTICATED", "로그인이 필요합니다."))
                        .accessDeniedHandler((request, response, exception) -> {
                            if (exception instanceof CsrfException) {
                                ApiErrors.write(request, response, 403, "CSRF_INVALID", "보안 토큰이 없거나 맞지 않습니다. 토큰을 다시 받아 주세요.");
                            } else {
                                ApiErrors.write(request, response, 403, "FEATURE_NOT_ENABLED", "F0 검증 설정에서 열지 않은 기능입니다.");
                            }
                        }))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .build();
    }
}
