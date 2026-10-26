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
