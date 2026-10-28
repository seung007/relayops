package com.relayops.security;

import org.junit.jupiter.api.AfterEach;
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
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 개선 제안 승인 계약(설계서 3부 1장 "자기 요청을 자기가 승인 불가(모든 역할)", 매핑 행 "제안 작성: 팀장·기획 담당자 / 승인 요청: 기획 담당자 /
 * 제안 승인: 대표·팀장, 설정이 켜진 기획 담당자"). 작성자·승인 요청자·승인자를 나눠 금지 조합은 서버가 거절하고 다른 적법한 승인자는 승인한다.
 * "승인 요청 없이 바로 결정"은 기존 계약이 허용한 전이(결정하는 팀장은 요청하지 않음)이고, 요청자 기록을 덮어써 자기 요청 승인 금지를 피하는 것은 막는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class ImprovementApprovalContractTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String API = "/api/console/crm";
    static final String PLANNER2 = "f0-planner2@f0.relayops.test";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        // 합성 자료 준비: 같은 회사의 두 번째 기획 담당자(같은 시험 비밀번호)
        db.update("""
                INSERT INTO users(display_name, email_normalized, password_hash, enabled, credentials_changed_at)
                SELECT 'F0 기획 담당자 2', ?, password_hash, TRUE, now() FROM users WHERE email_normalized = ? ON CONFLICT DO NOTHING""", PLANNER2, PLANNER);
        db.update("""
                INSERT INTO organization_members(organization_id, user_id, role) SELECT ?, id, 'PLANNER' FROM users WHERE email_normalized = ?
                ON CONFLICT DO NOTHING""", orgA, PLANNER2);
    }

    @AfterEach
    void plannerApprovalOff() {
        db.update("UPDATE organization_settings SET planner_can_approve_improvements = FALSE WHERE organization_id = ?", orgA);
    }

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }
    }

    Session as(String email) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) {
            assertThat(select(http, token, Long.toString(orgA)).status()).isEqualTo(200);
            token = csrf(http);
        }
        return new Session(http, token);
    }

    /** 합성 자료 준비: 근거(직원이 연결한 문의) 하나가 있는 확정 반복 문제. 연결·확정은 팀장 세션으로. */
    long confirmedIssue(Session manager) {
        long run = db.queryForObject("""
                INSERT INTO issue_detection_runs(organization_id, as_of, cutoff, requested_by, rule_settings, result) VALUES (?, now(), now(), ?, '{}', '{}') RETURNING id""",
                Long.class, orgA, userId(db, MANAGER));
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "apc-" + System.nanoTime());
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "APC-" + System.nanoTime());
        // 열린 반복 문제는 (회사, 대상, 속성, 상품)마다 하나라 시험마다 다른 상품을 씀
        long issue = db.queryForObject("""
                INSERT INTO issues(organization_id, subject_type, attribute, title, status, rules, created_run_id, product_id)
                VALUES (?, 'PRODUCT', 'QUANTITY', '세제 남은 양 안내 혼동', 'CANDIDATE', '{RATE}', ?, ?) RETURNING id""", Long.class, orgA, run, product);
        long order = db.queryForObject("INSERT INTO orders(organization_id, customer_id, order_number, status, amount) VALUES (?, ?, ?, 'PAID', 1000) RETURNING id",
                Long.class, orgA, customer, "APC-" + System.nanoTime());
        long line = db.queryForObject("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, 'x', 1, 1000, ?) RETURNING id",
                Long.class, orgA, order, product);
        long enrollment = db.queryForObject("""
                INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id, base_purchase_date,
                    product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at)
                VALUES (?, 'CONSUMABLE_REORDER_V1', ?, ?, ?, ?, current_date - 30, 1, 30, now() - interval '3 days', now() + interval '1 day',
                    now() + interval '6 days', 'TREATMENT', now() - interval '3 days') RETURNING id""", Long.class, orgA, customer, product, order, line);
        long attempt = db.queryForObject("""
                INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status,
                    attempted_at, expires_at, purpose)
                VALUES (?, ?, ?, 1, 'FAKE_EMAIL', ?, 'CONSUMABLE_REORDER_V1', 'ACCEPTED', now() - interval '2 days', now(), 'ADVERTISING') RETURNING id""",
                Long.class, orgA, customer, enrollment, "flow:" + enrollment + ":1:FAKE_EMAIL");
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, created_at) VALUES (?, ?, '세제 아직 남았는데요', now() - interval '1 day') RETURNING id""",
                Long.class, orgA, customer);
        assertThat(manager.post("/api/console/conversations/" + conversation + "/message-link",
                Map.of("messageAttemptId", Long.toString(attempt), "reason", "1차 안내를 보고 문의")).status()).isEqualTo(200);
        assertThat(manager.post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", conversation, "reason", "같은 원인")).status()).isEqualTo(201);
        assertThat(manager.post(API + "/issues/" + issue + "/decision", Map.of("decision", "CONFIRMED", "decidedAsOf", Instant.now().toString())).status()).isEqualTo(200);
        return issue;
    }

    String propose(Session author, long issue) {
        HttpProbe.Reply proposal = author.post(API + "/issues/" + issue + "/proposals", Map.of(
                "problem", "1차 안내 뒤 남은 양 문의가 반복", "scope", "소모품 재구매 1차 안내", "rootCauseHypothesis", "주기 기준이 짧음",
                "proposedAction", "안내 문구에 남은 양 확인 문장 추가", "ltvDrivers", List.of("RETENTION"),
                "businessImpactHypothesis", "불필요한 문의 감소", "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS"));
        assertThat(proposal.status()).as(proposal.body()).isEqualTo(201);
        return proposal.json().has("proposalId") ? proposal.json().get("proposalId").asText() : proposal.json().get("id").asText();
    }

    Map<String, Object> approve() {
        Instant now = Instant.now();
        return Map.of("decision", "APPROVED", "reason", "계약 시험 승인", "ownerId", userId(db, PLANNER), "primaryTarget", "SERVICE_PROCESS",
                "secondaryTargets", List.of(), "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS", "periodDays", 28,
                "measureFrom", now.plus(Duration.ofDays(1)).toString(), "asOf", now.toString());
    }

    Map<String, Object> row(String proposalId) {
        return db.queryForMap("SELECT status, approval_requested_by, decided_by FROM improvement_proposals WHERE id = ?", Long.parseLong(proposalId));
    }

    @Test
    void theRequesterCannotApproveTheirOwnRequestEvenWhenAllowedToApprove() {
        db.update("UPDATE organization_settings SET planner_can_approve_improvements = TRUE WHERE organization_id = ?", orgA);
        Session planner = as(PLANNER);
        String proposal = propose(planner, confirmedIssue(as(MANAGER)));
        assertThat(planner.post(API + "/proposals/" + proposal + "/approval-requests", Map.of()).status()).isEqualTo(200);
        HttpProbe.Reply self = planner.post(API + "/proposals/" + proposal + "/decision", approve());
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.json().get("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        HttpProbe.Reply selfReject = planner.post(API + "/proposals/" + proposal + "/decision", Map.of("decision", "REJECTED", "reason", "내가 기각", "asOf", Instant.now().toString()));
        assertThat(selfReject.json().get("code").asText()).as("기각도 자기 요청은 결정하지 않음").isEqualTo("SELF_APPROVAL_FORBIDDEN");
        assertThat(row(proposal).get("status")).isEqualTo("DRAFT");

        // 같은 권한의 다른 사람(설정이 켜진 다른 기획 담당자)은 적법한 승인자
        HttpProbe.Reply other = as(PLANNER2).post(API + "/proposals/" + proposal + "/decision", approve());
        assertThat(other.status()).as(other.body()).isEqualTo(200);
        assertThat(row(proposal).get("decided_by")).isEqualTo(userId(db, PLANNER2));
    }

    @Test
    void aSecondRequestCannotOverwriteTheRequesterToUnlockSelfApproval() {
        db.update("UPDATE organization_settings SET planner_can_approve_improvements = TRUE WHERE organization_id = ?", orgA);
        Session planner = as(PLANNER);
        String proposal = propose(as(MANAGER), confirmedIssue(as(MANAGER)));
        assertThat(planner.post(API + "/proposals/" + proposal + "/approval-requests", Map.of()).status()).isEqualTo(200);
        HttpProbe.Reply again = as(PLANNER2).post(API + "/proposals/" + proposal + "/approval-requests", Map.of());
        assertThat(again.status()).as("다시 요청해 요청자를 바꾸지 못함").isEqualTo(409);
        assertThat(again.json().get("code").asText()).isEqualTo("APPROVAL_ALREADY_REQUESTED");
        assertThat(row(proposal).get("approval_requested_by")).as("처음 요청자 그대로").isEqualTo(userId(db, PLANNER));
        assertThat(planner.post(API + "/proposals/" + proposal + "/approval-requests", Map.of()).status()).as("같은 사람의 재요청도 409").isEqualTo(409);
        assertThat(planner.post(API + "/proposals/" + proposal + "/decision", approve()).json().get("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        HttpProbe.Reply owner = as(OWNER).post(API + "/proposals/" + proposal + "/decision", approve());
        assertThat(owner.status()).as(owner.body()).isEqualTo(200);
    }

    @Test
    void authorWhoDidNotRequestMayApproveAndDirectDecisionWithoutRequestIsTheAllowedTransition() {
        Session manager = as(MANAGER);
        // 작성자(팀장) ≠ 요청자(기획 담당자): 작성자인 팀장의 승인은 계약상 허용
        String requested = propose(manager, confirmedIssue(manager));
        assertThat(as(PLANNER).post(API + "/proposals/" + requested + "/approval-requests", Map.of()).status()).isEqualTo(200);
        HttpProbe.Reply byAuthor = manager.post(API + "/proposals/" + requested + "/decision", approve());
        assertThat(byAuthor.status()).as(byAuthor.body()).isEqualTo(200);

        // 요청 없이 바로 결정: 결정하는 팀장은 요청하지 않는 기존 규칙(허용된 전이). 요청자 기록이 비어 있음이 기록으로 남음
        String direct = propose(manager, confirmedIssue(manager));
        HttpProbe.Reply directDecision = manager.post(API + "/proposals/" + direct + "/decision", approve());
        assertThat(directDecision.status()).as(directDecision.body()).isEqualTo(200);
        Map<String, Object> decided = row(direct);
        assertThat(decided.get("approval_requested_by")).as("직접 결정은 요청 없음으로 남음").isNull();
        assertThat(decided.get("decided_by")).isEqualTo(userId(db, MANAGER));

        // 승인 요청은 기획 담당자만(팀장·대표는 요청하지 않음), 설정이 꺼진 기획 담당자는 결정하지 못함
        String another = propose(as(PLANNER), confirmedIssue(manager));
        assertThat(manager.post(API + "/proposals/" + another + "/approval-requests", Map.of()).status()).isEqualTo(403);
        assertThat(as(OWNER).post(API + "/proposals/" + another + "/approval-requests", Map.of()).status()).isEqualTo(403);
        assertThat(as(PLANNER2).post(API + "/proposals/" + another + "/decision", approve()).status()).as("기획 승인 설정 꺼짐").isEqualTo(403);
        assertThat(as(AGENT).post(API + "/proposals/" + another + "/decision", approve()).status()).isEqualTo(403);
        assertThat(as(MARKETER).post(API + "/proposals/" + another + "/decision", approve()).status()).isEqualTo(403);
    }
}
