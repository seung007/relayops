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

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 상품 주기 조정 제안 주소(설계서 2부 5장 "일수 조정"). 계산 요청·결정은 마케팅 담당자만, 보기는 대표·운영 관리자도, CSRF·감사·다른 회사 404. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class CycleProposalApiTest {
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
    void theMarketerComputesAndDecidesWhileOwnerAndAdminOnlyRead() {
        long org = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        long marketerId = userId(db, MARKETER);
        Instant now = Instant.now();
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, 'SKU-CPA', '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org);
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                org, product, marketerId);
        db.update("""
                INSERT INTO cdp_ingestion_runs(organization_id, source_system, batch_key, requested_by, status, received_at)
                VALUES (?, 'COMMERCE', 'cpa-sync', ?, 'COMPLETED', ?)""", org, marketerId, Timestamp.from(now));
        for (int i = 0; i <= 30; i++) {
            long c = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id", Long.class, org, "cpa-" + i);
            for (int ago : i == 0 ? new int[]{120} : new int[]{80, 40}) {
                long order = db.queryForObject("""
                        INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                        Long.class, org, c, "ORD-CPA-" + i + "-" + ago, Timestamp.from(now.minus(Duration.ofDays(ago))));
                db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                        org, order, product);
            }
        }
        String path = "/api/console/products/" + product + "/cycle-proposals";
        assertThat(as(OWNER).post(path, Map.of()).status()).isEqualTo(403);
        Session marketer = as(MARKETER);
        assertThat(marketer.http().post(path, Map.of()).status()).as("CSRF 없음").isEqualTo(403);
        HttpProbe.Reply computed = marketer.post(path, Map.of());
        assertThat(computed.status()).isEqualTo(200);
        assertThat(computed.json().get("status").asText()).isEqualTo("PROPOSED");
        String id = computed.json().get("proposalId").asText();

        assertThat(as(OWNER).http().get("/api/console/cycle-proposals?status=PROPOSED").json().get("items").get(0).get("proposedDays").asInt()).isEqualTo(36);
        assertThat(as(ADMIN).http().get("/api/console/cycle-proposals").status()).isEqualTo(200);
        assertThat(as(AGENT).http().get("/api/console/cycle-proposals").status()).isEqualTo(403);
        assertThat(as(B_OWNER).http().get("/api/console/cycle-proposals").json().get("items").size()).as("다른 회사 제안 안 보임").isZero();
        String decide = "/api/console/cycle-proposals/" + id + "/decision";
        assertThat(as(ADMIN).post(decide, Map.of("decision", "APPROVE", "reason", "승인")).status()).isEqualTo(403);
        assertThat(marketer.post(decide, Map.of("decision", "APPROVE")).status()).isEqualTo(422);
        HttpProbe.Reply approved = marketer.post(decide, Map.of("decision", "APPROVE", "reason", "실제 간격 반영"));
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.json().get("cycleVersion").asInt()).isEqualTo(2);
        assertThat(marketer.post(decide, Map.of("decision", "REJECT", "reason", "다시")).status()).isEqualTo(409);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type = 'CYCLE_PROPOSAL' AND aggregate_id = ?", Integer.class,
                Long.parseLong(id))).isEqualTo(1);
    }
}
