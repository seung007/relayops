package com.relayops.security;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.runtime.RuntimeRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 작업자 역할: 시드·기동 보정을 맡고, API가 넘겨 둔 실행을 스스로 잡아 끝낸다(자기 폴링 스레드, 스프링 예약 기능은 켜지 않음). */
@SpringBootTest(properties = {RuntimeRole.PROPERTY + "=worker", "relayops.runtime.worker.poll=PT0.2S"})
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RuntimeRoleWorkerTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired DailyCustomerRuns runs;
    @Autowired CustomerStateDailyRun stateRun;
    @Autowired ApplicationContext context;

    @Test
    void workerTakesAHandedOffRunAndFinishesIt() throws InterruptedException {
        assertThat(context.getBeansOfType(F0SyntheticSeed.class)).as("시드는 작업자에서").hasSize(1);
        assertThat(context.containsBean("queuedRunWorker")).isTrue();
        assertThat(context.containsBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor"))
                .as("@Scheduled 처리기를 켜지 않음(Compose에서 꺼진 주기 작업이 깨어나지 않게)").isFalse();
        clearDailyRuns(db);
        long orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        // API 복제본이 넘긴 것과 같은 상태: 실행권은 살아 있고 실행자 값이 "queued:"
        DailyCustomerRuns.Run accepted = runs.accept(stateRun, orgA, userId(db, ADMIN), task -> { });
        db.update("UPDATE job_runs SET lease_owner = 'queued:' || lease_owner WHERE id = ?", accepted.id());
        String status = null;
        for (int i = 0; i < 150 && !"SUCCEEDED".equals(status); i++) {
            Thread.sleep(200);
            status = db.queryForObject("SELECT status FROM job_runs WHERE id = ?", String.class, accepted.id());
        }
        assertThat(status).as("작업자가 넘겨 둔 실행을 잡아 끝냄").isEqualTo("SUCCEEDED");
        assertThat(db.queryForList("SELECT result FROM job_attempts WHERE job_run_id = ? ORDER BY attempt_no", String.class, accepted.id()))
                .containsExactly("SUCCEEDED");
    }
}
