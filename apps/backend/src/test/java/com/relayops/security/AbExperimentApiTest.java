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

/** 문구 A/B 실험 주소(설계서 3부 2장 "A/B 실험 보기"). 보기는 마케팅 담당자·대표·운영 관리자, 시작은 마케팅 담당자만, CSRF·회사 범위·감사 기록. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class AbExperimentApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        return new Session(http, signedIn(http, email));
    }

    @Test
    void onlyTheMarketerStartsAndReadersSeeTheObservationOfTheirCompanyOnly() {
        Session marketer = as(MARKETER);
        Map<String, Object> body = Map.of("variantBTemplate", "CONSUMABLE_REORDER_REMINDER_V1", "reason", "합성 문구 비교");
        assertThat(marketer.http().post("/api/console/experiments", body).status()).as("CSRF 없음").isEqualTo(403);
        assertThat(as(ADMIN).post("/api/console/experiments", body).status()).isEqualTo(403);
        assertThat(as(OWNER).post("/api/console/experiments", body).status()).isEqualTo(403);
        assertThat(marketer.post("/api/console/experiments", Map.of("variantBTemplate", "CONSUMABLE_REORDER_V1", "reason", "같은 문구")).status())
                .isEqualTo(422);

        HttpProbe.Reply started = marketer.post("/api/console/experiments", body);
        assertThat(started.status()).isEqualTo(201);
        String id = started.json().get("id").asText();
        assertThat(started.json().get("recruitDays").asInt()).as("모집 기간 시작값 14일").isEqualTo(14);
        assertThat(started.json().get("observation").get("kind").asText()).isEqualTo("CONTINUE");
        assertThat(started.json().get("variants").get(1).get("preview").asText()).contains("곧 떨어질");
        assertThat(marketer.post("/api/console/experiments", body).status()).as("진행 중 하나").isEqualTo(409);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type = 'AB_EXPERIMENT' AND aggregate_id = ?", Integer.class,
                Long.parseLong(id))).isEqualTo(1);

        Session owner = as(OWNER);
        assertThat(owner.http().get("/api/console/experiments").json().get("items").get(0).get("id").asText()).isEqualTo(id);
        HttpProbe.Reply one = owner.http().get("/api/console/experiments/" + id);
        assertThat(one.status()).isEqualTo(200);
        assertThat(one.json().get("dataKind").asText()).isEqualTo("FAKE");
        assertThat(as(ADMIN).http().get("/api/console/experiments/" + id).status()).isEqualTo(200);
        assertThat(as(AGENT).http().get("/api/console/experiments/" + id).status()).isEqualTo(403);
        assertThat(as(PLANNER).http().get("/api/console/experiments").status()).isEqualTo(403);
        assertThat(as(B_OWNER).http().get("/api/console/experiments/" + id).status()).as("다른 회사").isEqualTo(404);
        assertThat(owner.http().get("/api/console/experiments/abc").status()).isEqualTo(404);
    }
}
