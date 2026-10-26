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
 * V27(로그인 시도 예약·확정)을 시도 기록이 있는 V26 DB에 적용한다. 기존 행 상태가 succeeded와 일치하는지,
 * succeeded가 상태에서 파생되는지, 확정된 행의 상태를 다시 바꿀 수 없는지 본다.
 */
@Testcontainers
class LoginAttemptMigrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate db;
    static List<Map<String, Object>> before;

    @BeforeAll
    static void migrateWithExistingAttempts() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        db = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("26").load().migrate();
        db.update("""
                INSERT INTO login_attempts(scope, key_hash, succeeded, attempted_at) VALUES
                ('ACCOUNT', 'a1', TRUE, now() - interval '20 minutes'), ('ACCOUNT', 'a1', FALSE, now() - interval '3 minutes'),
                ('IP', 'i1', FALSE, now() - interval '2 minutes'), ('IP', 'i1', TRUE, now() - interval '1 minute')""");
        before = db.queryForList("SELECT id, scope, key_hash, succeeded, attempted_at FROM login_attempts ORDER BY id");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
    }

    @Test
    void existingRowsGetTheStatusOfTheirSucceededValue() {
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history WHERE success", String.class)).contains("27");
        assertThat(db.queryForList("SELECT id, scope, key_hash, succeeded, attempted_at FROM login_attempts ORDER BY id")).isEqualTo(before);
        assertThat(db.queryForList("SELECT succeeded, status FROM login_attempts ORDER BY id"))
                .extracting(row -> row.get("succeeded") + ":" + row.get("status"))
                .containsExactly("true:SUCCEEDED", "false:FAILED", "false:FAILED", "true:SUCCEEDED");
        assertThat(db.queryForObject("SELECT count(*) FROM login_attempts WHERE decided_at IS DISTINCT FROM attempted_at", Integer.class)).isZero();
    }

    @Test
    void succeededIsDerivedFromStatusAndLegacyInsertsStillWork() {
        db.update("INSERT INTO login_attempts(scope, key_hash, succeeded) VALUES ('ACCOUNT', 'legacy', FALSE)");
        assertThat(db.queryForObject("SELECT status FROM login_attempts WHERE key_hash='legacy'", String.class)).isEqualTo("FAILED");

        long pending = db.queryForObject("""
                INSERT INTO login_attempts(scope, key_hash, status, expires_at) VALUES ('ACCOUNT', 'p1', 'PENDING', now() + interval '30 seconds')
                RETURNING id""", Long.class);
        assertThat(db.queryForObject("SELECT succeeded FROM login_attempts WHERE id=?", Boolean.class, pending)).isNull();
        db.update("UPDATE login_attempts SET status='ABANDONED' WHERE id=?", pending);
        assertThat(db.queryForObject("SELECT succeeded FROM login_attempts WHERE id=?", Boolean.class, pending)).isNull();

        assertThatThrownBy(() -> db.update("INSERT INTO login_attempts(scope, key_hash, status) VALUES ('ACCOUNT', 'p2', 'PENDING')"))
                .hasMessageContaining("login_attempts_pending_expires");
        assertThatThrownBy(() -> db.update("INSERT INTO login_attempts(scope, key_hash) VALUES ('ACCOUNT', 'none')"))
                .hasMessageContaining("needs status");
        db.update("DELETE FROM login_attempts WHERE key_hash IN ('legacy', 'p1')");
    }

    @Test
    void aDecidedAttemptCannotBeDecidedAgain() {
        long id = db.queryForObject("""
                INSERT INTO login_attempts(scope, key_hash, status, expires_at) VALUES ('IP', 'once', 'PENDING', now() + interval '30 seconds')
                RETURNING id""", Long.class);
        assertThat(db.update("UPDATE login_attempts SET status='FAILED', decided_at=now() WHERE id=? AND status='PENDING'", id)).isEqualTo(1);
        assertThat(db.update("UPDATE login_attempts SET status='SUCCEEDED', decided_at=now() WHERE id=? AND status='PENDING'", id)).isZero();
        assertThatThrownBy(() -> db.update("UPDATE login_attempts SET status='SUCCEEDED' WHERE id=?", id)).hasMessageContaining("already decided");
        assertThat(db.queryForObject("SELECT status FROM login_attempts WHERE id=?", String.class, id)).isEqualTo("FAILED");
        db.update("DELETE FROM login_attempts WHERE key_hash='once'");
    }
}
