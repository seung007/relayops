package com.relayops.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 시험 전용: 옛 시연 직원(예: 직원 3번)의 CX_MANAGER 소속 행을 그대로 되살린다(F0 인수 보강 검토 3-2절, 사용자 결정 A).
 * 운영 DB는 새 CX_MANAGER 행을 모두 거부한다(V26). 이 도우미는 연결 하나의 트랜잭션 안에서만
 * {@code SET LOCAL session_replication_role = replica}로 트리거를 건너뛰고 한 행을 넣는다. 역할 CHECK는 그대로 적용된다.
 * 이 설정은 외래 키 확인도 건너뛰므로 커밋 전에 조직·직원이 실제로 있는지 보고, 커밋 뒤 설정이 풀렸는지와 트리거가 켜져 있는지 확인한다.
 * 권한이 없어 SET LOCAL이 실패하면 다른 방법으로 넘어가지 않고 예외로 멈춘다.
 */
public final class LegacyCxManagerFixture {
    private LegacyCxManagerFixture() {
    }

    public static void restore(JdbcTemplate db, long organizationId, long userId) {
        db.execute((Connection connection) -> {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL session_replication_role = replica");
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO organization_members(organization_id, user_id, role) VALUES (?, ?, 'CX_MANAGER')")) {
                    insert.setLong(1, organizationId);
                    insert.setLong(2, userId);
                    insert.executeUpdate();
                }
                // 이 설정은 외래 키 확인도 건너뛰므로 커밋 전에 조직·직원이 실제로 있는지 본다. 없으면 되돌린다.
                try (PreparedStatement parents = connection.prepareStatement(
                        "SELECT count(*) FROM organizations o JOIN users u ON u.id = ? WHERE o.id = ?")) {
                    parents.setLong(1, userId);
                    parents.setLong(2, organizationId);
                    try (ResultSet found = parents.executeQuery()) {
                        found.next();
                        if (found.getInt(1) != 1) {
                            throw new IllegalStateException("CX_MANAGER 행의 조직·직원이 없음: organization=" + organizationId + ", user=" + userId);
                        }
                    }
                }
                connection.commit();
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
            try (Statement statement = connection.createStatement();
                 ResultSet role = statement.executeQuery("SHOW session_replication_role")) {
                role.next();
                if (!"origin".equals(role.getString(1))) {
                    throw new IllegalStateException("session_replication_role이 트랜잭션 뒤에도 남아 있음: " + role.getString(1));
                }
            }
            return null;
        });
        String enabled = db.queryForObject("""
                SELECT tgenabled::text FROM pg_trigger WHERE tgname = 'organization_members_no_new_cx_manager'""", String.class);
        if (!"O".equals(enabled)) {
            throw new IllegalStateException("CX_MANAGER 금지 트리거가 켜져 있지 않음: tgenabled=" + enabled);
        }
    }
}
