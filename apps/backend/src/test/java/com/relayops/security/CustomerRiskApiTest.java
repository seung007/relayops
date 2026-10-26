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

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 관계 위험 조회(설계서 부록 B-8 "관계 위험 조회 첫 구현", 야간 위임 P2 첫 조각). f0 + crm 설정.
 * 파생 근거(FAILED 종료·만족도 1~2), 사건 표 근거(심각 의견)와 취소, 구간 시작, 역할별 칸 투영을 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class CustomerRiskApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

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

    Timestamp daysAgo(long days) {
        return Timestamp.from(today.minusDays(days).atTime(11, 0).atZone(SEOUL).toInstant());
    }

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "risk-" + System.nanoTime());
    }

    long conversation(long customer, String status, String outcome) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome) VALUES (?, ?, '합성 상담', ?, ?) RETURNING id""",
                Long.class, orgA, customer, status, outcome);
    }

    long satisfaction(long customer, long conversation, int score, long daysAgo) {
        return db.queryForObject("""
                INSERT INTO customer_satisfaction_responses(organization_id, conversation_id, customer_id, score, submitted_at)
                VALUES (?, ?, ?, ?, ?) RETURNING id""", Long.class, orgA, conversation, customer, score, daysAgo(daysAgo));
    }

    HttpProbe as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (!email.equals(AGENT) && !email.equals(OWNER) && !email.equals(ADMIN) && !email.equals(MARKETER) && !email.equals(PLANNER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
        }
        return http;
    }

    JsonNode risk(HttpProbe http, long customer) {
        HttpProbe.Reply reply = http.get("/api/console/customers/" + customer + "/risk");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    @Test
    void scoreCountsDistinctConversationsAndOpensAnEpisodeAtTwo() {
        long c = customer();
        long c1 = conversation(c, "CLOSED", "FAILED");
        db.update("""
                INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
                VALUES (?, ?, 'IN_PROGRESS', 'CLOSED', '합성', 'SYSTEM', ?)""", orgA, c1, daysAgo(10));
        satisfaction(c, c1, 1, 9);
        long c2 = conversation(c, "RESOLVED", null);
        satisfaction(c, c2, 4, 8);

        JsonNode one = risk(as(OWNER), c);
        System.out.println("[P2-RISK] " + one);
        assertThat(one.get("score").asInt()).as("한 상담에 근거 2개 → 1점").isEqualTo(1);
        assertThat(one.get("evidence")).hasSize(2);
        assertThat(one.get("episodeStart").isNull()).isTrue();
        assertThat(one.get("coverage").get("FAILED_CLOSE").asText()).isEqualTo("DERIVED");
        assertThat(one.get("coverage").get("CUSTOMER_UNRESOLVED").asText()).isEqualTo("EVENTS_ONLY");

        long c3 = conversation(c, "RESOLVED", null);
        long low = satisfaction(c, c3, 2, 3);
        JsonNode two = risk(as(OWNER), c);
        assertThat(two.get("score").asInt()).isEqualTo(2);
        assertThat(two.get("episodeStart").asText()).as("2점이 된 날").isEqualTo(today.minusDays(3).toString());

        // 근거 취소(사건 표의 CANCEL)는 그 근거만 빼고, 다른 상담 근거는 그대로
        db.update("""
                INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, reason)
                VALUES (?, ?, ?, 'LOW_SATISFACTION', 'CANCEL', ?, '합성: 오입력 확인')""", orgA, c, c3, "satisfaction:" + low);
        assertThat(risk(as(OWNER), c).get("score").asInt()).isEqualTo(1);
    }

    @Test
    void aStaffConfirmedSevereVocIsOnePointAndRaisedForReview() {
        long c = customer();
        long conversation = conversation(c, "IN_PROGRESS", null);
        db.update("""
                INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref,
                    experienced_at, severity, confirmed_by, confirmed_at)
                VALUES (?, ?, ?, 'CONFIRMED_HIGH_VOC', 'ASSERT', 'voc:1', ?, 'HIGH', ?, now())""",
                orgA, c, conversation, daysAgo(20), userId(db, MANAGER));
        JsonNode body = risk(as(OWNER), c);
        assertThat(body.get("score").asInt()).isEqualTo(1);
        assertThat(body.get("severeReview")).hasSize(1);
        assertThat(body.get("evidence").get(0).get("experiencedAt").asText()).as("원래 의견 발생 시각")
                .startsWith(today.minusDays(20).toString().substring(0, 7));

        // 직원 확인 없는 HIGH는 넣을 수 없음, 사건 표는 고칠 수 없음
        assertThatThrownBy(() -> db.update("""
                INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at, severity)
                VALUES (?, ?, ?, 'CONFIRMED_HIGH_VOC', 'ASSERT', 'voc:2', now(), 'HIGH')""", orgA, c, conversation)).hasMessageContaining("check");
        assertThatThrownBy(() -> db.update("UPDATE crm_risk_evidence_events SET reason='x'")).hasMessageContaining("append-only");
    }

    @Test
    void projectionFollowsTheRiskRowOfPartThreeChapterOne() {
        long c = customer();
        long conversation = conversation(c, "CLOSED", "FAILED");
        satisfaction(c, conversation, 1, 2);

        JsonNode marketer = risk(as(MARKETER), c);
        assertThat(marketer.get("score").asInt()).isEqualTo(1);
        assertThat(marketer.get("conditions")).extracting(JsonNode::asText).contains("LOW_SATISFACTION");
        assertThat(marketer.get("evidence").isNull()).as("마케터: 가린 이유 코드만").isTrue();

        HttpProbe.Reply planner = as(PLANNER).get("/api/console/customers/" + c + "/risk");
        assertThat(planner.status()).isEqualTo(403);
        assertThat(planner.json().get("code").asText()).isEqualTo("ROLE_FORBIDDEN");

        HttpProbe agent = as(AGENT);
        assertThat(agent.get("/api/console/customers/" + c + "/risk").status()).isEqualTo(404);
        // 종료된 상담은 고칠 수 없으므로 진행 중 상담에 담당자로 지정되어 근거가 생긴다.
        long open = conversation(c, "IN_PROGRESS", null);
        db.update("UPDATE conversations SET assigned_user_id=? WHERE id=?", userId(db, AGENT), open);
        assertThat(risk(agent, c).get("evidence")).as("근거 고객의 사실").hasSize(2);

        assertThat(as(MANAGER).get("/api/console/customers/" + c + "/risk").status()).isEqualTo(200);
        assertThat(new HttpProbe(port).get("/api/console/customers/" + c + "/risk").status()).isEqualTo(401);
    }
}
