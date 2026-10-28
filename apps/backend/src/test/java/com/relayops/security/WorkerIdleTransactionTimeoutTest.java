package com.relayops.security;

import com.relayops.runtime.RuntimeRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 멈춘 작업자(일시 정지·네트워크 끊김)가 연 트랜잭션은 실행권이 끝나도 DB 행 잠금을 쥐고 있어, 이어 받은 작업자가 같은 날짜에서 막힌다
 * (Kubernetes K03 얼림 시험에서 15분). 작업자 세션에 idle_in_transaction_session_timeout을 두면 DB가 그 세션을 끊고 잠금을 푼다.
 * 배치값은 deploy/k8s/app/worker.yaml(120s, AI 읽기 제한 60s보다 길고 실행권 5분보다 짧음). 시험은 같은 설정 경로로 2s를 쓴다.
 */
@SpringBootTest(properties = {RuntimeRole.PROPERTY + "=api",
        "spring.datasource.hikari.connection-init-sql=SET idle_in_transaction_session_timeout = '2s'"})
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class WorkerIdleTransactionTimeoutTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate db;

    @Test
    void aFrozenSessionsLocksAreReleasedSoTheSuccessorProceeds() throws Exception {
        db.execute("CREATE TABLE idle_tx_probe(id int PRIMARY KEY, v int)");
        db.update("INSERT INTO idle_tx_probe VALUES (1, 0)");
        try (Connection frozen = dataSource.getConnection(); Statement st = frozen.createStatement()) {
            frozen.setAutoCommit(false);
            st.executeUpdate("UPDATE idle_tx_probe SET v = 1 WHERE id = 1"); // 행 잠금을 쥔 채 멈춤
            long t0 = System.nanoTime();
            CompletableFuture<Integer> successor = CompletableFuture.supplyAsync(() -> db.update("UPDATE idle_tx_probe SET v = 2 WHERE id = 1"));
            assertThat(successor.get(20, TimeUnit.SECONDS)).as("이어 받은 쪽은 멈춘 세션이 끊긴 뒤 진행").isEqualTo(1);
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).isLessThan(15);
            // 깨어난 옛 세션은 이미 끊겨 커밋하지 못한다(옛 실행자 쓰기 0)
            assertThatThrownBy(frozen::commit).isInstanceOf(SQLException.class);
        }
        assertThat(db.queryForObject("SELECT v FROM idle_tx_probe WHERE id = 1", Integer.class)).isEqualTo(2);
    }
}
