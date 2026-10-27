package com.relayops.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.relayops.conversation.ConversationService;
import com.relayops.conversation.ConversationSummary;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.relayops.security.F0Flows.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 상담 목록 쪽 조회(R1): size 기본 20·최대 100, 다음 쪽 표시(cursor), 큐·유형·담당 범위를 SQL에서 거는지.
 * 기준은 옛 전체 목록(ConversationService.consoleBootstrap)이다. 큐마다 쪽을 끝까지 넘긴 결과가 옛 목록과 같은 행·같은 순서(같은 순서 값은 id 큰 것 먼저)인지,
 * 첫 쪽 큐별 수가 옛 수와 같은지 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class ConversationPagingApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String LIST = "/api/console/crm/conversations";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired ConversationService service;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        db.update("DELETE FROM login_attempts");
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    HttpProbe as(String email, long org) {
        HttpProbe http = new HttpProbe(port);
        String token = signedIn(http, email);
        if (email.equals(MANAGER)) assertThat(select(http, token, Long.toString(org)).status()).isEqualTo(200);
        return http;
    }

    long customer(long org) {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '쪽 시험 고객') RETURNING id",
                Long.class, org, "paging-" + System.nanoTime());
    }

    /** 순서 값이 겹치는 행(같은 우선순위·기한·변경 시각)을 일부러 섞어 id로 가르는지 본다. */
    long conversation(long org, String status, String priority, Instant due, Instant updated, Long assignee) {
        long id = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, priority, next_response_due_at, assigned_user_id)
                VALUES (?, ?, '쪽 시험 문의', 'IN_PROGRESS', ?, ?, ?) RETURNING id""", Long.class,
                org, customer(org), priority, due == null ? null : Timestamp.from(due), assignee);
        db.update("UPDATE conversations SET updated_at = ? WHERE id = ?", Timestamp.from(updated), id);
        // 상태 전이 규칙을 따른다: 진행 → 해결 확인 → 종료
        if (!status.equals("IN_PROGRESS")) {
            db.update("UPDATE conversations SET status = 'RESOLVED', updated_at = ? WHERE id = ?", Timestamp.from(updated), id);
        }
        if (status.equals("CLOSED")) {
            db.update("UPDATE conversations SET status = 'CLOSED', resolution_outcome = 'CONFIRMED_RESOLVED', updated_at = ? WHERE id = ?", Timestamp.from(updated), id);
        }
        return id;
    }

    void message(long org, long conversation, String sender, boolean internal) {
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, is_internal, body) VALUES (?, ?, ?, 'HUMAN', ?, '쪽 시험')",
                org, conversation, sender, internal);
    }

    /** 큐마다 다른 판정이 나오도록 상태·메시지·승인·실행 실패·분석 의도를 섞은 자료 */
    void seed() {
        Instant base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        long agentId = userId(db, AGENT);
        String[] priorities = {"HIGH", "NORMAL", "LOW"};
        String[] intents = {"SHIPPING_STATUS", "POLICY_QUESTION", "ORDER_CANCELLATION", "OTHER"};
        for (int i = 0; i < 45; i++) {
            String status = i % 9 == 0 ? "RESOLVED" : "IN_PROGRESS";
            // 넷에 하나는 기한 없음, 기한은 과거(넘김)·미래가 섞이고, 셋씩 같은 기한·같은 변경 시각
            Instant due = i % 4 == 0 ? null : base.plus((i / 3) % 5 - 2, ChronoUnit.HOURS);
            Instant updated = base.minus(i / 3, ChronoUnit.MINUTES);
            long c = conversation(orgA, status, priorities[i % 3], due, updated, i % 5 == 0 ? agentId : null);
            if (i % 2 == 0) message(orgA, c, "CUSTOMER", false);
            if (i % 3 == 0) message(orgA, c, "AGENT", false);
            if (i % 7 == 0) message(orgA, c, "AGENT", true);
            if (i % 4 == 1) {
                db.update("""
                        INSERT INTO ax_analysis_runs(organization_id, conversation_id, provider_run_id, raw_payload, intent, decided_at)
                        VALUES (?, ?, ?, '{}'::jsonb, ?, ?)""", orgA, c, "paging-" + c, intents[i % 4],
                        i % 8 == 1 ? null : Timestamp.from(base));
            }
            if (i % 6 == 2) {
                db.update("INSERT INTO approvals(organization_id, conversation_id, status, required_authority, requested_at) VALUES (?, ?, 'PENDING', ?, ?)",
                        orgA, c, i % 12 == 2 ? "AGENT" : "MANAGER", Timestamp.from(base.minus(i, ChronoUnit.MINUTES)));
            }
            if (i % 10 == 3) {
                db.update("INSERT INTO task_runs(organization_id, conversation_id, status) VALUES (?, ?, 'FAILED')", orgA, c);
            }
        }
        for (int i = 0; i < 6; i++) {
            conversation(orgA, "CLOSED", "NORMAL", null, base, null);
        }
        // CS 팀장은 회사 B에서는 상담사라 자기 담당만 본다
        conversation(orgB, "IN_PROGRESS", "HIGH", base.minus(1, ChronoUnit.HOURS), base, userId(db, MANAGER));
        conversation(orgB, "IN_PROGRESS", "HIGH", base.minus(2, ChronoUnit.HOURS), base, null);
    }

    static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("conversations").forEach(c -> ids.add(c.get("id").asLong()));
        return ids;
    }

    /** 다음 쪽 표시를 따라 끝까지 넘긴다. 쪽마다 size 이하이고 마지막 쪽만 hasNext=false. */
    static List<Long> walk(HttpProbe http, String query, int size) {
        List<Long> all = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 500; guard++) {
            HttpProbe.Reply reply = http.get(LIST + "?size=" + size + query + (cursor == null ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8)));
            assertThat(reply.status()).as(reply.body()).isEqualTo(200);
            JsonNode body = reply.json();
            List<Long> page = ids(body);
            assertThat(page.size()).isLessThanOrEqualTo(size);
            assertThat(body.has("queueCounts")).as("큐별 수는 첫 쪽에만").isEqualTo(cursor == null && !body.has("unassignedOpenCount"));
            all.addAll(page);
            JsonNode paging = body.get("page");
            assertThat(paging.get("size").asInt()).isEqualTo(size);
            if (!paging.get("hasNext").asBoolean()) {
                // 응답은 빈 값을 싣지 않는다(공통 JSON 설정): 끝 쪽에는 nextCursor가 없다
                assertThat(paging.path("nextCursor").isMissingNode() || paging.path("nextCursor").isNull()).isTrue();
                return all;
            }
            assertThat(page).hasSize(size);
            cursor = paging.get("nextCursor").asText();
        }
        throw new AssertionError("끝나지 않는 쪽 넘김");
    }

    static boolean overdue(ConversationSummary s) {
        return s.responseOverdue() || s.refundOverdue();
    }

    /** 옛 목록 순서에 "같은 순서 값이면 id 큰 것 먼저"만 더한 기대 순서(옛 목록은 이미 정렬돼 있어 안정 정렬은 겹친 행만 움직인다) */
    static List<Long> expected(List<ConversationSummary> old, ConversationService.QueueKey queue) {
        boolean action = queue != ConversationService.QueueKey.ALL && queue != ConversationService.QueueKey.UNREAD
                && queue != ConversationService.QueueKey.CLOSED;
        boolean approval = queue == ConversationService.QueueKey.EXECUTION_CONFIRMATION || queue == ConversationService.QueueKey.EXCEPTION_APPROVAL;
        Comparator<ConversationSummary> order = Comparator.comparing((ConversationSummary s) -> action && !overdue(s))
                .thenComparing(s -> approval ? s.approvalRequestedAt() : null, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(s -> switch (s.priority()) { case "HIGH" -> 0; case "NORMAL" -> 1; default -> 2; })
                .thenComparing(ConversationSummary::nextResponseDueAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ConversationSummary::updatedAt, Comparator.reverseOrder())
                .thenComparing(ConversationSummary::id, Comparator.reverseOrder());
        return old.stream().sorted(order).map(ConversationSummary::id).toList();
    }

    @Test
    void everyQueueWalksToTheSameRowsAndOrderAsTheOldFullListWithCountsOnTheFirstPage() {
        seed();
        long manager = userId(db, MANAGER);
        HttpProbe http = as(MANAGER, orgA);
        for (ConversationService.InquiryType type : new ConversationService.InquiryType[]{null, ConversationService.InquiryType.SHIPPING}) {
            String typeQuery = type == null ? "" : "&type=" + type.name();
            ConversationService.ConsoleBootstrap all = service.consoleBootstrap(orgA, manager, ConversationService.QueueKey.ALL, type);
            JsonNode first = http.get(LIST + "?queue=ALL" + typeQuery).json();
            assertThat(first.get("page").get("size").asInt()).as("기본 20건").isEqualTo(20);
            Map<String, Long> counts = new java.util.LinkedHashMap<>();
            first.get("queueCounts").fields().forEachRemaining(e -> counts.put(e.getKey(), e.getValue().asLong()));
            assertThat(counts).as("첫 쪽 큐별 수 = 옛 수 %s", type).isEqualTo(all.queueCounts());
            for (ConversationService.QueueKey queue : ConversationService.QueueKey.values()) {
                List<ConversationSummary> old = service.consoleBootstrap(orgA, manager, queue, type).conversations();
                for (int size : new int[]{1, 4, 100}) {
                    List<Long> walked = walk(http, "&queue=" + queue.name() + typeQuery, size);
                    assertThat(new HashSet<>(walked)).as("중복 없음 %s %s", queue, size).hasSize(walked.size());
                    assertThat(walked).as("%s %s size=%d", queue, type, size).isEqualTo(expected(old, queue));
                }
            }
        }
        assertThat(service.consoleBootstrap(orgA, manager, ConversationService.QueueKey.ALL, null).conversations())
                .as("자료가 실제로 여러 쪽").hasSizeGreaterThan(40);
    }

    @Test
    void sizeAndCursorAreValidatedAndCannotLeaveTheSessionCompany() {
        seed();
        HttpProbe a = as(MANAGER, orgA);
        for (String bad : List.of("0", "-1", "101", "abc", "1.5", "")) {
            HttpProbe.Reply reply = a.get(LIST + "?size=" + bad);
            assertThat(reply.status()).as("size=" + bad).isEqualTo(400);
            assertThat(reply.json().get("code").asText()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(a.get(LIST + "?size=1").status()).isEqualTo(200);
        assertThat(ids(a.get(LIST + "?size=100").json())).hasSizeLessThanOrEqualTo(100);

        String next = a.get(LIST + "?size=2&queue=ALL").json().get("page").get("nextCursor").asText();
        String body = new String(Base64.getUrlDecoder().decode(next), StandardCharsets.UTF_8);
        String tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(body.replace("|ALL|", "|ALL|') OR 1=1 --").getBytes(StandardCharsets.UTF_8));
        for (String bad : List.of("%%%", "not-base64!", "AAAA", tampered, "x".repeat(300),
                Base64.getUrlEncoder().withoutPadding().encodeToString("v1|ALL||0|0|0|0|0|0|0|0".getBytes(StandardCharsets.UTF_8)))) {
            HttpProbe.Reply reply = a.get(LIST + "?size=2&cursor=" + URLEncoder.encode(bad, StandardCharsets.UTF_8));
            assertThat(reply.status()).as("cursor=" + bad).isEqualTo(400);
            assertThat(reply.json().get("code").asText()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(a.get(LIST + "?size=2&queue=CLOSED&cursor=" + next).status()).as("다른 큐에서 만든 표시").isEqualTo(400);
        assertThat(a.get(LIST + "?size=2&queue=ALL&type=POLICY&cursor=" + next).status()).as("다른 유형에서 만든 표시").isEqualTo(400);

        // 회사 B에서 받은 표시를 회사 A 세션에 써도 회사 A 행만 나온다(표시에는 회사가 없고 회사는 세션이 정함)
        HttpProbe b = as(MANAGER, orgB);
        String fromB = b.get(LIST + "?size=1&queue=ALL").json().get("page").path("nextCursor").asText("");
        if (!fromB.isEmpty()) {
            List<Long> got = ids(a.get(LIST + "?size=100&queue=ALL&cursor=" + fromB).json());
            Set<Long> foreign = new HashSet<>(db.queryForList("SELECT id FROM conversations WHERE organization_id <> ?", Long.class, orgA));
            assertThat(got).doesNotContainAnyElementsOf(foreign);
        }
        List<Long> walkedB = walk(b, "&queue=ALL", 3);
        assertThat(walkedB).isNotEmpty().containsExactlyInAnyOrderElementsOf(db.queryForList(
                "SELECT id FROM conversations WHERE organization_id = ? AND assigned_user_id = ?", Long.class, orgB, userId(db, MANAGER)));
    }

    @Test
    void agentPagesOnlyOwnConversationsAndKeepsTheUnassignedCountWithoutQueueCounts() {
        seed();
        long agentId = userId(db, AGENT);
        HttpProbe agent = as(AGENT, orgA);
        JsonNode first = agent.get(LIST + "?size=2").json();
        assertThat(first.has("queueCounts")).isFalse();
        assertThat(first.get("unassignedOpenCount").asLong()).isEqualTo(db.queryForObject(
                "SELECT count(*) FROM conversations WHERE organization_id = ? AND assigned_user_id IS NULL AND status <> 'CLOSED'", Long.class, orgA));
        List<Long> walked = walk(agent, "&queue=ALL", 2);
        assertThat(walked).containsExactlyInAnyOrderElementsOf(db.queryForList(
                "SELECT id FROM conversations WHERE organization_id = ? AND assigned_user_id = ?", Long.class, orgA, agentId));
        List<ConversationSummary> old = service.consoleBootstrap(orgA, agentId, ConversationService.QueueKey.HUMAN_RESPONSE_REQUIRED, null)
                .conversations().stream().filter(c -> c.assignedUserId() != null && c.assignedUserId() == agentId).toList();
        assertThat(walk(agent, "&queue=HUMAN_RESPONSE_REQUIRED", 1)).isEqualTo(expected(old, ConversationService.QueueKey.HUMAN_RESPONSE_REQUIRED));
        assertThat(as(MARKETER, orgA).get(LIST + "?size=2").status()).isEqualTo(403);
    }

    @Test
    void readingPagesDoesNotWrite() {
        seed();
        HttpProbe http = as(MANAGER, orgA);
        Map<String, Object> before = db.queryForMap("SELECT (SELECT count(*) FROM conversation_reads) r, (SELECT max(updated_at) FROM conversations) u");
        walk(http, "&queue=UNREAD", 5);
        assertThat(db.queryForMap("SELECT (SELECT count(*) FROM conversation_reads) r, (SELECT max(updated_at) FROM conversations) u")).isEqualTo(before);
    }
}
