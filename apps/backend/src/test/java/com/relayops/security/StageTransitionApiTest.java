package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 생애 단계 이동표(E04). 발행된 활성 결과 두 개를 고객별로 맞댄 합계가 정의대로 바뀐 고객을 세고(신규 → 주기 초과), 독립 SQL로 센 표와 같으며,
 * 정정 뒤에는 높은 판을 읽고, 같은 결과끼리는 이동을 말하지 않고, 성과 화면 권한 밖 직책은 막힌다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class StageTransitionApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String PATH = "/api/console/crm/metrics/stage-transitions";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    LocalDate today;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        today = LocalDate.now(SEOUL);
    }

    long customerWithOrder(int daysAgo) {
        long c = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "st-" + System.nanoTime());
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, ?)",
                orgA, c, "ST-" + System.nanoTime(), Timestamp.from(today.minusDays(daysAgo).atTime(12, 0).atZone(SEOUL).toInstant()));
        return c;
    }

    HttpProbe admin() {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, ADMIN);
        HttpProbe.Reply r = http.settle(http.post("/api/console/crm/state-corrections",
                Map.of("fromDate", today.minusDays(2).toString(), "reason", "이동표 시험 발행"), CSRF_HEADER, token));
        assertThat(r.json().get("status").asText()).as(r.body()).isEqualTo("SUCCEEDED");
        return http;
    }

    /** 이동표와 같은 정의를 따로 쓴 SQL: 두 기준일의 활성 결과에서 고객별 단계를 맞대 센다. */
    Map<String, Long> independent(LocalDate from, LocalDate to) {
        Map<String, Long> out = new HashMap<>();
        db.query("""
                WITH f AS (SELECT v.customer_id, v.stage FROM crm_state_active_runs a JOIN customer_state_values v ON v.state_run_id = a.state_run_id
                           WHERE a.organization_id = ? AND a.basis_date = ?),
                     t AS (SELECT v.customer_id, v.stage FROM crm_state_active_runs a JOIN customer_state_values v ON v.state_run_id = a.state_run_id
                           WHERE a.organization_id = ? AND a.basis_date = ?)
                SELECT coalesce(f.stage, 'X') || '>' || coalesce(t.stage, 'X'), count(*) FROM f JOIN t USING (customer_id) GROUP BY 1""",
                rs -> { out.put(rs.getString(1), rs.getLong(2)); }, orgA, Date.valueOf(from), orgA, Date.valueOf(to));
        return out;
    }

    @Test
    void countsCustomersWhoseStageChangedBetweenPublishedResults() {
        long becomesOverdue = customerWithOrder(91); // 2일 전 경과 89일 = 신규, 오늘 91일 = 주기 초과(max(90, 60) 넘음)
        long churned = customerWithOrder(130);       // 상점 주기 60 × 2 = 120 넘음 → 두 날 모두 이탈
        HttpProbe http = admin();

        JsonNode body = http.get(PATH + "?from=" + today.minusDays(2) + "&to=" + today).json();
        assertThat(body.get("status").asText()).as(body.toString()).isEqualTo("OK");
        assertThat(body.get("from").get("basisDate").asText()).isEqualTo(today.minusDays(2).toString());
        assertThat(body.get("to").get("purpose").asText()).isEqualTo("CORRECTION");
        Map<String, Long> api = new HashMap<>();
        body.get("rows").forEach(r -> api.put(r.get("fromStage").asText() + ">" + r.get("toStage").asText(), r.get("customers").asLong()));
        assertThat(api.get("NEW>OVERDUE_FIRST")).isGreaterThanOrEqualTo(1L);
        assertThat(api.get("CHURNED>CHURNED")).isGreaterThanOrEqualTo(1L);
        Map<String, Long> expected = independent(today.minusDays(2), today);
        assertThat(api).as("독립 SQL과 같은 표(양쪽에 있는 고객)").containsAllEntriesOf(expected);
        assertThat(db.queryForObject("""
                SELECT v.stage FROM crm_state_active_runs a JOIN customer_state_values v ON v.state_run_id = a.state_run_id
                WHERE a.organization_id = ? AND a.basis_date = ? AND v.customer_id = ?""", String.class, orgA, Date.valueOf(today), becomesOverdue))
                .isEqualTo("OVERDUE_FIRST");
        assertThat(churned).isPositive();

        JsonNode same = http.get(PATH + "?from=" + today + "&to=" + today).json();
        assertThat(same.get("status").asText()).isEqualTo("SAME_SNAPSHOT");
        JsonNode before = http.get(PATH + "?from=" + today.minusDays(400) + "&to=" + today.minusDays(300)).json();
        assertThat(before.get("status").asText()).as("발행 전 기간").isEqualTo("NOT_PUBLISHED");
        assertThat(http.get(PATH + "?from=" + today + "&to=" + today.minusDays(1)).status()).isEqualTo(400);

        // 정정을 한 번 더 하면 높은 판을 읽는다
        int firstRevision = body.get("to").get("revision").asInt();
        admin();
        assertThat(http.get(PATH + "?from=" + today.minusDays(2) + "&to=" + today).json().get("to").get("revision").asInt()).isGreaterThan(firstRevision);
    }

    @Test
    void onlyPerformanceRolesReadTheTable() {
        for (String email : new String[]{OWNER, ADMIN, MARKETER, PLANNER}) {
            HttpProbe http = new HttpProbe(port);
            signedIn(http, email);
            assertThat(http.get(PATH).status()).as(email).isEqualTo(200);
        }
        HttpProbe agent = new HttpProbe(port);
        signedIn(agent, AGENT);
        assertThat(agent.get(PATH).status()).isEqualTo(403);
        HttpProbe manager = new HttpProbe(port);
        String token = signedIn(manager, MANAGER);
        select(manager, token, Long.toString(orgA));
        assertThat(manager.get(PATH).status()).isEqualTo(200);
    }
}
