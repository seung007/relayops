package com.relayops.security;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** F0 시험에서 되풀이하는 순서: 로그인 전 CSRF → 로그인 → 로그인 뒤 CSRF 다시(F0 준비 문서 3-6절). */
final class F0Flows {
    static final String PASSWORD = "f0-synthetic-Passw0rd!";
    static final String CSRF_HEADER = "X-CSRF-TOKEN";
    static final String OWNER = "f0-owner@f0.relayops.test";
    static final String ADMIN = "f0-admin@f0.relayops.test";
    static final String MANAGER = "f0-manager@f0.relayops.test";
    static final String AGENT = "f0-agent@f0.relayops.test";
    static final String MARKETER = "f0-marketer@f0.relayops.test";
    static final String PLANNER = "f0-planner@f0.relayops.test";
    static final String B_OWNER = "f0-b-owner@f0.relayops.test";
    /**
     * 로그인 제한이 걸리기 전까지 허용되는 실패 수 N. 보강 전 코드(c3e7528)에서 LoginLimitBehaviorTest로 순차 실패를 보내
     * 확인한 값이다(N번째 실패까지 401, 그다음 요청부터 429). 동시성 시험의 기대값은 이 값을 쓴다.
     */
    static final int LIMIT_N = 5;

    private F0Flows() {
    }

    static String csrf(HttpProbe http) {
        HttpProbe.Reply reply = http.get("/api/console/auth/csrf");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.json().get("headerName").asText()).isEqualTo(CSRF_HEADER);
        return reply.json().get("token").asText();
    }

    static HttpProbe.Reply login(HttpProbe http, String email, String password) {
        String token = csrf(http);
        return http.post("/api/console/auth/login", Map.of("email", email, "password", password), CSRF_HEADER, token);
    }

    /** 로그인하고 로그인 뒤 토큰을 돌려준다. */
    static String signedIn(HttpProbe http, String email) {
        HttpProbe.Reply reply = login(http, email, PASSWORD);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return csrf(http);
    }

    static HttpProbe.Reply select(HttpProbe http, String token, String organizationId) {
        return http.post("/api/console/auth/organization", Map.of("organizationId", organizationId), CSRF_HEADER, token);
    }

    /** 하루 실행 기록을 지운다. 상태 실행 결과가 job_runs를 참조하므로 그 표들을 먼저 지운다. */
    static void clearDailyRuns(JdbcTemplate db) {
        db.update("DELETE FROM crm_state_active_runs");
        db.update("DELETE FROM customer_stage_transitions");
        db.update("DELETE FROM customer_state_values");
        db.update("DELETE FROM customer_state_runs");
        db.update("DELETE FROM crm_state_corrections");
        db.update("DELETE FROM job_attempts");
        db.update("DELETE FROM job_runs");
    }

    static String organizationId(JdbcTemplate db, String name) {
        return Long.toString(db.queryForObject("SELECT id FROM organizations WHERE name=?", Long.class, name));
    }

    static long userId(JdbcTemplate db, String email) {
        return db.queryForObject("SELECT id FROM users WHERE email_normalized=?", Long.class, email);
    }

    /** 세션 쿠키(base64 세션 ID)로 Spring Session 표의 기본 키를 찾는다. */
    static String sessionPrimaryId(JdbcTemplate db, String cookieValue) {
        String sessionId = new String(Base64.getDecoder().decode(cookieValue), StandardCharsets.UTF_8);
        return db.queryForObject("SELECT primary_id FROM spring_session WHERE session_id=?", String.class, sessionId);
    }

    /** 세션 속성 값을 Spring Session JDBC 기본 직렬화(Java 직렬화)로 덮어쓴다. 절대 만료 시험용. */
    static void overwriteSessionAttribute(JdbcTemplate db, String cookieValue, String attribute, Object value) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(value);
            }
            int updated = db.update("UPDATE spring_session_attributes SET attribute_bytes=? WHERE session_primary_id=? AND attribute_name=?",
                    bytes.toByteArray(), sessionPrimaryId(db, cookieValue), attribute);
            assertThat(updated).isEqualTo(1);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }
}
