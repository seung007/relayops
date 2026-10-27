package com.relayops;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 마이그레이션 전용 실행: Spring 앱 없이 같은 마이그레이션 파일로 끝까지 적용하고, 앱이 기동할 때만 하는 쓰기(합성 시드·보정)는 하지 않는다.
 */
@Testcontainers
class MigrateOnlyTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Test
    void usesTheSameMigrationLocationAsTheApplication() throws IOException {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yml).contains("locations: " + MigrateOnly.LOCATIONS);
        assertThat(yml).contains("${RELAYOPS_DB_URL:" + MigrateOnly.DEFAULT_URL + "}");
        assertThat(yml).contains("${RELAYOPS_DB_USERNAME:" + MigrateOnly.DEFAULT_USERNAME + "}");
        assertThat(yml).contains("${RELAYOPS_DB_PASSWORD:" + MigrateOnly.DEFAULT_PASSWORD + "}");
    }

    @Test
    void appliesEveryMigrationAndStartsNothingElse() throws Exception {
        assertThat(MigrateOnly.requested(new String[0], Map.of("RELAYOPS_MIGRATE_ONLY", "true"))).isTrue();
        assertThat(MigrateOnly.requested(new String[]{"--migrate-only"}, Map.of())).isTrue();
        assertThat(MigrateOnly.requested(new String[0], Map.of())).isFalse();

        Map<String, String> env = Map.of("RELAYOPS_DB_URL", POSTGRES.getJdbcUrl(), "RELAYOPS_DB_USERNAME", POSTGRES.getUsername(),
                "RELAYOPS_DB_PASSWORD", POSTGRES.getPassword());
        String latest;
        try (Stream<Path> files = Files.list(Path.of("src/main/resources/db/migration"))) {
            latest = files.map(p -> p.getFileName().toString()).filter(n -> n.matches("V\\d+__.*\\.sql"))
                    .map(n -> n.substring(1, n.indexOf("__"))).max(Comparator.comparingInt(Integer::parseInt)).orElseThrow();
        }
        assertThat(MigrateOnly.migrate(env)).isEqualTo(latest);
        assertThat(MigrateOnly.migrate(env)).as("다시 실행해도 같은 판, 적용 0").isEqualTo(latest);

        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            assertThat(count(c, "SELECT count(*) FROM flyway_schema_history WHERE NOT success")).isZero();
            assertThat(count(c, "SELECT count(*) FROM organizations WHERE name LIKE 'F0 시험 회사%'")).as("f0 합성 시드 없음").isZero();
            assertThat(count(c, "SELECT count(*) FROM users WHERE email_normalized LIKE '%@f0.relayops.test'")).as("f0 직원 없음").isZero();
            assertThat(count(c, "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()"))
                    .as("끝난 뒤 남은 연결 없음").isZero();
        }
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
