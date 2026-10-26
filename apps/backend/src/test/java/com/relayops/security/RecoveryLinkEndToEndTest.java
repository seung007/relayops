package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 고객 해결 확인 끝에서 끝까지(부록 B-8 "고객 해결 확인 연결", 야간 후속 지시 ②). 위험 근거 → 팀장 평가 → 회복 진입 → FAKE 회복 메시지 접수 →
 * 메시지 본문의 링크(# 뒤 토큰) → 고객 GET(사건 0, 캐시 금지) → 명시 POST → 확인 사건 → 결과 집계(관측 중). 직원 작업 완료·고객 확인·37일 결과는 따로 본다.
 * 발송 창(10~18시) 때문에 회복 평가 시계만 오늘 또는 어제 11시(서울)로 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RecoveryLinkEndToEndTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final Pattern LINK = Pattern.compile("/recoveries/(\\d+)#token=([A-Za-z0-9_-]+)");

    @TestConfiguration
    static class FixedClock {
        @Bean
        Clock crmClock() {
            ZonedDateTime now = ZonedDateTime.now(SEOUL);
            ZonedDateTime eleven = now.withHour(11).withMinute(0).withSecond(0).withNano(0);
            return Clock.fixed((now.getHour() < 11 ? eleven.minusDays(1) : eleven).toInstant(), SEOUL);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired Clock clock;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
    }

    record Session(HttpProbe http, String token) {}

    Session manager() {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, MANAGER);
        assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
        return new Session(http, csrf(http));
    }

    /** 해결된 상담 두 건에 고객 미해결 근거가 있는 동의 고객(점수 2). 근거 상담이 모두 해결이라 바로 처리 준비가 된다. */
    long riskyConsentedCustomer() {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "link-e2e-" + System.nanoTime());
        Instant experienced = clock.instant().minusSeconds(3 * 86400);
        for (int i = 0; i < 2; i++) {
            long conversation = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'RESOLVED') RETURNING id",
                    Long.class, orgA, customer);
            db.update("""
                    INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at)
                    VALUES (?, ?, ?, 'CUSTOMER_UNRESOLVED', 'ASSERT', ?, ?)""", orgA, customer, conversation, "e2e:" + conversation,
                    Timestamp.from(experienced));
        }
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", orgA, customer, "consent-e2e-" + customer,
                Timestamp.from(experienced.minusSeconds(86400 * 30)));
        return customer;
    }

    @Test
    void aFakeRecoveryMessageLinkLeadsToOneExplicitConfirmation() {
        Session manager = manager();
        long customer;
        JsonNode entry;
        do { // 대조군에는 메시지가 없으므로 발송군이 나올 때까지 합성 고객을 만든다(배정은 진입 때 해시로 고정)
            customer = riskyConsentedCustomer();
            HttpProbe.Reply evaluated = manager.http().post("/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(customer)),
                    CSRF_HEADER, manager.token());
            assertThat(evaluated.status()).as(evaluated.body()).isEqualTo(200);
            entry = evaluated.json().get("entry");
        } while (!"TREATMENT".equals(entry.get("experimentGroup").asText()));
        assertThat(entry.get("messageStatus").asText()).as(entry.toString()).isEqualTo("ACCEPTED");

        String body = db.queryForObject("SELECT rendered_preview FROM crm_message_attempts WHERE entry_id = ? AND step = 1", String.class,
                entry.get("id").asLong());
        Matcher link = LINK.matcher(body);
        assertThat(link.find()).as("FAKE 메시지 본문에 확인 링크: " + body).isTrue();
        String id = link.group(1);
        String token = link.group(2);
        assertThat(id).isEqualTo(entry.get("id").asText());

        HttpProbe customerSide = new HttpProbe(port);
        HttpProbe.Reply view = customerSide.get("/api/customer/recoveries/" + id, "X-Customer-Token", token);
        assertThat(view.status()).isEqualTo(200);
        assertThat(view.header("Cache-Control")).contains("no-store");
        assertThat(view.header("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(view.body()).doesNotContain(token).doesNotContain("TREATMENT").doesNotContain("score").doesNotContain("note");
        assertThat(db.queryForObject("SELECT count(*) FROM recovery_confirmation_events WHERE entry_id = ?", Integer.class, Long.parseLong(id)))
                .as("열어 보기는 사건 0").isZero();

        Map<String, Object> answer = Map.of("basisRevision", view.json().get("basisRevision").asInt(), "answer", "RESOLVED", "idempotencyKey", "e2e-1");
        HttpProbe.Reply confirmed = customerSide.post("/api/customer/recoveries/" + id + "/confirmation", answer, "X-Customer-Token", token);
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
        assertThat(customerSide.post("/api/customer/recoveries/" + id + "/confirmation", answer, "X-Customer-Token", token).status())
                .as("같은 키 재시도").isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM recovery_confirmation_events WHERE entry_id = ?", Integer.class, Long.parseLong(id))).isEqualTo(1);
        assertThat(customerSide.get("/api/customer/recoveries/" + id, "X-Customer-Token", token + "x").status()).as("변조").isEqualTo(404);

        // 고객 확인은 직원 작업 완료와 별개이고, 37일 창이 열려 있으면 결과는 관측 중이다.
        assertThat(db.queryForObject("SELECT count(*) FROM crm_tasks WHERE entry_id = ? AND status = 'DONE'", Integer.class, Long.parseLong(id))).isZero();
        HttpProbe owner = new HttpProbe(port);
        signedIn(owner, OWNER);
        JsonNode treatment = owner.get("/api/console/crm/recovery-results").json().get("groups").get("TREATMENT");
        System.out.println("[P2-LINK-E2E] " + treatment);
        assertThat(treatment.get("observing").asInt()).isGreaterThanOrEqualTo(1);
    }
}
