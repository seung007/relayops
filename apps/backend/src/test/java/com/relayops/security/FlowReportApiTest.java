package com.relayops.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 흐름 기간 보고 주소(부록 B-10). 마케팅 담당자·대표·운영 관리자만, 기간 검사, 읽기가 판정 판을 만들지 않음. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowReportApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
    }

    HttpProbe as(String email) {
        HttpProbe http = new HttpProbe(port);
        signedIn(http, email);
        return http;
    }

    @Test
    void readersGetThePeriodReportAndOthersAreRefused() {
        String path = "/api/console/reports/flow-period?from=2026-09-01&to=2026-09-30";
        HttpProbe.Reply owner = as(OWNER).get(path);
        assertThat(owner.status()).isEqualTo(200);
        assertThat(owner.json().get("timeZone").asText()).isEqualTo("Asia/Seoul");
        assertThat(owner.json().get("groups").get("TREATMENT").get("assigned").asLong()).isZero();
        assertThat(owner.json().get("comparison").get("status").asText()).isEqualTo("INSUFFICIENT_SAMPLE");
        assertThat(as(MARKETER).get(path).status()).isEqualTo(200);
        assertThat(as(ADMIN).get(path).status()).isEqualTo(200);
        assertThat(as(AGENT).get(path).status()).isEqualTo(403);
        assertThat(as(PLANNER).get(path).status()).isEqualTo(403);
        assertThat(as(OWNER).get("/api/console/reports/flow-period?from=2026-09-30&to=2026-09-01").status()).isEqualTo(400);
        assertThat(as(OWNER).get("/api/console/reports/flow-period?from=2025-01-01&to=2026-09-01").status()).as("366일 초과").isEqualTo(400);
        assertThat(as(OWNER).get("/api/console/reports/flow-period?from=9월&to=2026-09-01").status()).isEqualTo(400);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_enrollment_outcome_revisions", Integer.class)).as("읽기는 판정을 만들지 않음").isZero();
    }
}
