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

import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 소모품 흐름 주소(부록 B-8 "소모품 재구매 흐름 첫 구현")의 역할·CSRF·판 충돌·회사 격리. f0 + crm 설정. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class FlowApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply send(String method, String path, Object body) {
            return http.send(method, path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        return new Session(http, signedIn(http, email));
    }

    long product(long organization) {
        return db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, organization, "API-" + System.nanoTime());
    }

    @Test
    void marketerSetsVersionedCyclesAndOthersCannot() {
        long p = product(orgA);
        Session marketer = as(MARKETER);
        String path = "/api/console/products/" + p + "/cycle";
        HttpProbe.Reply first = marketer.send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 0, "reason", "합성 시작값"));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(first.json().get("version").asInt()).isEqualTo(1);
        assertThat(marketer.send("PUT", path, Map.of("cycleDays", 40, "enabled", true, "expectedVersion", 0, "reason", "늦은 요청")).status())
                .isEqualTo(409);
        assertThat(marketer.send("PUT", path, Map.of("cycleDays", 400, "enabled", true, "expectedVersion", 1, "reason", "범위 밖")).status())
                .isEqualTo(422);
        assertThat(marketer.http().send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 1, "reason", "x")).json()
                .get("code").asText()).isEqualTo("CSRF_INVALID");
        assertThat(as(OWNER).send("PUT", path, Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 1, "reason", "x")).status()).isEqualTo(403);
        assertThat(marketer.send("PUT", "/api/console/products/" + product(orgB) + "/cycle",
                Map.of("cycleDays", 30, "enabled", true, "expectedVersion", 0, "reason", "x")).status()).as("다른 회사 상품").isEqualTo(404);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='PRODUCT' AND aggregate_id=?", Integer.class, p)).isEqualTo(1);
    }

    @Test
    void enablingRecordsActivationAndResultsAreFakeAndGuarded() {
        Session marketer = as(MARKETER);
        assertThat(marketer.send("POST", "/api/console/flows/CONSUMABLE_REORDER_V1/enable", Map.of()).status()).isEqualTo(422);
        HttpProbe.Reply enabled = marketer.send("POST", "/api/console/flows/CONSUMABLE_REORDER_V1/enable", Map.of("reason", "합성 시연"));
        assertThat(enabled.status()).as(enabled.body()).isEqualTo(200);
        assertThat(enabled.json().get("enabled").asBoolean()).isTrue();
        assertThat(enabled.json().get("activated_at").isNull()).isFalse();

        HttpProbe.Reply results = marketer.http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results");
        assertThat(results.status()).isEqualTo(200);
        assertThat(results.json().get("dataKind").asText()).isEqualTo("FAKE");
        assertThat(as(OWNER).http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results").status()).isEqualTo(200);
        assertThat(as(PLANNER).http().get("/api/console/flows/CONSUMABLE_REORDER_V1/results").status()).isEqualTo(403);
        assertThat(as(AGENT).send("POST", "/api/console/crm/flow-evaluations", Map.of("customerId", "1")).status()).isEqualTo(403);
    }
}
