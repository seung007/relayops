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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 직원 확인 위험 근거와 회복 근거 갱신(부록 B-8 "직원 확인 위험 근거와 회복 근거 갱신 첫 구현"). f0 + crm 설정, 실제 HTTP.
 * C01 같은 문제 재문의·심각 의견 확인이 위험·회복·즉시 검토로 이어짐, C02 근거 판과 추가 확인, C03 대조군 공통 확인 작업, C06 365일 넘는 구간.
 * 위험 근거는 직원 확인 주소가 만든다(가 조건 fixture는 C03·C06의 점수 준비에만 씀). 발송 창 때문에 시계를 오늘 또는 어제 11시(서울)로 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class RiskEvidenceRecoveryTest {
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
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    record Session(HttpProbe http, String token) {}

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    HttpProbe.Reply post(Session session, String path, Object body) {
        return session.http().post(path, body, CSRF_HEADER, session.token());
    }

    Instant now() {
        return clock.instant();
    }

    long customer(long org) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "risk-" + System.nanoTime());
    }

    /** 상담 하나. closedAt이 있으면 CLOSED와 종료 이력을 남긴다. */
    long conversation(long org, long customer, String status, String outcome, Instant createdAt, Instant closedAt, Long assignee) {
        long id = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome, created_at, assigned_user_id)
                VALUES (?, ?, '합성', ?, ?, ?, ?) RETURNING id""", Long.class, org, customer, status, outcome, Timestamp.from(createdAt), assignee);
        if (closedAt != null) {
            db.update("""
                    INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
                    VALUES (?, ?, 'IN_PROGRESS', 'CLOSED', '합성', 'SYSTEM', ?)""", org, id, Timestamp.from(closedAt));
        }
        return id;
    }

    /** 상담에 속한 고객 의견 한 조각과 모델 축(심각도). 직원 확인 전에는 위험 근거가 아니다. */
    long opinion(long org, Long conversation, Long customer, Instant occurredAt, String aiSeverity) {
        long manager = userId(db, MANAGER);
        long source = db.queryForObject("""
                INSERT INTO voc_sources(organization_id, source_type, source_system, source_record_id, original_text, occurred_at, conversation_id, customer_id)
                VALUES (?, 'SUPPORT_REQUEST', 'RELAYOPS', ?, '포장이 터져서 왔어요', ?, ?, ?) RETURNING id""", Long.class, org, "voc-" + System.nanoTime(),
                Timestamp.from(occurredAt), conversation, customer);
        long observation = db.queryForObject("""
                INSERT INTO voc_observations(organization_id, source_id, origin, span_start, span_end, quote, reason, created_by)
                VALUES (?, ?, 'HUMAN', 0, 5, '포장이 터져', '합성', ?) RETURNING id""", Long.class, org, source, manager);
        db.update("""
                INSERT INTO voc_classifications(organization_id, observation_id, taxonomy_version, subject_type, attribute, polarity, origin, ai_severity)
                VALUES (?, ?, 'v1', 'DELIVERY', 'PACKAGING', 'NEGATIVE', 'HUMAN', ?)""", org, observation, aiSeverity);
        db.update("""
                INSERT INTO voc_observation_axes(organization_id, observation_id, journey_stage, severity, ai_severity, derivation_version)
                VALUES (?, ?, 'DELIVERY', ?, ?, 'test')""", org, observation, aiSeverity, aiSeverity);
        return observation;
    }

    void consent(long customer) {
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, ?, 'fake-evidence', TRUE)""", orgA, customer, "consent-" + customer,
                Timestamp.from(now().minus(Duration.ofDays(60))));
    }

    JsonNode risk(Session session, long customer) {
        HttpProbe.Reply reply = session.http().get("/api/console/customers/" + customer + "/risk");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    JsonNode evaluate(Session session, long customer) {
        HttpProbe.Reply reply = post(session, "/api/console/crm/recovery-evaluations", Map.of("customerId", Long.toString(customer)));
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    HttpProbe.Reply reinquiry(Session session, long previous, long next) {
        return post(session, "/api/console/crm/risk-evidence/reinquiries",
                Map.of("previousConversationId", Long.toString(previous), "newConversationId", Long.toString(next), "reason", "같은 포장 문제"));
    }

    int events(String sourceRef) {
        return db.queryForObject("SELECT count(*) FROM crm_risk_evidence_events WHERE source_ref = ?", Integer.class, sourceRef);
    }

    @Test
    void aStaffConfirmedReinquiryScoresThePreviousConversationAtTheNewInquiryTimeWithinTheSevenDayWindow() throws Exception {
        Session manager = as(MANAGER);
        long c = customer(orgA);
        Instant closed = now().minus(Duration.ofDays(20));
        long previous = conversation(orgA, c, "CLOSED", "FAILED", closed.minus(Duration.ofDays(1)), closed, null);
        long exactlySeven = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofDays(7)), null, null);
        long late = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofDays(7)).plusSeconds(1), null, null);
        long early = conversation(orgA, c, "IN_PROGRESS", null, closed.minusSeconds(1), null, null);

        assertThat(reinquiry(manager, previous, late).status()).as("7일 초과").isEqualTo(422);
        assertThat(reinquiry(manager, previous, early).status()).as("종료 전에 시작").isEqualTo(422);
        HttpProbe.Reply open = reinquiry(manager, exactlySeven, previous);
        assertThat(open.status()).as("이전 상담이 종료 안 됨: " + open.body()).isEqualTo(422);

        HttpProbe.Reply confirmed = reinquiry(manager, previous, exactlySeven);
        System.out.println("[S1-C01-REINQUIRY] " + confirmed.body());
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(201);
        assertThat(confirmed.json().get("conversationId").asText()).as("점수는 이전 상담에").isEqualTo(Long.toString(previous));
        assertThat(Instant.parse(confirmed.json().get("experiencedAt").asText())).as("경험 시각 = 새 문의 시작(7일 경계 포함)")
                .isEqualTo(closed.plus(Duration.ofDays(7)));
        String ref = confirmed.json().get("sourceRef").asText();
        Map<String, Object> stored = db.queryForMap("SELECT confirmed_by, confirmed_at, experienced_at, source_revision FROM crm_risk_evidence_events WHERE source_ref = ?", ref);
        assertThat(((Number) stored.get("confirmed_by")).longValue()).isEqualTo(userId(db, MANAGER));
        assertThat(((Timestamp) stored.get("confirmed_at")).toInstant()).as("늦은 직원 확인 시각은 따로").isEqualTo(now());
        assertThat(stored.get("source_revision")).isEqualTo("new-conversation:" + exactlySeven);

        HttpProbe.Reply again = reinquiry(manager, previous, exactlySeven);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json().get("created").asBoolean()).isFalse();
        assertThat(events(ref)).as("같은 확인 반복은 사건 하나").isEqualTo(1);

        JsonNode scored = risk(manager, c);
        assertThat(scored.get("score").asInt()).as("FAILED + 재문의 확인 = 같은 상담 1점").isEqualTo(1);
        assertThat(scored.get("conditions").toString()).contains("SAME_ISSUE_REINQUIRY").contains("FAILED_CLOSE");

        // 다른 고객의 상담, 다른 회사 상담, 권한 없는 역할, CSRF 없음
        long other = conversation(orgA, customer(orgA), "IN_PROGRESS", null, closed.plus(Duration.ofDays(1)), null, null);
        assertThat(reinquiry(manager, previous, other).status()).isEqualTo(422);
        long foreign = conversation(orgB, customer(orgB), "IN_PROGRESS", null, closed.plus(Duration.ofDays(1)), null, null);
        assertThat(reinquiry(manager, previous, foreign).status()).as("다른 회사 상담").isEqualTo(404);
        assertThat(reinquiry(as(PLANNER), previous, exactlySeven).status()).isEqualTo(403);
        assertThat(manager.http().post("/api/console/crm/risk-evidence/reinquiries",
                Map.of("previousConversationId", Long.toString(previous), "newConversationId", Long.toString(exactlySeven))).status()).as("CSRF").isEqualTo(403);

        // 담당자: 담당이 아닌 상담이면 404, 담당 상담이면 확인 가능
        Session agent = as(AGENT);
        long second = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofDays(2)), null, null);
        assertThat(reinquiry(agent, previous, second).status()).isEqualTo(404);
        db.update("UPDATE conversations SET assigned_user_id = ? WHERE id = ?", userId(db, AGENT), second);
        assertThat(reinquiry(agent, previous, second).status()).isEqualTo(201);
        assertThat(risk(manager, c).get("score").asInt()).as("같은 이전 상담의 두 재문의도 1점").isEqualTo(1);

        // 동시에 같은 확인을 보내도 사건은 하나
        long third = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofDays(3)), null, null);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CyclicBarrier barrier = new CyclicBarrier(4);
        List<Future<Integer>> replies = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            replies.add(pool.submit(() -> {
                barrier.await();
                return reinquiry(manager, previous, third).status();
            }));
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : replies) statuses.add(f.get());
        pool.shutdown();
        assertThat(statuses).containsOnly(201, 200);
        assertThat(statuses.stream().filter(s -> s == 201).count()).as("동시 요청 중 한 번만 기록").isEqualTo(1);
        assertThat(events("reinquiry:" + previous + ":" + third)).isEqualTo(1);
    }

    @Test
    void aConfirmedHighOpinionCountsAtTheOriginalTimeAndOpensOneImmediateReviewWhileModelHighAloneDoesNot() {
        Session manager = as(MANAGER);
        long c = customer(orgA);
        long conv = conversation(orgA, c, "RESOLVED", null, now().minus(Duration.ofDays(4)), null, null);
        Instant occurred = now().minus(Duration.ofDays(3));
        long observation = opinion(orgA, conv, c, occurred, "HIGH");

        JsonNode before = risk(manager, c);
        assertThat(before.get("score").asInt()).as("모델 HIGH만으로는 근거 아님").isZero();
        assertThat(before.get("severeReview")).isEmpty();

        HttpProbe.Reply confirmed = post(manager, "/api/console/crm/risk-evidence/severe-opinions",
                Map.of("observationId", Long.toString(observation), "severity", "HIGH", "reason", "모델 판단에 동의"));
        System.out.println("[S1-C01-SEVERE] " + confirmed.body());
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(201);
        assertThat(Instant.parse(confirmed.json().get("experiencedAt").asText())).as("원래 의견 발생 시각").isEqualTo(occurred);
        String task = confirmed.json().get("severeReviewTaskId").asText();
        assertThat(db.queryForObject("SELECT kind || ':' || escalated_role FROM crm_tasks WHERE id = ?", String.class, Long.parseLong(task)))
                .as("점수 2를 기다리지 않는 즉시 검토, 팀장").isEqualTo("SEVERE_REVIEW:MANAGER");

        JsonNode after = risk(manager, c);
        assertThat(after.get("score").asInt()).isEqualTo(1);
        assertThat(after.get("severeReview")).hasSize(1);

        HttpProbe.Reply same = post(manager, "/api/console/crm/risk-evidence/severe-opinions", Map.of("observationId", Long.toString(observation), "severity", "HIGH"));
        assertThat(same.json().get("created").asBoolean()).isFalse();
        HttpProbe.Reply regraded = post(manager, "/api/console/crm/risk-evidence/severe-opinions",
                Map.of("observationId", Long.toString(observation), "severity", "CRITICAL", "reason", "더 심각"));
        assertThat(regraded.status()).as("심각도를 올리면 새 판").isEqualTo(201);
        assertThat(regraded.json().get("severeReviewTaskId").asText()).as("같은 원천의 즉시 검토는 하나").isEqualTo(task);
        assertThat(events("voc-observation:" + observation)).isEqualTo(2);
        assertThat(risk(manager, c).get("score").asInt()).isEqualTo(1);

        assertThat(post(manager, "/api/console/crm/risk-evidence/severe-opinions", Map.of("observationId", Long.toString(observation), "severity", "MEDIUM"))
                .status()).isEqualTo(400);
        long loose = opinion(orgA, null, c, occurred, "HIGH");
        assertThat(post(manager, "/api/console/crm/risk-evidence/severe-opinions", Map.of("observationId", Long.toString(loose), "severity", "HIGH")).status())
                .as("상담에 속하지 않은 의견").isEqualTo(422);
        long foreignCustomer = customer(orgB);
        long foreign = opinion(orgB, conversation(orgB, foreignCustomer, "RESOLVED", null, now().minus(Duration.ofDays(2)), null, null), foreignCustomer, occurred, "HIGH");
        assertThat(post(manager, "/api/console/crm/risk-evidence/severe-opinions", Map.of("observationId", Long.toString(foreign), "severity", "HIGH")).status())
                .as("다른 회사 의견").isEqualTo(404);
        assertThat(post(as(AGENT), "/api/console/crm/risk-evidence/severe-opinions", Map.of("observationId", Long.toString(observation), "severity", "HIGH"))
                .status()).as("담당 아닌 상담의 의견").isEqualTo(404);
    }

    @Test
    void cancellingOneEvidenceKeepsTheConversationPointWhileAnotherValidEvidenceRemains() {
        Session manager = as(MANAGER);
        long c = customer(orgA);
        Instant closed = now().minus(Duration.ofDays(10));
        long previous = conversation(orgA, c, "CLOSED", "FAILED", closed.minus(Duration.ofDays(1)), closed, null);
        long next = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofDays(1)), null, null);
        String reinquiryRef = reinquiry(manager, previous, next).json().get("sourceRef").asText();
        assertThat(risk(manager, c).get("score").asInt()).isEqualTo(1);

        Map<String, Object> cancelFailed = Map.of("customerId", Long.toString(c), "condition", "FAILED_CLOSE", "sourceRef",
                "conversation:" + previous + ":FAILED", "reason", "종료 결과 입력 오류");
        assertThat(post(manager, "/api/console/crm/risk-evidence/cancellations", cancelFailed).status()).isEqualTo(201);
        assertThat(risk(manager, c).get("score").asInt()).as("재문의 근거가 남아 1점 유지").isEqualTo(1);
        assertThat(post(manager, "/api/console/crm/risk-evidence/cancellations", cancelFailed).status()).isEqualTo(409);
        assertThat(post(manager, "/api/console/crm/risk-evidence/cancellations", Map.of("customerId", Long.toString(c), "condition", "SAME_ISSUE_REINQUIRY",
                "sourceRef", reinquiryRef, "reason", "다른 문제였음")).status()).isEqualTo(201);
        assertThat(risk(manager, c).get("score").asInt()).isZero();
        assertThat(post(as(AGENT), "/api/console/crm/risk-evidence/cancellations", cancelFailed).status()).as("취소는 팀장만").isEqualTo(403);
        assertThat(post(manager, "/api/console/crm/risk-evidence/cancellations", Map.of("customerId", Long.toString(c), "condition", "FAILED_CLOSE",
                "sourceRef", "conversation:" + previous + ":FAILED")).status()).as("사유 필수").isEqualTo(400);
        assertThat(db.queryForObject("SELECT count(*) FROM crm_risk_evidence_events WHERE customer_id = ? AND action = 'CANCEL'", Integer.class, c))
                .as("취소도 추가 사건(이력 보존)").isEqualTo(2);
    }

    /** 처리 준비된(확인 종료) 이전 상담과 7일 안 재문의 한 쌍. 직원이 같은 문제로 확인한다. */
    long confirmedReinquiry(Session manager, long customer, int daysAgo) {
        Instant closed = now().minus(Duration.ofDays(daysAgo));
        long previous = conversation(orgA, customer, "CLOSED", "CONFIRMED_RESOLVED", closed.minus(Duration.ofHours(5)), closed, null);
        long next = conversation(orgA, customer, "RESOLVED", null, closed.plus(Duration.ofDays(1)), null, null);
        assertThat(reinquiry(manager, previous, next).status()).isEqualTo(201);
        return previous;
    }

    @Test
    void newEvidenceAddsABasisRevisionAndTheCustomerConfirmsItWithANewlyRequestedLinkWithoutResendingThePast() {
        Session manager = as(MANAGER);
        long c;
        JsonNode entry;
        List<Long> basis = new ArrayList<>();
        do { // 추가 확인은 발송군만. 대조군이면 다른 합성 고객으로
            c = customer(orgA);
            consent(c);
            basis.clear();
            basis.add(confirmedReinquiry(manager, c, 12));
            basis.add(confirmedReinquiry(manager, c, 9));
            entry = evaluate(manager, c).get("entry");
            if ("CONTROL".equals(entry.get("experimentGroup").asText())) {
                assertThat(post(manager, "/api/console/crm/recovery-entries/" + entry.get("id").asText() + "/confirmation-requests", Map.of()).status())
                        .as("대조군에는 보내지 않음").isEqualTo(409);
            }
        } while (!"TREATMENT".equals(entry.get("experimentGroup").asText()));
        String entryId = entry.get("id").asText();
        assertThat(entry.get("messageStatus").asText()).as(entry.toString()).isEqualTo("ACCEPTED");
        Map<String, Object> fixed = db.queryForMap("SELECT entered_at, wait_until, send_basis_at, send_expires_at, experiment_group FROM crm_recovery_entries WHERE id = ?",
                Long.parseLong(entryId));
        String[] first = link(entryId, 1);

        HttpProbe customer = new HttpProbe(port);
        HttpProbe.Reply confirmed = customer.post("/api/customer/recoveries/" + entryId + "/confirmation",
                Map.of("basisRevision", 1, "answer", "RESOLVED", "idempotencyKey", "rev1"), "X-Customer-Token", first[1]);
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
        Timestamp firstConfirmedAt = db.queryForObject("SELECT first_confirmed_at FROM crm_recovery_entries WHERE id = ?", Timestamp.class, Long.parseLong(entryId));
        assertThat(firstConfirmedAt).isNotNull();
        assertThat(post(manager, "/api/console/crm/recovery-entries/" + entryId + "/confirmation-requests", Map.of()).status())
                .as("새 근거 없으면 요청 불가").isEqualTo(409);

        // 회복 중 새 불리한 경험 → 다음 평가에서 근거 판 2
        long added = confirmedReinquiry(manager, c, 3);
        JsonNode extended = evaluate(manager, c).get("entry");
        System.out.println("[S1-C02-REVISION] " + extended);
        assertThat(extended.get("id").asText()).as("같은 진입").isEqualTo(entryId);
        assertThat(extended.get("basisRevision").asInt()).isEqualTo(2);
        assertThat(extended.get("basisConversationIds").toString()).contains(Long.toString(added)).contains(Long.toString(basis.get(0)));
        assertThat(db.queryForMap("SELECT entered_at, wait_until, send_basis_at, send_expires_at, experiment_group FROM crm_recovery_entries WHERE id = ?",
                Long.parseLong(entryId))).as("진입·배정·기한은 그대로").isEqualTo(fixed);
        assertThat(db.queryForObject("SELECT first_confirmed_at FROM crm_recovery_entries WHERE id = ?", Timestamp.class, Long.parseLong(entryId)))
                .as("최초 확인 시각 유지").isEqualTo(firstConfirmedAt);
        assertThat(db.queryForList("SELECT revision || ':' || reason FROM crm_recovery_basis_revisions WHERE entry_id = ? ORDER BY revision", String.class,
                Long.parseLong(entryId))).containsExactly("1:ENTRY_CREATED", "2:NEW_EVIDENCE");
        assertThat(evaluate(manager, c).get("entry").get("basisRevision").asInt()).as("다시 평가해도 판 그대로").isEqualTo(2);

        assertThat(customer.post("/api/customer/recoveries/" + entryId + "/confirmation", Map.of("basisRevision", 2, "answer", "RESOLVED", "idempotencyKey", "rev1-again"),
                "X-Customer-Token", first[1]).status()).as("쓴 토큰은 다시 못 씀").isEqualTo(410);

        HttpProbe.Reply requested = post(manager, "/api/console/crm/recovery-entries/" + entryId + "/confirmation-requests", Map.of());
        assertThat(requested.status()).as(requested.body()).isEqualTo(200);
        assertThat(requested.body()).doesNotContain("token");
        assertThat(post(manager, "/api/console/crm/recovery-entries/" + entryId + "/confirmation-requests", Map.of()).status()).as("같은 판 한 번").isEqualTo(409);
        assertThat(db.queryForList("SELECT step || ':' || attempts FROM crm_message_attempts WHERE entry_id = ? ORDER BY step", String.class, Long.parseLong(entryId)))
                .as("첫 메시지는 다시 보내지 않고 추가 확인 메시지 하나").containsExactly("1:1", "2:1");

        String[] second = link(entryId, 2);
        JsonNode view = customer.get("/api/customer/recoveries/" + entryId, "X-Customer-Token", second[1]).json();
        assertThat(view.get("basisRevision").asInt()).isEqualTo(2);
        assertThat(view.get("conversationCount").asInt()).isEqualTo(3);
        assertThat(view.get("alreadyConfirmedCount").asInt()).as("앞서 확인한 상담은 기저 상태").isEqualTo(2);
        assertThat(view.get("currentFullyConfirmed").asBoolean()).isFalse();
        HttpProbe.Reply secondConfirm = customer.post("/api/customer/recoveries/" + entryId + "/confirmation",
                Map.of("basisRevision", 2, "answer", "RESOLVED", "idempotencyKey", "rev2"), "X-Customer-Token", second[1]);
        assertThat(secondConfirm.status()).as(secondConfirm.body()).isEqualTo(200);
        assertThat(secondConfirm.json().get("currentFullyConfirmed").asBoolean()).isTrue();
        assertThat(db.queryForObject("SELECT first_confirmed_at FROM crm_recovery_entries WHERE id = ?", Timestamp.class, Long.parseLong(entryId)))
                .as("추가 확인이 관측 시작·최초 확인을 바꾸지 않음").isEqualTo(firstConfirmedAt);
        assertThat(db.queryForList("SELECT basis_revision FROM recovery_confirmation_events WHERE entry_id = ? ORDER BY id", Integer.class, Long.parseLong(entryId)))
                .containsExactly(1, 2);
    }

    String[] link(String entryId, int step) {
        String body = db.queryForObject("SELECT rendered_preview FROM crm_message_attempts WHERE entry_id = ? AND step = ?", String.class,
                Long.parseLong(entryId), step);
        Matcher matcher = LINK.matcher(body);
        assertThat(matcher.find()).as(body).isTrue();
        return new String[]{matcher.group(1), matcher.group(2)};
    }

    @Test
    void aNotReadyAddedBasisHoldsTheTreatmentMessageAndExpiresIntoTheCommonCheckTask() {
        Session manager = as(MANAGER);
        long c;
        JsonNode entry;
        do {
            c = customer(orgA);
            consent(c);
            db.update("INSERT INTO crm_fake_channel_outcomes(organization_id, customer_id, outcome) VALUES (?, ?, 'FAILED')", orgA, c);
            confirmedReinquiry(manager, c, 12);
            confirmedReinquiry(manager, c, 9);
            entry = evaluate(manager, c).get("entry");
        } while (!"TREATMENT".equals(entry.get("experimentGroup").asText()));
        long id = entry.get("id").asLong();
        assertThat(entry.get("messageStatus").asText()).as("FAKE 실패는 기한 안에서 같은 키로 다시").isEqualTo("FAILED");

        // 처리 준비가 안 된(FAILED 종료) 상담이 근거로 더해짐 → 보내지 않고 기다림
        Instant closed = now().minus(Duration.ofDays(2));
        long notReady = conversation(orgA, c, "CLOSED", "FAILED", closed.minus(Duration.ofHours(3)), closed, null);
        long followUp = conversation(orgA, c, "IN_PROGRESS", null, closed.plus(Duration.ofHours(2)), null, null);
        assertThat(reinquiry(manager, notReady, followUp).status()).isEqualTo(201);
        db.update("UPDATE crm_fake_channel_outcomes SET outcome = 'ACCEPTED' WHERE organization_id = ? AND customer_id = ?", orgA, c);
        JsonNode held = evaluate(manager, c).get("entry");
        assertThat(held.get("basisRevision").asInt()).isEqualTo(2);
        assertThat(held.get("messageStatus").asText()).as("현재 판 전체가 준비 전이면 보내지 않음").isNotEqualTo("ACCEPTED");
        assertThat(db.queryForObject("SELECT attempts FROM crm_message_attempts WHERE entry_id = ? AND step = 1", Integer.class, id)).isEqualTo(1);

        db.update("UPDATE crm_recovery_entries SET send_expires_at = ? WHERE id = ?", Timestamp.from(now().minusSeconds(60)), id);
        db.update("UPDATE crm_message_attempts SET expires_at = ? WHERE entry_id = ?", Timestamp.from(now().minusSeconds(60)), id);
        JsonNode expired = evaluate(manager, c);
        assertThat(expired.get("entry").get("messageStatus").asText()).isEqualTo("EXPIRED");
        assertThat(db.queryForObject("SELECT reason FROM crm_message_attempts WHERE entry_id = ? AND step = 1", String.class, id)).isEqualTo("BASIS_NOT_READY");
        assertThat(db.queryForObject("SELECT reason_code FROM crm_tasks WHERE entry_id = ? AND kind = 'RECOVERY_CHECK'", String.class, id)).isEqualTo("MESSAGE_EXPIRED");
    }

    /** 가 조건 근거 2건이 있는 고객(점수 2). 근거 상담은 해결 상태라 바로 처리 준비. */
    long readyRiskyCustomer(boolean consented, boolean caution) {
        long c = customer(orgA);
        if (consented) consent(c);
        if (caution) db.update("UPDATE customers SET automation_excluded = TRUE WHERE id = ?", c);
        for (int i = 0; i < 2; i++) {
            long conv = conversation(orgA, c, "RESOLVED", null, now().minus(Duration.ofDays(5)), null, null);
            db.update("""
                    INSERT INTO crm_risk_evidence_events(organization_id, customer_id, conversation_id, condition, action, source_ref, experienced_at)
                    VALUES (?, ?, ?, 'CUSTOMER_UNRESOLVED', 'ASSERT', ?, ?)""", orgA, c, conv, "fixture:" + conv, Timestamp.from(now().minus(Duration.ofDays(4))));
        }
        return c;
    }

    @Test
    void bothGroupsGetTheSameRequiredCheckTaskWhenConsentIsMissingOrTheCustomerIsFlaggedAndOnlyTheMessageDiffers() {
        Session manager = as(MANAGER);
        for (String condition : new String[]{"NO_CONSENT", "CAUTION", "OK"}) {
            Map<String, JsonNode> byGroup = new java.util.HashMap<>();
            while (byGroup.size() < 2) {
                long c = readyRiskyCustomer(!"NO_CONSENT".equals(condition), "CAUTION".equals(condition));
                JsonNode result = evaluate(manager, c);
                byGroup.putIfAbsent(result.get("entry").get("experimentGroup").asText(), result);
            }
            JsonNode treatment = byGroup.get("TREATMENT");
            JsonNode control = byGroup.get("CONTROL");
            System.out.println("[S1-C03 " + condition + "] treatment=" + treatment.get("entry").get("messageStatus") + " control="
                    + control.get("entry").get("controlGateStatus") + "/" + control.get("entry").get("controlGateReason"));
            if ("OK".equals(condition)) {
                assertThat(treatment.get("entry").get("messageStatus").asText()).isEqualTo("ACCEPTED");
                assertThat(control.get("entry").get("controlGateStatus").asText()).isEqualTo("PASSED");
                assertThat(treatment.get("createdTaskIds")).isEmpty();
                assertThat(control.get("createdTaskIds")).as("메시지가 없다는 이유로 대조군에 작업을 만들지 않음").isEmpty();
            } else {
                assertThat(treatment.get("entry").get("messageStatus").asText()).isEqualTo("SKIPPED");
                assertThat(control.get("entry").get("controlGateStatus").asText()).isEqualTo("SKIPPED");
                assertThat(control.get("entry").get("controlGateReason").asText())
                        .isEqualTo("NO_CONSENT".equals(condition) ? "CONSENT_NOT_GRANTED" : "CAUTION_FLAG");
                for (JsonNode group : List.of(treatment, control)) {
                    assertThat(group.get("createdTaskIds")).as("양 군 같은 확인 작업 1개").hasSize(1);
                    assertThat(db.queryForObject("SELECT reason_code FROM crm_tasks WHERE id = ?", String.class,
                            group.get("createdTaskIds").get(0).asLong())).isEqualTo("MESSAGE_SKIPPED");
                }
                assertThat(evaluate(manager, Long.parseLong(control.get("customerId").asText())).get("createdTaskIds")).as("판정은 한 번").isEmpty();
            }
            assertThat(db.queryForObject("SELECT count(*) FROM crm_message_attempts WHERE entry_id = ?", Integer.class,
                    control.get("entry").get("id").asLong())).as("대조군 메시지 0").isZero();
        }
    }

    @Test
    void aRiskEpisodeLongerThanAYearKeepsItsEntryWhenTheDayMovesOn() {
        Session manager = as(MANAGER);
        long c = customer(orgA);
        LocalDate today = LocalDate.ofInstant(now(), SEOUL);
        // 40일마다 해결 못 한 종료 상담 → 90일 창마다 2건 이상 → 440일 동안 이어진 위험 구간
        for (int days = 440; days >= 0; days -= 40) {
            Instant closed = today.minusDays(days).atTime(9, 0).atZone(SEOUL).toInstant();
            conversation(orgA, c, "CLOSED", "FAILED", closed.minus(Duration.ofHours(1)), closed, null);
        }
        JsonNode first = evaluate(manager, c);
        System.out.println("[S1-C06] first=" + first.get("episodeStart") + " entry=" + first.get("entry").get("id"));
        assertThat(first.get("score").asInt()).isGreaterThanOrEqualTo(2);
        String entryId = first.get("entry").get("id").asText();
        String group = first.get("entry").get("experimentGroup").asText();

        for (int day = 1; day <= 3; day++) { // 하루가 지난 것처럼 이 고객의 모든 시각을 하루 앞당긴다
            db.update("""
                    UPDATE conversation_status_history SET created_at = created_at - interval '1 day'
                    WHERE conversation_id IN (SELECT id FROM conversations WHERE customer_id = ?)""", c);
            db.update("""
                    UPDATE crm_recovery_entries SET episode_start = episode_start - 1, entered_at = entered_at - interval '1 day',
                        wait_until = wait_until - interval '1 day' WHERE customer_id = ?""", c);
            JsonNode next = evaluate(manager, c);
            System.out.println("[S1-C06] day+" + day + " episodeStart=" + next.get("episodeStart") + " entryCreated=" + next.get("entryCreated"));
            assertThat(next.get("entryCreated").asBoolean()).as("같은 구간 재진입 없음").isFalse();
            assertThat(next.get("entry").get("id").asText()).isEqualTo(entryId);
            assertThat(next.get("entry").get("experimentGroup").asText()).as("배정 불변").isEqualTo(group);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM crm_recovery_entries WHERE customer_id = ?", Integer.class, c)).isEqualTo(1);
    }
}
