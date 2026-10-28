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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 기존 개선 계보 연결(부록 B-8 "기존 개선 계보 연결 첫 구현", 야간 후속 지시 ③). 흐름 메시지 뒤 문의(직원 확인 연결) → 기존 반복 문제 후보의 근거 →
 * 팀장 확정 → 기획 담당자 제안·승인 요청 → 대표 승인(자기 승인 금지) → 담당 과제 → 결과 없는 완료 차단 → 결과 기록 → 완료 → 상담에서 출발한 계보.
 * 운영 관리자·상담 담당자·마케팅 담당자는 닫힘, 기획 담당자에게는 상담을 가림.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class ImprovementLineageApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String API = "/api/console/crm";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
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

    /** 기존 탐지가 만든 반복 문제 후보(합성). */
    long issueCandidate() {
        long run = db.queryForObject("""
                INSERT INTO issue_detection_runs(organization_id, as_of, cutoff, requested_by, rule_settings, result) VALUES (?, now(), now(), ?, '{}', '{}') RETURNING id""",
                Long.class, orgA, userId(db, MANAGER));
        return db.queryForObject("""
                INSERT INTO issues(organization_id, subject_type, attribute, title, status, rules, created_run_id)
                VALUES (?, 'PRODUCT', 'QUANTITY', '세제 남은 양 안내 혼동', 'CANDIDATE', '{RATE}', ?) RETURNING id""", Long.class, orgA, run);
    }

    /** 접수된 1단계 흐름 메시지 뒤에 시작한 상담(직원 연결 전). */
    long[] messageThenConversation() {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "imp-" + System.nanoTime());
        long product = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, orgA, "IMP-" + System.nanoTime());
        long order = db.queryForObject("INSERT INTO orders(organization_id, customer_id, order_number, status, amount) VALUES (?, ?, ?, 'PAID', 1000) RETURNING id",
                Long.class, orgA, customer, "IMP-" + System.nanoTime());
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
        return new long[]{attempt, conversation};
    }

    void orderAt(Instant when) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "imp-o-" + System.nanoTime());
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, ?)",
                orgA, customer, "IMPO-" + System.nanoTime(), Timestamp.from(when));
    }

    @Test
    void aLinkedInquiryTravelsFromProblemToApprovedTaskToRecordedOutcome() {
        long issue = issueCandidate();
        long[] ids = messageThenConversation();
        Session manager = as(MANAGER);
        assertThat(manager.post("/api/console/conversations/" + ids[1] + "/message-link",
                Map.of("messageAttemptId", Long.toString(ids[0]), "reason", "1차 안내를 보고 남은 양 문의")).status()).isEqualTo(200);

        long unlinked = messageThenConversation()[1];
        assertThat(manager.post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", unlinked, "reason", "x")).json().get("code").asText())
                .as("직원 확인 연결이 없는 문의").isEqualTo("INQUIRY_NOT_LINKED");
        assertThat(as(AGENT).post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", ids[1], "reason", "x")).status()).isEqualTo(403);
        assertThat(as(ADMIN).post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", ids[1], "reason", "x")).status())
                .as("운영 관리자는 별도 매핑 검토").isEqualTo(403);
        HttpProbe.Reply linked = manager.post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", ids[1], "reason", "같은 원인: 남은 양 안내"));
        assertThat(linked.status()).as(linked.body()).isEqualTo(201);
        assertThat(manager.post(API + "/issues/" + issue + "/inquiry-links", Map.of("conversationId", ids[1], "reason", "다시")).status()).isEqualTo(409);

        HttpProbe.Reply confirmed = manager.post(API + "/issues/" + issue + "/decision", Map.of("decision", "CONFIRMED", "decidedAsOf", Instant.now().toString()));
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);

        Session planner = as(PLANNER);
        HttpProbe.Reply proposal = planner.post(API + "/issues/" + issue + "/proposals", Map.of(
                "problem", "1차 안내 뒤 남은 양 문의가 반복", "scope", "소모품 재구매 1차 안내", "rootCauseHypothesis", "주기 기준이 실제 사용량보다 짧음",
                "proposedAction", "안내 문구에 남은 양 확인 문장 추가", "ltvDrivers", List.of("RETENTION"),
                "businessImpactHypothesis", "불필요한 문의 감소", "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS"));
        assertThat(proposal.status()).as(proposal.body()).isEqualTo(201);
        String proposalId = proposal.json().get("proposalId") != null ? proposal.json().get("proposalId").asText() : proposal.json().get("id").asText();
        assertThat(planner.post(API + "/proposals/" + proposalId + "/approval-requests", Map.of()).status()).isEqualTo(200);
        JsonNode listed = planner.http().get(API + "/issues/" + issue + "/proposals").json().get("items").get(0);
        assertThat(listed.get("approvalRequestedBy").asText()).as("화면이 자기 승인 금지를 서버와 같게 보이도록").isEqualTo(Long.toString(userId(db, PLANNER)));

        Instant asOf = Instant.now().minus(Duration.ofDays(130));
        Map<String, Object> approve = Map.of("decision", "APPROVED", "reason", "합성 시험 승인", "ownerId", userId(db, PLANNER), "primaryTarget", "SERVICE_PROCESS",
                "secondaryTargets", List.of(), "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS", "periodDays", 28,
                "measureFrom", asOf.plus(Duration.ofDays(5)).toString(), "asOf", asOf.toString());
        HttpProbe.Reply self = planner.post(API + "/proposals/" + proposalId + "/decision", approve);
        assertThat(self.status()).as(self.body()).isEqualTo(403);
        assertThat(self.json().get("code").asText()).as("기획 담당자(회사 설정 꺼짐)·자기 요청").isIn("SELF_APPROVAL_FORBIDDEN", "PERMISSION_DENIED");
        assertThat(as(ADMIN).post(API + "/proposals/" + proposalId + "/decision", approve).status()).isEqualTo(403);
        HttpProbe.Reply approved = as(OWNER).post(API + "/proposals/" + proposalId + "/decision", approve);
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        long action = db.queryForObject("SELECT id FROM improvement_actions WHERE proposal_id = ?", Long.class, Long.parseLong(proposalId));

        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "IN_PROGRESS")).status()).isEqualTo(200);
        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "MEASURING")).status()).isEqualTo(200);
        HttpProbe.Reply early = planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "COMPLETED"));
        assertThat(early.json().get("code").asText()).as("결과 없는 완료 차단").isEqualTo("OUTCOME_REQUIRED");

        orderAt(asOf.minus(Duration.ofDays(10)));
        orderAt(asOf.plus(Duration.ofDays(10)));
        HttpProbe.Reply outcome = planner.post(API + "/improvement-actions/" + action + "/outcome",
                Map.of("asOf", Instant.now().toString(), "externalFactors", "합성 데이터", "limitations", "전후 비교만, 합성 주문 2건"));
        assertThat(outcome.status()).as(outcome.body()).isEqualTo(200);
        assertThat(outcome.json().get("syntheticData").asBoolean()).as("합성 회사 결과는 합성 표시").isTrue();
        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "COMPLETED")).status()).isEqualTo(200);

        JsonNode report = as(OWNER).http().get(API + "/proposals/" + proposalId + "/report").json();
        assertThat(report.get("proposalId").asText()).isEqualTo(proposalId);
        assertThat(report.get("syntheticData").asBoolean()).as("합성 회사 보고서는 합성 표시").isTrue();
        assertThat(report.get("decision").get("owner").asText()).isNotBlank();
        assertThat(as(MARKETER).http().get(API + "/proposals/" + proposalId + "/report").status()).isEqualTo(403);
        assertThat(as(AGENT).http().get(API + "/proposals/" + proposalId + "/report").status()).isEqualTo(403);
        JsonNode lineage = as(OWNER).http().get(API + "/lineage?from=CONVERSATION&id=" + ids[1]).json();
        System.out.println("[P3-LINEAGE] " + lineage);
        assertThat(lineage.get("inquiries").get(0).get("conversationId").asLong()).isEqualTo(ids[1]);
        assertThat(lineage.get("inquiries").get(0).get("flowStep").asInt()).isEqualTo(1);
        assertThat(lineage.get("outcomes")).hasSize(1);
        assertThat(lineage.get("actions").get(0).get("status").asText()).isEqualTo("COMPLETED");
        JsonNode plannerInquiry = planner.http().get(API + "/lineage?from=ISSUE&id=" + issue).json().get("inquiries").get(0);
        assertThat(plannerInquiry.path("conversationId").isMissingNode() || plannerInquiry.get("conversationId").isNull())
                .as("기획 담당자에게는 상담을 가림: " + plannerInquiry).isTrue();
        assertThat(plannerInquiry.get("flowStep").asInt()).isEqualTo(1);
        assertThat(as(MARKETER).http().get(API + "/lineage?from=ISSUE&id=" + issue).status()).isEqualTo(403);
    }
}
