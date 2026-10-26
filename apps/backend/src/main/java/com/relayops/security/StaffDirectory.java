package com.relayops.security;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 직원·소속을 원장에서 읽는다. 회사·역할은 언제나 지금의 소속 행으로 정하므로 소속 해제·역할 변경은 다음 요청부터 반영된다.
 * F0 로그인은 직원 6종 역할의 사용 중인 소속만 고른다. 이전이 남은 옛 값 CX_MANAGER 소속은 회사 목록에 넣지 않는다(F0 준비 문서 3-2절).
 */
@Component
@Profile(F0Profile.NAME)
public class StaffDirectory {
    public static final Set<String> STAFF_ROLES = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT", "MARKETER", "PLANNER");
    private static final String ROLE_FILTER = "m.role IN ('OWNER','ADMIN','MANAGER','AGENT','MARKETER','PLANNER')";

    private final JdbcTemplate db;

    public StaffDirectory(JdbcTemplate db) {
        this.db = db;
    }

    public record Staff(long id, String displayName, String email, String passwordHash, boolean enabled, Instant credentialsChangedAt) {}

    public record Membership(long organizationId, String organizationName, String role) {}

    public Optional<Staff> byEmail(String emailNormalized) {
        return db.query("""
                SELECT id, display_name, email_normalized, password_hash, enabled, credentials_changed_at
                FROM users WHERE email_normalized = ?""", (rs, n) -> staff(rs), emailNormalized).stream().findFirst();
    }

    public Optional<Staff> byId(long userId) {
        return db.query("""
                SELECT id, display_name, email_normalized, password_hash, enabled, credentials_changed_at
                FROM users WHERE id = ?""", (rs, n) -> staff(rs), userId).stream().findFirst();
    }

    public List<Membership> activeMemberships(long userId) {
        return db.query("""
                SELECT m.organization_id, o.name, m.role
                FROM organization_members m JOIN organizations o ON o.id = m.organization_id
                WHERE m.user_id = ? AND m.enabled AND\s""" + ROLE_FILTER + " ORDER BY o.name, m.organization_id",
                (rs, n) -> new Membership(rs.getLong(1), rs.getString(2), rs.getString(3)), userId);
    }

    public Optional<Membership> activeMembership(long userId, long organizationId) {
        return db.query("""
                SELECT m.organization_id, o.name, m.role
                FROM organization_members m JOIN organizations o ON o.id = m.organization_id
                WHERE m.user_id = ? AND m.organization_id = ? AND m.enabled AND\s""" + ROLE_FILTER,
                (rs, n) -> new Membership(rs.getLong(1), rs.getString(2), rs.getString(3)), userId, organizationId)
                .stream().findFirst();
    }

    private static Staff staff(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.Timestamp changed = rs.getTimestamp("credentials_changed_at");
        return new Staff(rs.getLong("id"), rs.getString("display_name"), rs.getString("email_normalized"),
                rs.getString("password_hash"), rs.getBoolean("enabled"), changed == null ? null : changed.toInstant());
    }
}
