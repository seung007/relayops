package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 직원 로그인(세션) 환경의 상담 → 고객 의견 → 반복 문제 → 개선 과제 → 결과 보고 종단(설계서 3부 1장, 부록 B-8 "CRM 합성 통합 검증 설정").
 * 합성 자료 준비(시험이 SQL로 넣는 고객·주문·고객 문의 글)와 직원 업무(답장·종료·의견 모으기·분석·탐지·확정·제안·요청·승인·과제·결과·보고)를 나눈다.
 * 직원 업무는 모두 세션 주소로만 한다(옛 신원 머리글 없음). 의견 분석은 합성 설정의 로컬 Python 규칙 기준선(유료 모델 호출 없음)을 실제로 부른다.
 * 로컬에서 이미 띄운 Python을 쓰려면 RELAYOPS_TEST_AI_URL(loopback)을, 없으면 이 시험이 apps/ai를 uvicorn으로 띄운다(CI).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"relayops.crm.synthetic.acknowledged=true",
        "relayops.crm.policy-index.initial-delay=PT1H"})
@ActiveProfiles({F0Profile.NAME, "crm", "crm-synthetic"})
@Testcontainers
class VocSessionPipelineTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String TOKEN = "local-synthetic-service-token-0002";
    static final String API = "/api/console/crm";
    static Process python;
    static String pythonUrl;

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        String given = System.getenv("RELAYOPS_TEST_AI_URL");
        if (given != null && !given.isBlank()) {
            pythonUrl = given;
        } else {
            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            ProcessBuilder builder = new ProcessBuilder("uv", "run", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port))
                    .directory(new File("../ai")).redirectErrorStream(true).redirectOutput(Files.createTempFile("python", ".log").toFile());
            builder.environment().put("RELAYOPS_AI_INTERNAL_CREDENTIALS", TOKEN + "=*");
            builder.environment().put("AI_PROVIDER", "local");
            builder.environment().put("RELAYOPS_POLICY_INDEX_PATH", Files.createTempDirectory("policy-index").resolve("index.db").toString());
            python = builder.start();
            pythonUrl = "http://127.0.0.1:" + port;
        }
        long deadline = System.currentTimeMillis() + 90_000;
        while (!healthy()) {
            if (System.currentTimeMillis() > deadline || (python != null && !python.isAlive())) throw new IllegalStateException("local python did not start");
            Thread.sleep(300);
        }
        registry.add("relayops.ai.base-url", () -> pythonUrl);
        registry.add("relayops.ai.service-token", () -> TOKEN);
    }

    static boolean healthy() {
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(pythonUrl + "/health").toURL().openConnection();
            connection.setConnectTimeout(500);
            return connection.getResponseCode() == 200;
        } catch (IOException e) {
            return false;
        }
    }

    @AfterAll
    static void stop() {
        if (python != null) python.destroy();
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;

    record Session(HttpProbe http, String token) {
        HttpProbe.Reply post(String path, Object body) {
            return http.post(path, body, CSRF_HEADER, token);
        }

        HttpProbe.Reply get(String path) {
            return http.get(path);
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

    /** 합성 자료 준비: 고객 한 명과 그 고객이 남긴 진행 중 문의(고객 글 1개). 직원 처리는 하지 않는다. */
    long syntheticInquiry(int n, String text, Instant at) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "voc-e2e-" + n + "-" + System.nanoTime());
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 20000, ?)",
                orgA, customer, "VOC-" + n + "-" + System.nanoTime(), Timestamp.from(at.minus(Duration.ofDays(7))));
        long conversation = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, created_at) VALUES (?, ?, '배송 문의', ?) RETURNING id""",
                Long.class, orgA, customer, Timestamp.from(at));
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body, created_at) VALUES (?, ?, 'CUSTOMER', 'HUMAN', ?, ?)",
                orgA, conversation, text, Timestamp.from(at));
        return conversation;
    }

    void orderAt(Instant when) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, orgA, "voc-o-" + System.nanoTime());
        db.update("INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 1000, ?)",
                orgA, customer, "VOCO-" + System.nanoTime(), Timestamp.from(when));
    }

    @Test
    void closedConversationsBecomeOpinionsThenAnIssueThenAnApprovedTaskWithAReportedOutcome() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        Instant now = Instant.now();
        String[] texts = {"주문한 지 일주일인데 배송이 너무 늦어요.", "배송이 아직 안 왔어요. 너무 늦네요.", "결제한 지 오래됐는데 배송이 늦어요.",
                "배송이 늦게 와서 실망했어요.", "언제 도착하나요? 배송이 너무 늦어요.", "아직도 배송이 안 와요. 늦어도 너무 늦어요."};
        // ── 합성 자료 준비(직원 업무 아님) ──
        List<Long> conversations = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) conversations.add(syntheticInquiry(i, texts[i], now.minus(Duration.ofDays(6 - i))));

        // ── 직원 업무: 팀장이 답하고 해결·종료(세션 주소) ──
        Session manager = as(MANAGER);
        for (long id : conversations) {
            assertThat(manager.post(API + "/conversations/" + id + "/messages", Map.of("body", "배송 상황을 확인해 안내드렸어요.", "internal", false)).status()).isEqualTo(200);
            assertThat(manager.post(API + "/conversations/" + id + "/status", Map.of("status", "RESOLVED", "reason", "배송 일정 안내")).status()).isEqualTo(200);
            HttpProbe.Reply closed = manager.post(API + "/conversations/" + id + "/status", Map.of("status", "CLOSED", "reason", "확인 후 종료",
                    "resolutionOutcome", "CONFIRMED_RESOLVED"));
            assertThat(closed.status()).as(closed.body()).isEqualTo(200);
        }

        // 의견 모으기·분석은 팀장만(세션 주소), 기획·상담 담당자·대표는 거절
        assertThat(manager.get("/api/console/me").json().get("capabilities").toString()).contains("VOC_COLLECT", "VOC_EXTRACT");
        assertThat(as(PLANNER).post(API + "/voc/collections", Map.of()).status()).isEqualTo(403);
        assertThat(as(AGENT).post(API + "/voc/extractions", Map.of()).status()).isEqualTo(403);
        assertThat(as(OWNER).post(API + "/voc/collections", Map.of()).status()).isEqualTo(403);
        // 옛 신원 머리글 주소는 여전히 닫혀 있음
        assertThat(manager.post("/api/console/voc/collections", Map.of()).status()).isIn(403, 404);

        HttpProbe.Reply collected = manager.post(API + "/voc/collections", Map.of("limit", 200));
        assertThat(collected.status()).as(collected.body()).isEqualTo(200);
        assertThat(collected.json().get("created").asInt()).as("종료 상담 6건 → 원천 6건").isGreaterThanOrEqualTo(texts.length);
        assertThat(manager.post(API + "/voc/collections", Map.of()).json().get("created").asInt()).as("다시 모아도 중복 없음").isZero();

        int succeeded = 0;
        for (int round = 0; round < 3; round++) {
            JsonNode extracted = manager.post(API + "/voc/extractions", Map.of("limit", 10)).json();
            succeeded += extracted.get("succeeded").asInt() + extracted.get("partial").asInt();
            assertThat(extracted.get("failed").asInt()).as(extracted.toString()).isZero();
        }
        assertThat(succeeded).as("로컬 규칙 기준선으로 원천마다 분석 성공").isGreaterThanOrEqualTo(texts.length);
        assertThat(db.queryForList("SELECT DISTINCT provider FROM voc_extraction_runs WHERE organization_id = ?", String.class, orgA))
                .as("유료 모델 호출 없음").containsOnly("local-baseline");

        JsonNode opinions = manager.get(API + "/voc/observations?polarity=NEGATIVE&size=50").json();
        long delays = 0;
        for (JsonNode o : opinions.get("items")) if ("DELAY".equals(o.path("current").path("attribute").asText())) delays++;
        // 규칙 기준선이 문장마다 같은 분류를 낸다고 가정하지 않는다. 반복 문제 조건(원천 5건·고객 3명)을 넘는지만 본다
        assertThat(delays).as("배송 지연 부정 의견이 반복 문제 조건 이상").isGreaterThanOrEqualTo(5);
        assertThat(as(PLANNER).get(API + "/voc/observations?polarity=NEGATIVE").status()).as("기획 담당자는 가린 의견 보기").isEqualTo(200);

        // 반복 문제 탐지(팀장) → 후보 → 확정
        HttpProbe.Reply detection = manager.post(API + "/issue-detections", Map.of("asOf", now.toString(), "preview", false));
        assertThat(detection.status()).as(detection.body()).isEqualTo(200);
        JsonNode candidates = manager.get(API + "/issues?status=CANDIDATE").json().get("items");
        JsonNode issue = null;
        for (JsonNode i : candidates) if ("DELIVERY".equals(i.path("subjectType").asText()) && "DELAY".equals(i.path("attribute").asText())) issue = i;
        assertThat(issue).as("배송 지연 반복 문제 후보: " + candidates).isNotNull();
        String issueId = issue.has("issueId") ? issue.get("issueId").asText() : issue.get("id").asText();
        HttpProbe.Reply confirmed = manager.post(API + "/issues/" + issueId + "/decision", Map.of("decision", "CONFIRMED", "decidedAsOf", now.toString()));
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);

        // 제안(기획 담당자 작성) → 승인 요청(기획 담당자) → 결정(대표, 요청자가 아닌 적법한 승인자)
        Session planner = as(PLANNER);
        HttpProbe.Reply proposal = planner.post(API + "/issues/" + issueId + "/proposals", Map.of(
                "problem", "배송 지연 문의가 반복됨", "scope", "택배 출고 단계", "rootCauseHypothesis", "출고 마감 이후 주문이 다음 날로 밀림",
                "proposedAction", "출고 마감 시각 안내를 주문 화면에 표시", "businessImpactHypothesis", "지연 문의 감소",
                "ltvDrivers", List.of("RETENTION"), "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS"));
        assertThat(proposal.status()).as(proposal.body()).isIn(200, 201);
        String proposalId = proposal.json().has("proposalId") ? proposal.json().get("proposalId").asText() : proposal.json().get("id").asText();
        assertThat(planner.post(API + "/proposals/" + proposalId + "/approval-requests", Map.of()).status()).isEqualTo(200);
        Instant asOf = now.minus(Duration.ofDays(130));
        Map<String, Object> approve = Map.of("decision", "APPROVED", "reason", "반복 지연 개선", "ownerId", userId(db, PLANNER), "primaryTarget", "SERVICE_PROCESS",
                "secondaryTargets", List.of(), "metricCode", "ISSUE_SOURCES_PER_1000_ORDERS", "periodDays", 28,
                "measureFrom", asOf.plus(Duration.ofDays(5)).toString(), "asOf", asOf.toString());
        HttpProbe.Reply approved = as(OWNER).post(API + "/proposals/" + proposalId + "/decision", approve);
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        long action = db.queryForObject("SELECT id FROM improvement_actions WHERE proposal_id = ?", Long.class, Long.parseLong(proposalId));

        // 과제 진행 → 결과 기록 → 완료 → 보고서
        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "IN_PROGRESS")).status()).isEqualTo(200);
        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "MEASURING")).status()).isEqualTo(200);
        orderAt(asOf.minus(Duration.ofDays(10)));
        orderAt(asOf.plus(Duration.ofDays(10)));
        HttpProbe.Reply outcome = planner.post(API + "/improvement-actions/" + action + "/outcome",
                Map.of("asOf", now.toString(), "externalFactors", "합성 데이터", "limitations", "전후 비교만"));
        assertThat(outcome.status()).as(outcome.body()).isEqualTo(200);
        assertThat(planner.post(API + "/improvement-actions/" + action + "/status", Map.of("status", "COMPLETED")).status()).isEqualTo(200);
        JsonNode report = as(OWNER).get(API + "/proposals/" + proposalId + "/report").json();
        assertThat(report.get("proposalId").asText()).isEqualTo(proposalId);
        assertThat(report.get("syntheticData").asBoolean()).isTrue();

        // 계보: 결과 → 과제 → 제안 → 반복 문제 → 의견 근거 → 종료 상담
        JsonNode lineage = as(OWNER).get(API + "/lineage?from=ISSUE&id=" + issueId).json();
        assertThat(lineage.toString()).as("계보에 의견 근거가 있음").contains("\"outcomes\"");
        assertThat(lineage.get("outcomes")).hasSize(1);
        String ids = conversations.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("0");
        long evidenceFromConversations = db.queryForObject("""
                SELECT count(DISTINCT s.conversation_id) FROM issue_observation_links l JOIN voc_observations o ON o.id = l.observation_id
                JOIN voc_sources s ON s.id = o.source_id WHERE l.issue_id = ? AND s.conversation_id IN (""" + ids + ")", Long.class, Long.parseLong(issueId));
        assertThat(evidenceFromConversations).as("반복 문제 근거가 직원이 종료한 상담에서 나옴").isGreaterThanOrEqualTo(5);
    }
}
