package com.relayops.ddaiga;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.ApiException;
import com.relayops.ax.AiOrchestrationService;
import com.relayops.ax.AxRoutingService;
import com.relayops.ax.queue.CsAiJobs;
import com.relayops.conversation.ConversationService;
import com.relayops.conversation.ConversationStatus;
import com.relayops.conversation.ResolutionOutcome;
import com.relayops.crm.cstype.TypeSuggestions;
import com.relayops.crm.visitor.VisitorService;
import com.relayops.improvement.ImprovementService;
import com.relayops.security.F0Profile;
import com.relayops.summary.CustomerSummaryService;
import com.relayops.voc.VocService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 정의 밖 사람 전용 고객사(뛰다가 아메리카노) 연결의 통합 시험(설계서 2부 10장, ADR-063). 실제 PostgreSQL과 두 서버 약속대로 움직이는
 * 가짜 사이트 서버를 쓴다. 같은 항목 두 번, 순서, 연결 실패 뒤 재시도, 401·400·404 멈춤, 답 고침·지움·종료, 분류 한 번,
 * 자동 메시지 0건, 바깥 AI 설정에서도 글이 나가지 않음, 주소가 없으면 꺼짐. 시험 문장은 모두 지어낸 것이다.
 * 이 시험 설정은 일부러 AI 분석을 켜고(대기열 포함) Python 주소를 가짜 서버로 두며 공급자를 바깥(openai)으로 둔다.
 * 가짜 서버에 `/ai/`로 시작하는 요청이 하나라도 오면 이 고객사의 글이 AI로 나간 것이다.
 */
@SpringBootTest(properties = {
        "relayops.ddaiga.sync-secret=test-sync-secret-not-real",
        "relayops.ddaiga.interval=PT1H",
        "relayops.ddaiga.initial-delay=PT1H",
        "relayops.ddaiga.page-limit=2",
        "relayops.ddaiga.timeout=PT2S",
        "relayops.ai.enabled=true",
        "relayops.cs.ai-queue.enabled=true",
        "relayops.ai.provider=openai",
        "relayops.closure.initial-delay-ms=3600000"
})
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class DdaigaSyncIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ObjectMapper JSON = new ObjectMapper();
    static final FakeSite SITE = FakeSite.start();
    static final String MODEL = "cstype-char_tfidf_lr-20261026-3845fdcf";

    @DynamicPropertySource
    static void site(DynamicPropertyRegistry registry) {
        registry.add("relayops.ddaiga.sync-url", SITE::url);
        registry.add("relayops.ai.base-url", SITE::url);
    }

    @AfterAll
    static void stop() {
        SITE.server.stop(0);
    }

    @Autowired JdbcTemplate db;
    @Autowired DdaigaInbound inbound;
    @Autowired DdaigaOutbound outbound;
    @Autowired DdaigaSyncWorker worker;
    @Autowired DdaigaSyncLog syncLog;
    @Autowired HumanOnlyTenants tenants;
    @Autowired ConversationService conversations;
    @Autowired AiOrchestrationService orchestration;
    @Autowired AxRoutingService routing;
    @Autowired CsAiJobs aiJobs;
    @Autowired TypeSuggestions suggestions;
    @Autowired VisitorService visitors;
    @Autowired VocService voc;
    @Autowired CustomerSummaryService summaries;
    @Autowired ImprovementService improvements;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired com.relayops.conversation.ConversationRepository repository;
    @Autowired com.relayops.conversation.BusinessTimeService businessTime;
    @Autowired com.relayops.audit.AuditOutboxRepository events;

    long org;
    long manager;
    long orgA;
    long logMark;

    @BeforeEach
    void setUp() {
        org = tenants.organizationId(HumanOnlyTenants.DDAIGA).orElseThrow();
        orgA = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        manager = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-manager@f0.relayops.test'", Long.class);
        // 운영자가 배포 문서 17장 SQL로 넣는 직원 소속을 시험에서도 똑같이 넣는다
        db.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (?, ?, 'MANAGER') ON CONFLICT DO NOTHING", org, manager);
        db.update("UPDATE ddaiga_sync_state SET inbound_cursor = NULL, inbound_halted_reason = NULL, outbound_halted_reason = NULL, halted_at = NULL WHERE organization_id = ?", org);
        // 앞 시험이 남긴 보낼 항목은 표에 올린 뒤 멈춰 둔다(시험끼리 섞이지 않게)
        outbound.enroll(org);
        db.update("UPDATE ddaiga_outbound_replies SET stopped_reason = 'TEST_RESET' WHERE stopped_reason IS NULL");
        db.update("UPDATE ddaiga_outbound_labels SET stopped_reason = 'TEST_RESET' WHERE stopped_reason IS NULL AND sent_at IS NULL");
        logMark = db.queryForObject("SELECT coalesce(max(id), 0) FROM ddaiga_sync_log", Long.class);
        SITE.reset();
    }

    // ── 가져오기 ─────────────────────────────────────────────────────

    @Test
    void sameItemTwiceIsOneRowAndOrderIsKept() {
        UUID inquiry = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "러닝화 사이즈 문의", "평소 260을 신는데 이 모델도 260이면 될까요?"));
        UUID followRef = SITE.publish(item("message", inquiry, null, "발볼이 넓은 편이라 한 번 더 여쭤요."));
        SITE.publish(item("inquiry", other, null, "주말 러닝 모임은 어디서 모이나요?"));
        // 같은 항목이 한 묶음 안에서 다시 와도 한 건
        SITE.republish(followRef);

        DdaigaInbound.Result first = inbound.runOnce();
        assertThat(first.code()).isEqualTo("OK");
        assertThat(first.stored()).isEqualTo(3);
        assertThat(first.duplicates()).isEqualTo(1);
        assertThat(first.pages()).isGreaterThanOrEqualTo(2); // 한 묶음 2건, 끝까지 이어 받음

        long conversation = conversationOf(inquiry);
        assertThat(db.queryForMap("SELECT automation_mode, auto_reply_blocked, subject FROM conversations WHERE id = ?", conversation))
                .containsEntry("automation_mode", "HUMAN_ONLY").containsEntry("auto_reply_blocked", true).containsEntry("subject", "러닝화 사이즈 문의");
        assertThat(db.queryForObject("SELECT subject FROM conversations WHERE id = ?", String.class, conversationOf(other)))
                .isEqualTo(DdaigaInbound.DEFAULT_SUBJECT);
        assertThat(db.queryForList("SELECT body FROM messages WHERE conversation_id = ? ORDER BY id", String.class, conversation))
                .containsExactly("평소 260을 신는데 이 모델도 260이면 될까요?", "발볼이 넓은 편이라 한 번 더 여쭤요.");
        assertThat(db.queryForObject("SELECT inbound_cursor FROM ddaiga_sync_state WHERE organization_id = ?", String.class, org)).isEqualTo(FakeSite.cursor(4));

        // 커서를 처음으로 되돌려 같은 항목을 모두 다시 받아도 새 행이 생기지 않는다
        int messages = countMessages();
        db.update("UPDATE ddaiga_sync_state SET inbound_cursor = NULL WHERE organization_id = ?", org);
        DdaigaInbound.Result again = inbound.runOnce();
        assertThat(again.stored()).isZero();
        assertThat(again.duplicates()).isEqualTo(4);
        assertThat(countMessages()).isEqualTo(messages);
        assertThat(db.queryForObject("SELECT count(*) FROM ddaiga_inbound_items WHERE inquiry_ref IN (?, ?)", Integer.class, inquiry, other)).isEqualTo(3);
        // 연결 이력에는 글 내용이 없다(열 자체가 없음) — 번호·건수·결과만
        assertThat(db.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name = 'ddaiga_sync_log'", String.class))
                .containsExactlyInAnyOrder("id", "organization_id", "direction", "item_count", "result_code", "http_status", "elapsed_ms", "created_at");
        assertThat(logCodes("INBOUND")).contains("OK", "OK_EMPTY");
    }

    @Test
    void connectionFailureAndServerErrorRetryWithoutLosingItems() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "배송 문의", "어제 주문한 양말이 언제 도착할까요?"));

        // 연결 자체가 안 됨(닫힌 포트)
        DdaigaInbound refused = new DdaigaInbound(db, transaction, JSON, new DdaigaSiteClient("http://127.0.0.1:1", "x", java.time.Duration.ofSeconds(2)),
                syncLog, tenants, repository, businessTime, events, 20, 5);
        assertThat(refused.runOnce().code()).isEqualTo("RETRY_TRANSPORT");
        // 시간 초과
        SITE.dropConnections.set(1);
        assertThat(inbound.runOnce().code()).isEqualTo("RETRY_TRANSPORT");
        SITE.forced.add(503);
        assertThat(inbound.runOnce().code()).isEqualTo("RETRY_HTTP_503");
        assertThat(db.queryForObject("SELECT inbound_cursor FROM ddaiga_sync_state WHERE organization_id = ?", String.class, org)).isNull();
        assertThat(syncLog.inboundHalted(org)).isNull();

        assertThat(inbound.runOnce().stored()).isEqualTo(1);
        conversationOf(inquiry);
        assertThat(logCodes("INBOUND")).containsSubsequence("RETRY_TRANSPORT", "RETRY_TRANSPORT", "RETRY_HTTP_503", "OK");
    }

    @Test
    void fetchStopsOn400And404And401AndBadShape() {
        SITE.publish(item("inquiry", UUID.randomUUID(), null, "환불 규정이 궁금해요."));

        SITE.forced.add(400);
        assertThat(inbound.runOnce().code()).isEqualTo("HALT_HTTP_400");
        int fetches = SITE.fetches.get();
        assertThat(inbound.runOnce().code()).isEqualTo("HALTED_HTTP_400");
        assertThat(SITE.fetches.get()).isEqualTo(fetches); // 멈춘 뒤에는 부르지 않는다

        unhalt();
        SITE.forced.add(404);
        assertThat(inbound.runOnce().code()).isEqualTo("HALT_HTTP_404");

        unhalt();
        SITE.forced.add(401);
        assertThat(inbound.runOnce().code()).isEqualTo("HALT_HTTP_401");
        assertThat(syncLog.outboundHalted(org)).isEqualTo("AUTH_401"); // 401은 두 방향 모두
        assertThat(outbound.runOnce().code()).isEqualTo("HALTED_AUTH_401");

        unhalt();
        SITE.rawNext = "{\"items\":[{\"ref\":\"not-a-uuid\",\"kind\":\"inquiry\",\"inquiryRef\":\"" + UUID.randomUUID()
                + "\",\"body\":\"지어낸 글\",\"createdAt\":\"2026-12-26T00:00:00Z\"}],\"nextCursor\":\"" + FakeSite.cursor(9) + "\"}";
        int before = countMessages();
        assertThat(inbound.runOnce().code()).isEqualTo("HALT_INVALID_RESPONSE");
        assertThat(countMessages()).isEqualTo(before);
        assertThat(db.queryForObject("SELECT inbound_cursor FROM ddaiga_sync_state WHERE organization_id = ?", String.class, org)).isNull();

        // 비밀값은 머리글로만 가고 응답 이력·로그에 남지 않는다
        assertThat(SITE.lastAuthorization).isEqualTo("Bearer test-sync-secret-not-real");
    }

    @Test
    void followUpOnClosedConversationOpensRelatedOneAndUnknownInquiryIsKeptAsOrphan() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "교환 문의", "색상을 바꾸고 싶어요."));
        inbound.runOnce();
        long first = conversationOf(inquiry);
        long reply = agentReply(first, "네, 교환 접수해 드릴게요.");
        conversations.transition(org, manager, first, ConversationStatus.RESOLVED, "답변 완료", null, null, null);
        conversations.transition(org, manager, first, ConversationStatus.CLOSED, "종료", null, null, ResolutionOutcome.CONFIRMED_RESOLVED);

        SITE.publish(item("message", inquiry, null, "하나 더 여쭤봐도 될까요?"));
        SITE.publish(item("message", UUID.randomUUID(), null, "모르는 문의에 이어 쓴 글"));
        DdaigaInbound.Result result = inbound.runOnce();
        assertThat(result.stored()).isEqualTo(1);
        assertThat(result.orphans()).isEqualTo(1);
        long second = conversationOf(inquiry);
        assertThat(second).isNotEqualTo(first);
        assertThat(db.queryForObject("SELECT related_conversation_id FROM conversations WHERE id = ?", Long.class, second)).isEqualTo(first);
        assertThat(db.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class, first)).isEqualTo("CLOSED");
        assertThat(logCodes("INBOUND")).contains("OK_WITH_ORPHAN");
        assertThat(reply).isPositive();
    }

    // ── 돌려보내기 ───────────────────────────────────────────────────

    @Test
    void repliesUseFixedRefAndResendOnEditDeleteAndClose() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "굽 높이 문의", "이 신발 굽 높이가 몇 센티인가요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);

        long first = agentReply(conversation, "굽 높이는 약 3센티입니다.");
        conversations.addAgentMessage(org, manager, conversation, "내부 메모: 재고 확인 필요", true);
        long second = agentReply(conversation, "더 궁금한 점 있으면 말씀 주세요.");

        assertThat(outbound.runOnce().sent()).isEqualTo(2);
        String firstRef = replyRef(first);
        assertThat(SITE.replies).containsOnlyKeys(firstRef, replyRef(second)); // 내부 메모는 보내지 않는다
        JsonNode sent = SITE.replies.get(firstRef);
        assertThat(sent.path("inquiryRef").asText()).isEqualTo(inquiry.toString());
        assertThat(sent.path("body").asText()).isEqualTo("굽 높이는 약 3센티입니다.");
        assertThat(sent.path("status").asText()).isEqualTo("answered");
        assertThat(sent.path("deleted").asBoolean()).isFalse();
        assertThat(sent.path("editedAt").isNull()).isTrue();

        // 바뀐 것이 없으면 다시 보내지 않는다
        int posts = SITE.replyPosts.get();
        assertThat(outbound.runOnce().sent()).isZero();
        assertThat(SITE.replyPosts.get()).isEqualTo(posts);

        conversations.editMessage(org, manager, first, "굽 높이는 약 3.2센티입니다.");
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        assertThat(SITE.replies.get(firstRef).path("body").asText()).isEqualTo("굽 높이는 약 3.2센티입니다.");
        assertThat(SITE.replies.get(firstRef).path("editedAt").isTextual()).isTrue();
        assertThat(replyRef(first)).isEqualTo(firstRef); // 같은 replyRef

        conversations.deleteMessage(org, manager, second);
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        assertThat(SITE.replies.get(replyRef(second)).path("deleted").asBoolean()).isTrue();

        conversations.transition(org, manager, conversation, ConversationStatus.RESOLVED, "답변 완료", null, null, null);
        assertThat(outbound.runOnce().sent()).isZero(); // 해결 확인 대기는 사이트 상태를 바꾸지 않는다
        conversations.transition(org, manager, conversation, ConversationStatus.CLOSED, "종료", null, null, ResolutionOutcome.CONFIRMED_RESOLVED);
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        assertThat(SITE.lastReplyPost.path("replyRef").asText()).isEqualTo(replyRef(second)); // 마지막 공개 답에 closed
        assertThat(SITE.lastReplyPost.path("status").asText()).isEqualTo("closed");
        assertThat(SITE.statusOf(inquiry)).isEqualTo("closed");
        assertThat(outbound.runOnce().sent()).isZero();
    }

    /** 문의의 상태는 가장 늦은 답(고친 시각, 없으면 쓴 시각)의 것이다. 앞의 답을 나중에 고쳤으면 그 답을 closed로 다시 보내야 사이트가 끝난 줄 안다. */
    @Test
    void closingSendsClosedOnTheLatestReplyByTimeSoTheSiteCloses() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "끈 길이 문의", "이 신발 끈이 몇 센티인가요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);
        long first = agentReply(conversation, "끈은 120센티예요.");
        long second = agentReply(conversation, "여분 끈도 들어 있어요.");
        assertThat(outbound.runOnce().sent()).isEqualTo(2);
        assertThat(SITE.statusOf(inquiry)).isEqualTo("answered");

        conversations.editMessage(org, manager, first, "끈은 122센티예요."); // 앞의 답이 가장 늦은 답이 된다
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        close(conversation);
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        assertThat(SITE.lastReplyPost.path("replyRef").asText()).isEqualTo(replyRef(first));
        assertThat(SITE.lastReplyPost.path("status").asText()).isEqualTo("closed");
        assertThat(SITE.statusOf(inquiry)).isEqualTo("closed");
        assertThat(SITE.replies.get(replyRef(second)).path("status").asText()).isEqualTo("answered");
        assertThat(outbound.runOnce().sent()).isZero();
    }

    /** 공개 답 없이 끝난 상담은 보내지 않는다. 직원은 최종 답 없이 해결로 바꿀 수 없으므로 남는 길은 고객 대기에서 기한이 지나 끝내는 것뿐이다. */
    @Test
    void closingWithoutAPublicReplySendsNothing() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, null, "잘못 보낸 글이에요."));
        inbound.runOnce();
        conversations.transition(org, manager, conversationOf(inquiry), ConversationStatus.SNOOZED, "추가 정보 대기", "방문자 글 대기", Instant.now().plusSeconds(3600), null);
        conversations.transition(org, manager, conversationOf(inquiry), ConversationStatus.CLOSED, "정보 대기 만료", null, null, ResolutionOutcome.ABANDONED_NO_RESPONSE);
        assertThat(outbound.runOnce().sent()).isZero();
        assertThat(SITE.replyPosts.get()).isZero();
        assertThat(SITE.statusOf(inquiry)).isEqualTo("received");
    }

    @Test
    void replyRetriesOnFailureAndStopsOn404And400And401() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, null, "매장 위치가 어디인가요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);
        long message = agentReply(conversation, "성수동에 있어요.");

        SITE.dropConnections.set(1);
        assertThat(outbound.runOnce().code()).isEqualTo("RETRY");
        SITE.forced.add(503);
        dueNow();
        assertThat(outbound.runOnce().retried()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT retries_total FROM ddaiga_outbound_replies WHERE message_id = ?", Integer.class, message)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT next_attempt_at > now() FROM ddaiga_outbound_replies WHERE message_id = ?", Boolean.class, message)).isTrue();
        assertThat(outbound.runOnce().sent()).isZero(); // 기다리는 동안 보내지 않음
        dueNow();
        assertThat(outbound.runOnce().sent()).isEqualTo(1);
        assertThat(SITE.replies).containsKey(replyRef(message));

        // 사이트가 모르는 문의(404) → 그 항목만 멈춤
        UUID unknown = UUID.randomUUID();
        SITE.publish(item("inquiry", unknown, null, "회원 등급 기준이 궁금해요."));
        inbound.runOnce();
        SITE.forget(unknown);
        long lost = agentReply(conversationOf(unknown), "구매 금액 기준이에요.");
        assertThat(outbound.runOnce().stopped()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT stopped_reason FROM ddaiga_outbound_replies WHERE message_id = ?", String.class, lost)).isEqualTo("HTTP_404");
        conversations.editMessage(org, manager, lost, "구매 금액 기준입니다.");
        int posts = SITE.replyPosts.get();
        outbound.runOnce();
        assertThat(SITE.replyPosts.get()).isEqualTo(posts); // 멈춘 항목은 고쳐도 다시 보내지 않음(사람이 풀어야 함)

        long bad = agentReply(conversation, "하나 더 안내드려요.");
        SITE.forced.add(400);
        assertThat(outbound.runOnce().stopped()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT stopped_reason FROM ddaiga_outbound_replies WHERE message_id = ?", String.class, bad)).isEqualTo("HTTP_400");

        agentReply(conversation, "마지막 안내예요.");
        SITE.forced.add(401);
        assertThat(outbound.runOnce().code()).isEqualTo("HALT_HTTP_401");
        assertThat(syncLog.inboundHalted(org)).isEqualTo("AUTH_401");
        assertThat(logCodes("REPLY")).contains("RETRY_TRANSPORT", "RETRY_HTTP_503", "OK", "STOP_HTTP_404", "STOP_HTTP_400", "HALT_HTTP_401");
    }

    @Test
    void humanOnlyConversationGetsTypeSuggestionAndLabelsAreSentOnce() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "주문 취소", "방금 주문한 거 취소하고 싶어요."));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);

        // 사람 전용 상담에도 유형 제안이 기록된다(그림자 실행이 쓰는 같은 저장 경로, 분류기는 시험용 대역)
        TypeSuggestions.Outcome outcome = suggestions.suggest(org, conversation, request -> new TypeSuggestions.Reply(
                request.requestId(), "UNKNOWN", List.of(new TypeSuggestions.Score("UNKNOWN", 0.41), new TypeSuggestions.Score("A1", 0.33)),
                true, "LOW_CONFIDENCE", MODEL,
                TypeSuggestions.inputHash(request.sourceId(), request.sourceRevision(), request.inputCutoff(), request.texts()), 3.0));
        assertThat(outcome.result()).isEqualTo(TypeSuggestions.Result.STORED);
        assertThat(outcome.status()).isEqualTo("SHADOW");
        long revision = db.queryForObject("SELECT source_revision FROM ml_predictions WHERE id = ?", Long.class, outcome.predictionId());
        db.update("""
                INSERT INTO ml_type_decisions(organization_id, conversation_id, source_revision, decided_type, decision, prediction_id, reason, decided_by)
                VALUES (?, ?, ?, 'A1', 'MODIFIED', ?, '상담사 확정 사유는 보내지 않음', ?)""", org, conversation, revision, outcome.predictionId(), manager);

        assertThat(outbound.runOnce().sent()).isEqualTo(2);
        assertThat(SITE.labels).hasSize(2);
        JsonNode ai = SITE.labels.values().stream().filter(l -> l.path("source").asText().equals("ai")).findFirst().orElseThrow();
        JsonNode human = SITE.labels.values().stream().filter(l -> l.path("source").asText().equals("human")).findFirst().orElseThrow();
        assertThat(ai.path("type").asText()).isEqualTo("UNKNOWN");
        assertThat(ai.path("confidence").asDouble()).isEqualTo(0.41);
        assertThat(ai.path("rejected").asBoolean()).isTrue();
        assertThat(ai.path("modelVersion").asText()).isEqualTo(MODEL);
        assertThat(ai.path("inquiryRef").asText()).isEqualTo(inquiry.toString());
        assertThat(human.path("type").asText()).isEqualTo("A1");
        assertThat(human.has("confidence")).isFalse();
        assertThat(human.has("modelVersion")).isFalse();
        assertThat(human.has("reason")).isFalse();

        int posts = SITE.labelPosts.get();
        assertThat(outbound.runOnce().sent()).isZero();
        assertThat(SITE.labelPosts.get()).isEqualTo(posts); // 한 번만
        // 경로 판정·자동 처리는 그대로 막혀 있다(제안은 기록일 뿐)
        assertThat(db.queryForObject("SELECT count(*) FROM ax_analysis_runs WHERE conversation_id = ?", Integer.class, conversation)).isZero();
    }

    /** 점수가 없는 제안은 confidence를 빼고 보내고, 사이트는 받는다. */
    @Test
    void suggestionWithoutScoresIsSentWithoutConfidence() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "배송 문의", "언제쯤 받을 수 있나요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);
        TypeSuggestions.Outcome outcome = suggestions.suggest(org, conversation, request -> new TypeSuggestions.Reply(
                request.requestId(), "UNKNOWN", List.of(), true, "NO_SCORE", MODEL,
                TypeSuggestions.inputHash(request.sourceId(), request.sourceRevision(), request.inputCutoff(), request.texts()), 3.0));
        assertThat(outcome.result()).isEqualTo(TypeSuggestions.Result.STORED);

        DdaigaOutbound.Result sent = outbound.runOnce();
        assertThat(sent.sent()).isEqualTo(1);
        assertThat(sent.stopped()).isZero();
        JsonNode ai = SITE.labels.values().iterator().next();
        assertThat(ai.has("confidence")).isFalse();
        assertThat(ai.path("rejected").asBoolean()).isTrue();
        assertThat(ai.path("modelVersion").asText()).isEqualTo(MODEL);
    }

    // ── 약속 ─────────────────────────────────────────────────────────

    /** 가짜 사이트가 약속만큼 엄한지 본다. 같은 표를 `tools/ddaiga/e2e`가 실제 사이트에 그대로 돌린다. */
    @Test
    void fakeSiteAnswersTheSharedContractCases() throws Exception {
        UUID inquiry = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "첫 문의", "지어낸 첫 문의예요."));
        SITE.publish(item("inquiry", other, "둘째 문의", "지어낸 둘째 문의예요."));
        JsonNode cases = JSON.readTree(getClass().getResourceAsStream("/ddaiga/contract-cases.json"));
        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build();
        for (JsonNode pull : cases.path("pulls")) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(SITE.url() + "/api/contact/sync?" + pull.path("query").asText()))
                    .header("Authorization", "Bearer test-sync-secret-not-real").GET().build();
            assertThat(http.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode())
                    .as(pull.path("name").asText()).isEqualTo(pull.path("expect").asInt());
        }
        Map<String, String> values = new java.util.HashMap<>(Map.of("$INQUIRY", inquiry.toString(), "$OTHER", other.toString(),
                "$LONG", "가".repeat(4000), "$TOO_LONG", "가".repeat(4001), "$REF200", "r".repeat(200), "$REF201", "r".repeat(201)));
        for (JsonNode post : cases.path("posts")) {
            com.fasterxml.jackson.databind.node.ObjectNode body = post.path("body").deepCopy();
            body.properties().forEach(field -> {
                String text = field.getValue().asText();
                if (text.startsWith("$")) body.put(field.getKey(), values.computeIfAbsent(text, name -> UUID.randomUUID().toString()));
            });
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(SITE.url() + "/api/contact/sync/" + post.path("path").asText()))
                    .header("Authorization", "Bearer test-sync-secret-not-real")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body.toString())).build();
            String name = post.path("name").asText();
            assertThat(http.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode()).as(name).isEqualTo(post.path("expect").asInt());
            if (post.has("siteStatus")) assertThat(SITE.statusOf(inquiry)).as(name).isEqualTo(post.path("siteStatus").asText());
        }
        assertThat(SITE.labels.keySet()).hasSize(4); // 같은 labelRef는 한 줄
    }

    // ── 자동 메시지 0건 ──────────────────────────────────────────────

    @Test
    void noAutomaticMessageOfAnyKindReachesThisTenant() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "사이즈 교환", "한 치수 큰 걸로 바꿀 수 있나요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);
        long customer = db.queryForObject("SELECT customer_id FROM conversations WHERE id = ?", Long.class, conversation);

        // 고객 회신 경로(분석 요청이 붙은 기존 경로)로 글이 와도 AI 분석 대기열에 들어가지 않는다
        conversations.addCustomerMessage(org, customer, conversation, "주문번호는 따로 알려 드릴게요.");
        assertThat(aiJobs.enqueue(org, conversation)).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM cs_ai_jobs WHERE conversation_id = ?", Integer.class, conversation)).isZero();
        assertThat(orchestration.analyzeLatest(org, conversation)).isNull();
        assertThatThrownBy(() -> routing.route(org, conversation, JSON.createObjectNode()))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("HUMAN_ONLY_TENANT");

        // 대기 만료 안내·자동 종결 없음
        conversations.transition(org, manager, conversation, ConversationStatus.SNOOZED, "고객 정보 대기", "주문번호 대기", Instant.now().plusSeconds(3600), null);
        assertThat(conversations.graceClosureCandidates()).noneMatch(c -> c[1] == conversation);
        assertThat(conversations.closeIfExpired(org, conversation, Instant.now().plusSeconds(86_400 * 30))).isEqualTo("NONE");

        // 어느 경로로 바꿔도 사람 전용으로 남는다
        db.update("UPDATE conversations SET automation_mode = 'AI_ALLOWED', auto_reply_blocked = FALSE WHERE id = ?", conversation);
        assertThat(db.queryForMap("SELECT automation_mode, auto_reply_blocked FROM conversations WHERE id = ?", conversation))
                .containsEntry("automation_mode", "HUMAN_ONLY").containsEntry("auto_reply_blocked", true);

        // 공개 방문자 경로로는 이 회사에 상담을 만들 수 없다
        assertThat(visitors.start(org, null, "지어낸 제목", "지어낸 본문", Instant.now()).failure()).isEqualTo("ORGANIZATION_NOT_FOUND");

        // 상담사 공개 답만 사이트로 간다. AI 글·시스템 글이 (잘못) 생겨도 보내는 표에 들어가지 않는다
        long agent = agentReply(conversation, "확인해 보고 다시 안내드릴게요.");
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, is_internal, body) VALUES (?, ?, 'AGENT', 'AI', FALSE, '지어낸 AI 글')", org, conversation);
        db.update("INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, is_internal, body) VALUES (?, ?, 'SYSTEM', 'HUMAN', FALSE, '지어낸 시스템 글')", org, conversation);
        outbound.runOnce();
        assertThat(SITE.replies.keySet()).containsExactly(replyRef(agent));
        assertThat(SITE.replies.values()).extracting(r -> r.path("body").asText()).containsExactly("확인해 보고 다시 안내드릴게요.");

        // 이 고객사 상담에 시스템이 스스로 만든 글은 하나도 없다(위에서 시험이 직접 넣은 두 줄 제외)
        assertThat(db.queryForObject("""
                SELECT count(*) FROM messages m JOIN ddaiga_conversations d ON d.conversation_id = m.conversation_id
                WHERE (m.sender_type = 'SYSTEM' OR m.generated_by = 'AI') AND m.body NOT LIKE '지어낸 %'""", Integer.class)).isZero();
        assertThat(SITE.aiRequests).isEmpty();
    }

    // ── 바깥 AI 차단 ─────────────────────────────────────────────────

    @Test
    void externalAiProviderNeverSeesThisTenantsText() {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, "배송비", "제주도도 무료 배송인가요?"));
        inbound.runOnce();
        long conversation = conversationOf(inquiry);
        long customer = db.queryForObject("SELECT customer_id FROM conversations WHERE id = ?", Long.class, conversation);
        agentReply(conversation, "제주도는 추가 배송비가 있어요.");
        conversations.transition(org, manager, conversation, ConversationStatus.RESOLVED, "답변 완료", null, null, null);
        conversations.transition(org, manager, conversation, ConversationStatus.CLOSED, "종료", null, null, ResolutionOutcome.CONFIRMED_RESOLVED);

        // 이 시험 설정은 relayops.ai.provider=openai(바깥). 이 고객사 글은 의견 수집·분석, 고객 요약, 개선 초안 어디로도 가지 않는다
        assertBlocked(() -> voc.collect(org, manager, 10));
        assertBlocked(() -> voc.extractBatch(org, manager, 3));
        assertBlocked(() -> summaries.run(org, manager, customer, Instant.now().toString()));
        assertBlocked(() -> improvements.draft(org, manager, 1));
        assertThat(db.queryForObject("SELECT count(*) FROM voc_sources WHERE organization_id = ?", Integer.class, org)).isZero();
        assertThat(logCodes("AI_SKIP")).contains("SKIPPED_VOC_COLLECT", "SKIPPED_VOC_EXTRACT", "SKIPPED_CUSTOMER_SUMMARY", "SKIPPED_IMPROVEMENT_DRAFT");
        assertThat(SITE.aiRequests).isEmpty();

        // 다른 고객사는 그대로(막지 않음)
        long managerA = manager;
        assertThat(voc.collect(orgA, managerA, 1)).isNotNull();

        // 판정 규칙: 둘 다 local일 때만 로컬만 본다고 본다. VOC_AI_PROVIDER가 비면 AI_PROVIDER를 따른다
        assertThat(LocalAiGuard.localOnly("local", "")).isTrue();
        assertThat(LocalAiGuard.localOnly("", null)).isTrue();
        assertThat(LocalAiGuard.localOnly("local", "openai")).isFalse();
        assertThat(LocalAiGuard.localOnly("anthropic", "")).isFalse();
        assertThat(new LocalAiGuard(tenants, syncLog, "local", "").blocks(org)).isFalse();
        assertThat(new LocalAiGuard(tenants, syncLog, "local", "openai").blocks(org)).isTrue();
        assertThat(new LocalAiGuard(tenants, syncLog, "openai", "").blocks(orgA)).isFalse();
    }

    // ── 켜짐 조건 ────────────────────────────────────────────────────

    @Test
    void workerStaysOffWithoutUrlOrWithRepositoryDefaultSeedPassword() {
        SITE.publish(item("inquiry", UUID.randomUUID(), null, "켜짐 조건 시험용 지어낸 글"));
        int fetches = SITE.fetches.get();

        // 주소가 없으면 아무것도 하지 않는다(지금 동작 그대로)
        DdaigaSiteClient none = new DdaigaSiteClient("", "", java.time.Duration.ofSeconds(1));
        assertThat(none.configured()).isFalse();
        DdaigaSyncWorker off = new DdaigaSyncWorker(none, inbound, outbound, syncLog, tenants, emptyShadow(), "a-new-password-for-test");
        assertThat(off.enabled()).isFalse();
        off.tick();
        assertThat(SITE.fetches.get()).isEqualTo(fetches);
        assertThat(new DdaigaSiteClient("http://localhost:1", "", java.time.Duration.ofSeconds(1)).configured()).isFalse();

        // 이 시험 설정의 시드 비밀번호는 저장소 기본값이라 예약 실행은 실제 문의를 받지 않는다
        assertThat(worker.enabled()).isFalse();
        worker.tick();
        assertThat(SITE.fetches.get()).isEqualTo(fetches);
        assertThat(logCodes("WORKER")).contains("REFUSED_DEFAULT_SEED_PASSWORD");

        // 비밀번호를 바꾼 설정이면 돈다
        DdaigaSyncWorker on = new DdaigaSyncWorker(new DdaigaSiteClient(SITE.url(), "test-sync-secret-not-real", java.time.Duration.ofSeconds(5)),
                inbound, outbound, syncLog, tenants, emptyShadow(), "a-new-password-for-test");
        assertThat(on.enabled()).isTrue();
        on.tick();
        assertThat(SITE.fetches.get()).isGreaterThan(fetches);

        // 자기 스레드로 돈다(PC 묶음은 스프링 예약 기능을 켜지 않으므로 @Scheduled에 기대지 않음)
        int beforeTimer = SITE.fetches.get();
        DdaigaSyncWorker timed = new DdaigaSyncWorker(new DdaigaSiteClient(SITE.url(), "test-sync-secret-not-real", java.time.Duration.ofSeconds(5)),
                inbound, outbound, syncLog, tenants, emptyShadow(), "a-new-password-for-test", java.time.Duration.ofHours(1), java.time.Duration.ofMillis(50));
        timed.start();
        try {
            long deadline = System.currentTimeMillis() + 10_000;
            while (SITE.fetches.get() == beforeTimer && System.currentTimeMillis() < deadline) Thread.onSpinWait();
            assertThat(SITE.fetches.get()).isGreaterThan(beforeTimer);
        } finally {
            timed.stop();
        }
        assertThat(timed.isRunning()).isFalse();
    }

    // ── 측정 SQL ─────────────────────────────────────────────────────

    @Test
    void metricsSqlRunsOnTheRealSchema() throws IOException {
        UUID inquiry = UUID.randomUUID();
        SITE.publish(item("inquiry", inquiry, null, "측정 시험용 지어낸 글"));
        inbound.runOnce();
        agentReply(conversationOf(inquiry), "측정 시험용 지어낸 답");
        outbound.runOnce();
        String file = java.nio.file.Files.readString(java.nio.file.Path.of("../../tools/ddaiga/metrics.sql"), StandardCharsets.UTF_8);
        StringBuilder sql = new StringBuilder();
        for (String line : file.split("\n")) if (!line.startsWith("\\")) sql.append(line).append('\n');
        int queries = 0;
        for (String statement : sql.toString().split(";")) {
            String body = statement.replaceAll("(?m)^--.*$", "").strip();
            if (body.isEmpty()) continue;
            db.queryForList(body); // 표·열 이름이 지금 스키마와 맞는지(실패하면 예외)
            queries++;
        }
        assertThat(queries).isEqualTo(8);
        assertThat(file).doesNotContain("m.body").doesNotContain("i.body"); // 글 원문은 읽지 않는다
    }

    // ── 도움 ─────────────────────────────────────────────────────────

    void assertBlocked(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo(LocalAiGuard.CODE);
    }

    static ObjectProvider<com.relayops.crm.synthetic.ShadowClassifications> emptyShadow() {
        return new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(com.relayops.crm.synthetic.ShadowClassifications.class);
    }

    long agentReply(long conversation, String body) {
        conversations.addAgentMessage(org, manager, conversation, body, false);
        return db.queryForObject("SELECT max(id) FROM messages WHERE conversation_id = ? AND sender_type = 'AGENT' AND NOT is_internal", Long.class, conversation);
    }

    void close(long conversation) {
        conversations.transition(org, manager, conversation, ConversationStatus.RESOLVED, "답변 완료", null, null, null);
        conversations.transition(org, manager, conversation, ConversationStatus.CLOSED, "종료", null, null, ResolutionOutcome.CONFIRMED_RESOLVED);
    }

    String replyRef(long messageId) {
        return db.queryForObject("SELECT reply_ref::text FROM ddaiga_outbound_replies WHERE message_id = ?", String.class, messageId);
    }

    long conversationOf(UUID inquiry) {
        return db.queryForObject("SELECT max(conversation_id) FROM ddaiga_conversations WHERE inquiry_ref = ?", Long.class, inquiry);
    }

    int countMessages() {
        return db.queryForObject("SELECT count(*) FROM messages WHERE organization_id = ?", Integer.class, org);
    }

    List<String> logCodes(String direction) {
        return db.queryForList("SELECT result_code FROM ddaiga_sync_log WHERE id > ? AND direction = ? ORDER BY id", String.class, logMark, direction);
    }

    void unhalt() {
        db.update("UPDATE ddaiga_sync_state SET inbound_halted_reason = NULL, outbound_halted_reason = NULL, halted_at = NULL WHERE organization_id = ?", org);
    }

    void dueNow() {
        db.update("UPDATE ddaiga_outbound_replies SET next_attempt_at = now() WHERE stopped_reason IS NULL");
    }

    static Map<String, Object> item(String kind, UUID inquiryRef, String subject, String body) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("ref", (kind.equals("inquiry") ? inquiryRef : UUID.randomUUID()).toString()); // inquiry의 inquiryRef는 ref와 같다
        item.put("kind", kind);
        item.put("inquiryRef", inquiryRef.toString());
        if (subject != null) item.put("subject", subject);
        item.put("body", body);
        item.put("createdAt", Instant.now().toString());
        return item;
    }

    /** 두 서버 사이 약속대로 움직이는 가짜 사이트. 실제 사이트 코드가 아니며, 거절하는 모양은 실제 사이트와 같게 둔다(contract-cases.json). */
    static final class FakeSite {
        final HttpServer server;
        final List<Map<String, Object>> items = Collections.synchronizedList(new ArrayList<>());
        final Set<String> inquiries = ConcurrentHashMap.newKeySet();
        final Map<String, JsonNode> replies = new ConcurrentHashMap<>();
        final Map<String, JsonNode> labels = new ConcurrentHashMap<>();
        final Map<String, Status> statuses = new ConcurrentHashMap<>();
        final List<String> aiRequests = Collections.synchronizedList(new ArrayList<>());
        final Deque<Integer> forced = new java.util.concurrent.ConcurrentLinkedDeque<>();
        final AtomicInteger dropConnections = new AtomicInteger();
        final AtomicInteger fetches = new AtomicInteger();
        final AtomicInteger replyPosts = new AtomicInteger();
        final AtomicInteger labelPosts = new AtomicInteger();
        volatile String rawNext;
        volatile JsonNode lastReplyPost;
        volatile String lastAuthorization;

        record Status(String status, Instant at) {}

        /** 커서는 뜻을 풀지 않는 글자다. 주소에서 인코딩해야만 살아남는 글자(+ &)를 일부러 섞는다. */
        static String cursor(int position) {
            return "c+&" + position;
        }

        /** 사이트가 방문자에게 보이는 문의 상태. 답이 없으면 received. */
        String statusOf(UUID inquiry) {
            Status status = statuses.get(inquiry.toString());
            return status == null ? "received" : status.status();
        }

        private FakeSite(HttpServer server) {
            this.server = server;
        }

        static FakeSite start() {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                FakeSite site = new FakeSite(server);
                server.createContext("/", site::handle);
                server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
                server.start();
                return site;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            items.clear();
            inquiries.clear();
            replies.clear();
            labels.clear();
            statuses.clear();
            replyPosts.set(0);
            labelPosts.set(0);
            aiRequests.clear();
            forced.clear();
            dropConnections.set(0);
            rawNext = null;
            lastReplyPost = null;
        }

        UUID publish(Map<String, Object> item) {
            items.add(item);
            if ("inquiry".equals(item.get("kind"))) inquiries.add((String) item.get("inquiryRef"));
            return UUID.fromString((String) item.get("ref"));
        }

        void republish(UUID ref) {
            items.add(items.stream().filter(i -> i.get("ref").equals(ref.toString())).findFirst().orElseThrow());
        }

        void forget(UUID inquiry) {
            inquiries.remove(inquiry.toString());
        }

        void handle(HttpExchange exchange) throws IOException {
            if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                exchange.close(); // 실제 사이트(Next 서버)는 http 주소에서 HTTP/2로 올리자는 요청에 답하지 않고 연결을 끊는다
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/ai/")) {
                aiRequests.add(path);
                respond(exchange, 503, "{}");
                return;
            }
            lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (path.equals("/api/contact/sync")) fetches.incrementAndGet();
            if (dropConnections.get() > 0 && dropConnections.getAndDecrement() > 0) {
                // 응답하지 않고 붙잡아 보내는 쪽 시간 초과(2초)를 낸다. 그 뒤 연결을 닫는다
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
                return;
            }
            Integer status = forced.poll();
            if (status != null) {
                respond(exchange, status, "{\"error\":\"forced\"}");
                return;
            }
            if (!"Bearer test-sync-secret-not-real".equals(lastAuthorization)) {
                respond(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            switch (path) {
                case "/api/contact/sync" -> fetch(exchange);
                case "/api/contact/sync/replies" -> reply(exchange);
                case "/api/contact/sync/labels" -> label(exchange);
                default -> respond(exchange, 404, "{}");
            }
        }

        void fetch(HttpExchange exchange) throws IOException {
            if (rawNext != null) {
                String raw = rawNext;
                rawNext = null;
                respond(exchange, 200, raw);
                return;
            }
            Map<String, String> query = new LinkedHashMap<>();
            String raw = exchange.getRequestURI().getRawQuery();
            if (raw != null) {
                for (String pair : raw.split("&")) {
                    String[] kv = pair.split("=", 2);
                    query.put(kv[0], kv.length > 1 ? java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
                }
            }
            String limitText = query.getOrDefault("limit", "20");
            int limit = limitText.matches("\\d{1,2}") ? Integer.parseInt(limitText) : 0;
            String after = query.get("after");
            boolean cursorOk = after == null || after.matches("c\\+&\\d+");
            if (limit < 1 || limit > 50 || !cursorOk) {
                respond(exchange, 400, "{}");
                return;
            }
            int start = after == null ? 0 : Integer.parseInt(after.substring(3));
            List<Map<String, Object>> page = new ArrayList<>();
            List<Map<String, Object>> snapshot;
            synchronized (items) {
                snapshot = new ArrayList<>(items);
            }
            for (int i = start; i < snapshot.size() && page.size() < limit; i++) page.add(snapshot.get(i));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("items", page);
            body.put("nextCursor", page.isEmpty() ? after : cursor(start + page.size()));
            respond(exchange, 200, JSON.writeValueAsString(body));
        }

        void reply(HttpExchange exchange) throws IOException {
            replyPosts.incrementAndGet();
            JsonNode body = read(exchange);
            lastReplyPost = body;
            if (!replyShape(body)) {
                respond(exchange, 400, "{}");
                return;
            }
            String inquiry = body.path("inquiryRef").asText();
            if (!inquiries.contains(inquiry)) {
                respond(exchange, 404, "{}");
                return;
            }
            JsonNode old = replies.get(body.path("replyRef").asText());
            if (old != null && !old.path("inquiryRef").asText().equals(inquiry)) {
                respond(exchange, 400, "{}"); // 같은 replyRef가 다른 문의로
                return;
            }
            if (old == null || newer(body, old)) replies.put(body.path("replyRef").asText(), body);
            // 문의의 상태는 가장 늦은 답의 것, 시각이 같으면 closed가 이긴다
            Instant at = time(body.hasNonNull("editedAt") ? body.path("editedAt") : body.path("createdAt"));
            String status = body.path("status").asText();
            statuses.merge(inquiry, new Status(status, at), (now, next) -> next.at().isAfter(now.at())
                    || next.at().equals(now.at()) && next.status().equals("closed") ? next : now);
            respond(exchange, 200, "{\"ok\":true}");
        }

        void label(HttpExchange exchange) throws IOException {
            labelPosts.incrementAndGet();
            JsonNode body = read(exchange);
            if (!labelShape(body)) {
                respond(exchange, 400, "{}");
                return;
            }
            if (!inquiries.contains(body.path("inquiryRef").asText())) {
                respond(exchange, 404, "{}");
                return;
            }
            labels.putIfAbsent(body.path("labelRef").asText(), body);
            respond(exchange, 200, "{\"ok\":true}");
        }

        static boolean replyShape(JsonNode b) {
            boolean deleted = b.path("deleted").asBoolean(false);
            if (b.hasNonNull("deleted") && !b.path("deleted").isBoolean()) return false;
            String text = b.path("body").asText("");
            if (!b.path("body").isTextual() && !(deleted && !b.hasNonNull("body"))) return false;
            if (text.codePointCount(0, text.length()) > 4000 || !deleted && text.isBlank()) return false;
            if (b.hasNonNull("editedAt") ? time(b.path("editedAt")) == null : deleted) return false;
            return ref(b.path("replyRef")) && uuid(b.path("inquiryRef")) && time(b.path("createdAt")) != null
                    && Set.of("answered", "closed").contains(b.path("status").asText());
        }

        static boolean labelShape(JsonNode b) {
            if (!ref(b.path("labelRef")) || !uuid(b.path("inquiryRef")) || time(b.path("createdAt")) == null) return false;
            if (!b.path("type").asText().matches("[A-D][1-9]|E[1-6]|UNKNOWN")) return false;
            if (b.path("source").asText().equals("human")) return !b.hasNonNull("confidence") && !b.hasNonNull("rejected") && !b.hasNonNull("modelVersion");
            if (!b.path("source").asText().equals("ai")) return false;
            if (b.hasNonNull("confidence")) {
                double confidence = b.path("confidence").isNumber() ? b.path("confidence").asDouble() : -1;
                if (confidence < 0 || confidence > 1) return false;
            }
            return b.path("rejected").isBoolean() && b.path("modelVersion").isTextual() && !b.path("modelVersion").asText().isBlank();
        }

        static boolean ref(JsonNode v) {
            return v.isTextual() && !v.asText().isBlank() && v.asText().length() <= 200;
        }

        static boolean uuid(JsonNode v) {
            return v.asText().matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
        }

        static Instant time(JsonNode v) {
            try {
                return OffsetDateTime.parse(v.asText()).toInstant();
            } catch (java.time.format.DateTimeParseException e) {
                return null;
            }
        }

        /** 같은 replyRef의 내용은 editedAt이 더 새로울 때만 바뀐다. */
        static boolean newer(JsonNode now, JsonNode old) {
            if (!now.hasNonNull("editedAt")) return false;
            return !old.hasNonNull("editedAt") || time(now.path("editedAt")).isAfter(time(old.path("editedAt")));
        }

        static JsonNode read(HttpExchange exchange) throws IOException {
            try (InputStream in = exchange.getRequestBody()) {
                return JSON.readTree(in.readAllBytes());
            }
        }

        static void respond(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Cache-Control", "no-store");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }
}
