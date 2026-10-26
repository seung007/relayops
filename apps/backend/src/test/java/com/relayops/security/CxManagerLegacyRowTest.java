package com.relayops.security;

import com.relayops.support.LegacyCxManagerFixture;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CX_MANAGER 사용자 결정 A(2026-10-26): 새 CX_MANAGER 행은 로그인 정보 유무와 관계없이 모두 거부하고(V26),
 * 옛 시연 행은 그대로 둔다. 기존 행 보존·신규 생성 거부·시험 도우미 범위를 따로 본다(F0 인수 보강 검토 3-3절).
 */
@Testcontainers
class CxManagerLegacyRowTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static DriverManagerDataSource dataSource;
    static JdbcTemplate db;
    static List<Map<String, Object>> legacyBefore;

    @BeforeAll
    static void migrateFromV25WithLegacyRow() {
        dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        db = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("25").load().migrate();
        legacyBefore = db.queryForList("SELECT organization_id, user_id, role, enabled FROM organization_members WHERE role='CX_MANAGER'");
        assertThat(legacyBefore).extracting(row -> row.get("organization_id") + ":" + row.get("user_id")).containsExactly("1:3");

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        db.update("INSERT INTO organizations(id, name) VALUES (901, 'CX 이전 시험 회사')");
        db.update("INSERT INTO users(id, display_name) VALUES (901, '로그인 정보 없는 직원')");
        db.update("INSERT INTO users(id, display_name, email_normalized, password_hash) VALUES (902, '로그인 정보 있는 직원', 'cx902@migration.test', 'x')");
    }

    @Test
    void v26KeepsTheLegacyRowAndItsOtherColumnsStayEditable() {
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history WHERE success", String.class)).contains("26");
        assertThat(db.queryForList("SELECT organization_id, user_id, role, enabled FROM organization_members WHERE role='CX_MANAGER'"))
                .isEqualTo(legacyBefore);
        db.update("UPDATE organization_members SET enabled=FALSE WHERE organization_id=1 AND user_id=3");
        db.update("UPDATE organization_members SET enabled=TRUE WHERE organization_id=1 AND user_id=3");
        assertThat(db.queryForObject("SELECT role FROM organization_members WHERE organization_id=1 AND user_id=3", String.class))
                .isEqualTo("CX_MANAGER");
    }

    @Test
    void everyNewCxManagerRowIsRejected() {
        assertThatThrownBy(() -> db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (901, 901, 'CX_MANAGER')"))
                .as("로그인 정보 없는 직원").hasMessageContaining("legacy role");
        assertThatThrownBy(() -> db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (901, 902, 'CX_MANAGER')"))
                .as("로그인 정보 있는 직원").hasMessageContaining("legacy role");
        db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (901, 901, 'AGENT')");
        try {
            assertThatThrownBy(() -> db.update("UPDATE organization_members SET role='CX_MANAGER' WHERE organization_id=901 AND user_id=901"))
                    .as("다른 역할 → CX_MANAGER").hasMessageContaining("legacy role");
        } finally {
            db.update("DELETE FROM organization_members WHERE organization_id=901");
        }
    }

    @Test
    void theFixtureBypassesTheTriggerOnlyInsideItsOwnTransaction() throws Exception {
        try (SingleConnectionDataSource single = new SingleConnectionDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword(), true)) {
            JdbcTemplate sameConnection = new JdbcTemplate(single);
            LegacyCxManagerFixture.restore(sameConnection, 901, 901);
            try {
                assertThat(db.queryForObject("SELECT role FROM organization_members WHERE organization_id=901 AND user_id=901", String.class))
                        .isEqualTo("CX_MANAGER");
                assertThatThrownBy(() -> sameConnection.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (901, 902, 'CX_MANAGER')"))
                        .as("같은 연결").hasMessageContaining("legacy role");
                assertThatThrownBy(() -> db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (901, 902, 'CX_MANAGER')"))
                        .as("다른 연결").hasMessageContaining("legacy role");
                assertThat(sameConnection.queryForObject("SHOW session_replication_role", String.class)).isEqualTo("origin");
                assertThat(db.queryForObject("SELECT tgenabled::text FROM pg_trigger WHERE tgname='organization_members_no_new_cx_manager'",
                        String.class)).isEqualTo("O");
            } finally {
                db.update("DELETE FROM organization_members WHERE organization_id=901");
            }
        }
    }

    @Test
    void theFixtureRefusesAMissingParent() {
        assertThatThrownBy(() -> LegacyCxManagerFixture.restore(db, 901, 999_999))
                .hasMessageContaining("조직·직원이 없음");
        assertThat(db.queryForObject("SELECT count(*) FROM organization_members WHERE user_id=999999", Integer.class)).as("되돌림").isZero();
    }
}
