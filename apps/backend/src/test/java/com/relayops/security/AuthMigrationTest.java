package com.relayops.security;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 새 마이그레이션(V24 직원 로그인, V25 Spring Session)을 데이터가 있는 V23 DB에 적용한다.
 * 기존 직원·소속·감사·업무 연결이 그대로이고, 이메일이 없는 기존 직원은 로그인 정보가 없는 상태로 남는지 본다.
 */
@Testcontainers
class AuthMigrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate db;
    static List<Map<String, Object>> membersBefore;
    static List<Map<String, Object>> usersBefore;
    static long conversationId;
    static long auditCountBefore;

    @BeforeAll
    static void migrateWithExistingData() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        db = new JdbcTemplate(dataSource);

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("23").load().migrate();
        assertThat(db.queryForObject("SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class)).isEqualTo(23);

        // 시연 직원 1~4(V1·V15 시드)에 업무 연결과 감사 기록을 붙인다.
        conversationId = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, assigned_user_id, subject)
                VALUES (1, 1, 3, '마이그레이션 전 상담') RETURNING id""", Long.class);
        db.update("""
                INSERT INTO audit_events(organization_id, aggregate_type, aggregate_id, event_type, actor_type, actor_id, reason)
                VALUES (1, 'CONVERSATION', ?, 'ASSIGNED', 'USER', 3, '마이그레이션 전 감사')""", conversationId);
        auditCountBefore = db.queryForObject("SELECT count(*) FROM audit_events", Long.class);
        usersBefore = db.queryForList("SELECT id, display_name, created_at FROM users ORDER BY id");
        membersBefore = db.queryForList("SELECT organization_id, user_id, role FROM organization_members ORDER BY organization_id, user_id");

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
    }

    @Test
    void appliesV24AndV25OnTopOfExistingData() {
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .contains("23", "24", "25");
        assertThat(db.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('auth_events','login_attempts','spring_session','spring_session_attributes')", Integer.class))
                .isEqualTo(4);
    }

    @Test
    void existingStaffMembershipsAuditAndWorkLinksArePreserved() {
        assertThat(db.queryForList("SELECT id, display_name, created_at FROM users ORDER BY id")).isEqualTo(usersBefore);
        assertThat(db.queryForList("SELECT organization_id, user_id, role FROM organization_members ORDER BY organization_id, user_id"))
                .isEqualTo(membersBefore);
        assertThat(membersBefore).extracting(row -> row.get("role")).containsExactly("MANAGER", "AGENT", "CX_MANAGER", "PLANNER");
        assertThat(db.queryForObject("SELECT count(*) FROM organization_members WHERE NOT enabled", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT assigned_user_id FROM conversations WHERE id=?", Long.class, conversationId)).isEqualTo(3L);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events", Long.class)).isEqualTo(auditCountBefore);
        assertThat(db.queryForObject("SELECT actor_id FROM audit_events WHERE reason='마이그레이션 전 감사'", Long.class)).isEqualTo(3L);
    }

    @Test
    void existingStaffWithoutEmailHaveNoLoginCredentials() {
        assertThat(db.queryForObject("SELECT count(*) FROM users WHERE email_normalized IS NOT NULL OR password_hash IS NOT NULL", Integer.class))
                .isZero();
        assertThat(db.queryForObject("SELECT bool_and(enabled) FROM users", Boolean.class)).isTrue();
    }

    @Test
    void roleCheckAllowsSixRolesPlusLegacyCxManagerButNoNewCxManager() {
        db.update("INSERT INTO users(id, display_name, email_normalized, password_hash) VALUES (501, '대표', 'owner@migration.test', 'x'), (502, '마케터', 'marketer@migration.test', 'x')");
        db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (1, 501, 'OWNER'), (1, 502, 'MARKETER')");
        assertThatThrownBy(() -> db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (1, 501, 'SUPERUSER')"))
                .hasMessageContaining("organization_members_role_check");

        // 로그인 정보가 있는 직원에게 CX_MANAGER를 새로 주거나, 다른 역할을 CX_MANAGER로 바꾸지 못한다.
        db.update("INSERT INTO organizations(id, name) VALUES (502, '이전 시험 회사')");
        assertThatThrownBy(() -> db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (502, 501, 'CX_MANAGER')"))
                .hasMessageContaining("legacy role");
        assertThatThrownBy(() -> db.update("UPDATE organization_members SET role='CX_MANAGER' WHERE organization_id=1 AND user_id=2"))
                .hasMessageContaining("legacy role");

        // 이미 있던 CX_MANAGER 행(시연 직원 3번)은 그대로 두고 다른 칸은 고칠 수 있다.
        db.update("UPDATE organization_members SET enabled=TRUE WHERE organization_id=1 AND user_id=3");
        assertThat(db.queryForObject("SELECT role FROM organization_members WHERE organization_id=1 AND user_id=3", String.class))
                .isEqualTo("CX_MANAGER");
        db.update("DELETE FROM organization_members WHERE user_id IN (501, 502)");
        db.update("DELETE FROM users WHERE id IN (501, 502)");
        db.update("DELETE FROM organizations WHERE id=502");
    }

    @Test
    void emailMustBeNormalizedUniqueAndBackedByHash() {
        assertThatThrownBy(() -> db.update("INSERT INTO users(display_name, email_normalized, password_hash) VALUES ('대문자', 'Upper@Migration.test', 'x')"))
                .hasMessageContaining("users_email_normalized_form");
        assertThatThrownBy(() -> db.update("INSERT INTO users(display_name, email_normalized) VALUES ('해시 없음', 'nohash@migration.test')"))
                .hasMessageContaining("users_login_needs_password");
        db.update("INSERT INTO users(id, display_name, email_normalized, password_hash) VALUES (601, '첫째', 'same@migration.test', 'x')");
        assertThatThrownBy(() -> db.update("INSERT INTO users(display_name, email_normalized, password_hash) VALUES ('둘째', 'same@migration.test', 'x')"))
                .hasMessageContaining("users_email_normalized_key");
        db.update("DELETE FROM users WHERE id=601");
    }

    @Test
    void authEventsAreAppendOnly() {
        db.update("INSERT INTO auth_events(event_type, request_id, reason) VALUES ('LOGIN_FAILED', 'req-1', 'INVALID_CREDENTIALS')");
        assertThatThrownBy(() -> db.update("UPDATE auth_events SET reason='x'")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.update("DELETE FROM auth_events")).hasMessageContaining("append-only");
    }
}
