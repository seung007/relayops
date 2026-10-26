package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.crm.recovery.RecoveryConfirmations;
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

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 고객 해결 확인·37일 결과(부록 B-8 "고객 해결 확인·37일 결과 첫 구현"). f0 + crm 설정, 고객 주소는 머리글 토큰 신원.
 * GET은 사건 0, 명시 POST만 사건, 멱등·일회성·오래된 revision, 부정 응답의 위험 근거, 결과 집계 권한.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RecoveryConfirmationApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String HEADER = "X-Customer-Token";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired RecoveryConfirmations confirmations;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
    }

    record Fixture(long customer, long entry, String token) {}

    Fixture fixture(Duration enteredAgo) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "confirm-" + System.nanoTime());
        Long[] conversations = new Long[2];
        for (int i = 0; i < 2; i++) {
            conversations[i] = db.queryForObject("INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (?, ?, '합성', 'RESOLVED') RETURNING id",
                    Long.class, orgA, customer);
        }
        Instant entered = Instant.now().minus(enteredAgo);
        long entry = db.queryForObject("""
                INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids,
                    wait_until, auto_step_status, send_basis_at, send_expires_at, message_status, settings_version_id)
                VALUES (?, ?, current_date, ?, 'TREATMENT', ?, ?, 'READY', ?, ?, 'ACCEPTED', 0) RETURNING id""", Long.class,
                orgA, customer, java.sql.Timestamp.from(entered), conversations, java.sql.Timestamp.from(entered.plus(Duration.ofDays(7))),
                java.sql.Timestamp.from(entered), java.sql.Timestamp.from(entered.plus(Duration.ofHours(48))));
        String token = confirmations.issue(orgA, customer, entry, 1, entered).orElseThrow();
        assertThat(confirmations.issue(orgA, customer, entry, 1, entered)).as("진입마다 토큰 1개").isEmpty();
        return new Fixture(customer, entry, token);
    }

    HttpProbe.Reply post(Fixture f, String token, int revision, String answer, String key) {
        return new HttpProbe(port).post("/api/customer/recoveries/" + f.entry() + "/confirmation",
                Map.of("basisRevision", revision, "answer", answer, "idempotencyKey", key), HEADER, token);
    }

    int events(long entry) {
        return db.queryForObject("SELECT count(*) FROM recovery_confirmation_events WHERE entry_id = ?", Integer.class, entry);
    }

    @Test
    void aPreviewGetCreatesNothingAndAnExplicitPostConfirmsOnce() {
        Fixture f = fixture(Duration.ofDays(1));
        String path = "/api/customer/recoveries/" + f.entry();
        assertThat(new HttpProbe(port).get(path).status()).as("토큰 없음").isEqualTo(404);
        assertThat(new HttpProbe(port).get(path, HEADER, "wrong").status()).isEqualTo(404);
        HttpProbe.Reply view = new HttpProbe(port).get(path, HEADER, f.token());
        assertThat(view.status()).isEqualTo(200);
        assertThat(view.json().get("conversationCount").asInt()).isEqualTo(2);
        assertThat(view.json().get("currentFullyConfirmed").asBoolean()).isFalse();
        assertThat(view.body()).doesNotContain("TREATMENT").doesNotContain("score").doesNotContain("experimentGroup");
        assertThat(events(f.entry())).as("미리보기 GET은 확인 사건 0").isZero();

        HttpProbe.Reply confirmed = post(f, f.token(), 1, "RESOLVED", "k-1");
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
        assertThat(confirmed.json().get("currentFullyConfirmed").asBoolean()).isTrue();
        String first = confirmed.json().get("firstFullConfirmationAt").asText();
        assertThat(events(f.entry())).isEqualTo(1);

        assertThat(post(f, f.token(), 1, "RESOLVED", "k-1").json().get("firstFullConfirmationAt").asText()).as("같은 키·같은 본문").isEqualTo(first);
        assertThat(post(f, f.token(), 1, "NOT_RESOLVED", "k-1").json().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        HttpProbe.Reply again = post(f, f.token(), 1, "RESOLVED", "k-2");
        assertThat(again.status()).as("일회성").isEqualTo(410);
        assertThat(events(f.entry())).isEqualTo(1);
        assertThat(db.queryForObject("SELECT first_confirmed_at IS NOT NULL FROM crm_recovery_entries WHERE id = ?", Boolean.class, f.entry())).isTrue();
    }

    @Test
    void aStaleRevisionGets409WithTheCurrentScopeAndNothingIsRecorded() {
        Fixture f = fixture(Duration.ofDays(1));
        db.update("UPDATE crm_recovery_entries SET basis_revision = 2 WHERE id = ?", f.entry());
        HttpProbe.Reply stale = post(f, f.token(), 1, "RESOLVED", "s-1");
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asText()).isEqualTo("STALE_BASIS");
        assertThat(stale.json().get("details").get("basisRevision").asInt()).isEqualTo(2);
        assertThat(events(f.entry())).isZero();
        assertThat(post(f, f.token(), 2, "RESOLVED", "s-2").status()).isEqualTo(200);
    }

    @Test
    void notResolvedBecomesCustomerUnresolvedEvidenceForEachBasisConversation() {
        Fixture f = fixture(Duration.ofDays(1));
        assertThat(post(f, f.token(), 1, "NOT_RESOLVED", "n-1").status()).isEqualTo(200);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM crm_risk_evidence_events WHERE customer_id = ? AND condition = 'CUSTOMER_UNRESOLVED' AND action = 'ASSERT'""",
                Integer.class, f.customer())).isEqualTo(2);
        HttpProbe owner = new HttpProbe(port);
        signedIn(owner, OWNER);
        assertThat(owner.get("/api/console/customers/" + f.customer() + "/risk").json().get("score").asInt()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT first_confirmed_at IS NULL FROM crm_recovery_entries WHERE id = ?", Boolean.class, f.entry())).isTrue();
    }

    @Test
    void aTokenOnlyOpensItsOwnEntryUntilItExpires() {
        Fixture a = fixture(Duration.ofDays(1));
        Fixture b = fixture(Duration.ofDays(1));
        assertThat(new HttpProbe(port).get("/api/customer/recoveries/" + b.entry(), HEADER, a.token()).status()).isEqualTo(404);
        Fixture old = fixture(Duration.ofDays(38));
        assertThat(new HttpProbe(port).get("/api/customer/recoveries/" + old.entry(), HEADER, old.token()).status()).as("37일 뒤 만료").isEqualTo(404);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_recovery_tokens WHERE token_sha256 = ?", Integer.class, a.token())).as("원문 저장 안 함").isZero();
    }

    @Test
    void resultsAreForResultRolesAndClassifyClosedWindows() {
        Fixture closed = fixture(Duration.ofDays(40));
        db.update("UPDATE crm_recovery_entries SET first_confirmed_at = entered_at + interval '2 days' WHERE id = ?", closed.entry());
        fixture(Duration.ofDays(1));
        HttpProbe owner = new HttpProbe(port);
        signedIn(owner, OWNER);
        HttpProbe.Reply results = owner.get("/api/console/crm/recovery-results");
        assertThat(results.status()).isEqualTo(200);
        JsonNode treatment = results.json().get("groups").get("TREATMENT");
        System.out.println("[P2-RESULTS] " + results.body());
        assertThat(treatment.get("CONFIRMED_NO_FOLLOWUP_COMPLAINT").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(treatment.get("observing").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(results.json().get("name").asText()).isEqualTo("회복 메시지 추가 효과");
        assertThat(results.json().get("confirmationRateDifference").get("status").asText()).isEqualTo("INSUFFICIENT_SAMPLE");
        HttpProbe agent = new HttpProbe(port);
        signedIn(agent, AGENT);
        assertThat(agent.get("/api/console/crm/recovery-results").status()).isEqualTo(403);
    }
}
