package com.relayops.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 기본 설정(지금 시연)의 보안 규칙. 보안 라이브러리 자동 설정에 맡기지 않고 지금 동작을 그대로 적는다(F0 준비 문서 3-4절).
 * 기존 주소 전부 허용, CSRF·세션·기본 로그인 화면·HTTP Basic 없음. 인증 주소 5개는 f0 설정에만 있어 여기서는 404다.
 * 응답 머리글도 지금과 같게 두려고 보안 머리글 자동 추가를 끈다. 화면 구분 필터(SurfaceGuardFilter)는 이 체인 밖에서 그대로 돈다.
 */
@Configuration
@Profile("!" + F0Profile.NAME)
public class DefaultSecurityConfig {
    @Bean
    SecurityFilterChain defaultProfileSecurity(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .headers(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }
}
