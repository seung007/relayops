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

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 승인함 "내가 낸 요청"(E17). 로그인한 직원이 낸 요청만, 지금 회사 안에서, 원장 상태 그대로 보이고 결정 대기·결정됨으로 갈린다.
 * 다른 직원·다른 회사의 요청은 섞이지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class MyRequestsApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String PATH = "/api/console/crm/my-requests";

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

    HttpProbe signed(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
        return http;
    }

    long adjustment(long org, String status, long requester, Long decider) {
        return db.queryForObject("""
                INSERT INTO crm_flow_adjustments(organization_id, flow_key, layer, change_kind, basis, requested_by, requester_note, status, decided_by,
                    decision_reason, decided_at)
                VALUES (?, 'CONSUMABLE_REORDER_V1', 'INQUIRY', 'REDUCE_TO_ONE_STEP', '{}'::jsonb, ?, '시험', ?, ?, ?, ?) RETURNING id""", Long.class,
                org, requester, status, decider, decider == null ? null : "표본 더 봄", decider == null ? null : java.sql.Timestamp.from(java.time.Instant.now()));
    }

    @Test
    void listsOnlyMyRequestsInTheCurrentCompanySplitByOpenAndDecided() {
        long manager = userId(db, MANAGER);
        long marketer = userId(db, MARKETER);
        db.update("DELETE FROM crm_flow_adjustments");
        long decided = adjustment(orgA, "REJECTED", manager, marketer);
        long open = adjustment(orgA, "PROPOSED", manager, null);
        adjustment(orgB, "PROPOSED", manager, null);
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "mr-" + System.nanoTime());
        long conversation = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'IN_PROGRESS') RETURNING id",
                Long.class, orgA, customer);
        long approval = db.queryForObject("""
                INSERT INTO approvals(organization_id, conversation_id, status, requested_by) VALUES (?, ?, 'PENDING', ?) RETURNING id""",
                Long.class, orgA, conversation, manager);
        db.queryForObject("""
                INSERT INTO approvals(organization_id, conversation_id, status, requested_by) VALUES (?, ?, 'PENDING', ?) RETURNING id""",
                Long.class, orgA, conversation, userId(db, AGENT));

        HttpProbe http = signed(MANAGER);
        JsonNode openItems = http.get(PATH + "?state=OPEN").json().get("items");
        assertThat(openItems).hasSize(2);
        assertThat(openItems.findValuesAsText("id")).containsExactlyInAnyOrder(Long.toString(open), Long.toString(approval));
        assertThat(openItems.findValuesAsText("type")).containsExactlyInAnyOrder("FLOW_ADJUSTMENT", "TRANSACTION_APPROVAL");
        JsonNode decidedItems = http.get(PATH + "?state=DECIDED").json().get("items");
        assertThat(decidedItems).hasSize(1);
        assertThat(decidedItems.get(0).get("id").asText()).isEqualTo(Long.toString(decided));
        assertThat(decidedItems.get(0).get("decisionReason").asText()).isEqualTo("표본 더 봄");
        assertThat(decidedItems.get(0).get("decider").isNull()).isFalse();
        assertThat(http.get(PATH).json().get("items")).hasSize(3);
        assertThat(http.get(PATH + "?state=ALL").status()).isEqualTo(400);

        assertThat(signed(AGENT).get(PATH).json().get("items")).as("상담 담당자는 자기 요청 하나만").hasSize(1);
        assertThat(signed(MARKETER).get(PATH).json().get("items")).as("결정만 한 사람에게는 요청이 아님").isEmpty();
    }
}
