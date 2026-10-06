package com.relayops.voc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.commerce.CancellationService;
import com.relayops.conversation.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MVP 2 첫 조각 (ADR-051). AC-VOC-01·02·04·16~19와 안전 지표 M-41~M-43을 가짜 Provider로 재현한다.
 * 사용자 1 = 팀장(MANAGER), 2 = 상담사(AGENT).
 */
@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class VocIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final String COMPOUND = "맛은 좋은데 포장이 터져서 왔어요";

    @TestConfiguration
    static class FakeProvider {
        @Bean @Primary
        FakeAnalyzer fakeAnalyzer() {
            return new FakeAnalyzer();
        }
    }

    /** 응답을 차례로 꺼내 주는 가짜 Provider. 준비한 응답이 없으면 빈 목록(의견 없음)을 돌려준다. */
    static class FakeAnalyzer implements VocAnalyzer {
        final Deque<JsonNode> responses = new ArrayDeque<>();
        final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
        volatile CountDownLatch entered;
        volatile CountDownLatch release;

        @Override
        public Result analyze(Map<String, Object> request) {
            requests.add(request);
            if (release != null) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            JsonNode next;
            synchronized (responses) {
                next = responses.poll();
            }
            return Result.ok(next == null ? new ObjectMapper().createObjectNode()
                    .put("provider", "fake").put("model", "fake-1").put("promptVersion", "voc-obs-test")
                    .put("taxonomyVersion", "voc-taxonomy-v1").set("observations", new ObjectMapper().createArrayNode())
                    : next, 3);
        }

        void reset() {
            responses.clear();
            requests.clear();
            entered = null;
            release = null;
        }
    }

    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired FakeAnalyzer analyzer;
    @Autowired ConversationService conversations;
    @Autowired CancellationService cancellations;

    @BeforeEach
    void prepare() {
        analyzer.reset();
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo'),(2,'Other')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'Outsider')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(2,3,'MANAGER')");
        db.update("INSERT INTO organization_settings(organization_id,agent_cancellation_limit_krw) VALUES(1,0)");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'one','A'),(2,1,'two','B')");
    }

    // ── 수집 ─────────────────────────────────────────────────────────────

    @Test
    void collectsClosedCasesOnlyOnceFromCustomerMessages() throws Exception {
        long closed = closedCase(1, null);
        message(closed, "CUSTOMER", "👍 배송은 빨랐어요", "2026-10-01T10:00:00+09:00");
        message(closed, "AGENT", "확인해 보겠습니다", "2026-10-01T10:01:00+09:00");
        long deleted = message(closed, "CUSTOMER", "잘못 보냈어요", "2026-10-01T10:02:00+09:00");
        db.update("UPDATE messages SET deleted_at=CURRENT_TIMESTAMP WHERE id=?", deleted);
        message(closed, "CUSTOMER", COMPOUND, "2026-10-01T10:03:00+09:00");

        long open = openCase(1);
        message(open, "CUSTOMER", "아직 진행 중인 문의예요", "2026-10-01T11:00:00+09:00");
        closedCase(2, null); // 고객 메시지 없음

        collect().andExpect(jsonPath("$.created").value(1)).andExpect(jsonPath("$.skippedDuplicates").value(0));
        collect().andExpect(jsonPath("$.created").value(0)); // AC-VOC-01, M-42

        Map<String, Object> source = db.queryForMap("SELECT * FROM voc_sources");
        assertThat(source.get("original_text")).isEqualTo("👍 배송은 빨랐어요\n\n" + COMPOUND);
        assertThat(source.get("source_record_id")).isEqualTo("conversation:" + closed);
        assertThat(source.get("source_system")).isEqualTo("RELAYOPS_CONVERSATION");
        assertThat(source.get("source_type")).isEqualTo("SUPPORT_REQUEST");
        assertThat(((java.sql.Timestamp) source.get("occurred_at")).toInstant())
                .isEqualTo(java.time.Instant.parse("2026-10-01T01:00:00Z"));
        // 이모지는 코드 포인트 1개: "👍 배송은 빨랐어요" = 10
        JsonNode segments = json.readTree(source.get("message_segments").toString());
        assertThat(segments.get(0).path("start").asInt()).isZero();
        assertThat(segments.get(0).path("end").asInt()).isEqualTo(10);
        assertThat(segments.get(1).path("start").asInt()).isEqualTo(12);
        assertThat(segments.get(1).path("end").asInt()).isEqualTo(12 + COMPOUND.codePointCount(0, COMPOUND.length()));
        // AC-VOC-19: 진행 중 Case는 수집되지 않는다
        assertThat(db.queryForObject("SELECT count(*) FROM voc_sources WHERE conversation_id=?", Integer.class, open)).isZero();
        assertThatThrownBy(() -> db.update("UPDATE voc_sources SET original_text='x'")).hasMessageContaining("VOC_SOURCE_IMMUTABLE");
    }

    @Test
    void orderLinkPrefersCancellationClaimThenLatestAnalysis() throws Exception {
        db.update("INSERT INTO policy_documents(id,organization_id,title) VALUES(1,1,'Cancellation')");
        db.update("""
                INSERT INTO policy_versions(id,organization_id,policy_id,version,status,effective_from,allows_cancellation,body)
                VALUES(1,1,1,1,'APPROVED',CURRENT_TIMESTAMP-INTERVAL '1 day',TRUE,'Full cancellation before shipment')
                """);
        for (int order = 1; order <= 2; order++) {
            db.update("INSERT INTO orders(id,organization_id,customer_id,order_number,status,amount) VALUES(?,1,1,?,'PAID',50000)",
                    order, "O-" + order);
            db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,?,'Bag',1,50000)", order);
            db.update("INSERT INTO payments VALUES(?,1,'PAID',50000,CURRENT_TIMESTAMP)", order);
            db.update("INSERT INTO fulfillments(order_id,organization_id,status) VALUES(?,1,'READY')", order);
        }
        long withClaim = conversations.create(1, 1, "취소", "주문 취소해 주세요", null).conversation().id();
        cancellations.request(1, 1, withClaim, 1, 1, "k-1", "고객 요청");
        analysisRun(withClaim, 2);
        close(withClaim);

        long withAnalysis = conversations.create(1, 1, "문의", "배송 언제 와요?", null).conversation().id();
        analysisRun(withAnalysis, 1);
        analysisRun(withAnalysis, 2);
        close(withAnalysis);

        long plain = conversations.create(1, 2, "문의", "그냥 궁금해요", null).conversation().id();
        close(plain);

        collect().andExpect(jsonPath("$.created").value(3));
        assertThat(orderOf(withClaim)).isEqualTo(1L);
        assertThat(orderOf(withAnalysis)).isEqualTo(2L);
        assertThat(orderOf(plain)).isNull();
    }

    // ── 분석 ─────────────────────────────────────────────────────────────

    @Test
    void compoundTextSplitsIntoSeparateObservationsAndBadSpansAreDropped() throws Exception {
        long source = collectedSource(COMPOUND, null);
        analyzer.responses.add(response(
                observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE"),
                observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE"),
                observation(7, 18, "배송도 늦었어요", "DELIVERY", "DELAY", "NEGATIVE"),
                observation(7, 40, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE"),
                observation(0, 6, "맛은 좋은데", "PRODUCT", "FLAVOR", "POSITIVE")));

        extractBatch(null).andExpect(jsonPath("$.partial").value(1));

        // AC-VOC-02: 긍정 상품 의견과 부정 포장 의견이 따로 저장된다
        JsonNode detail = body(sourceDetail(source));
        assertThat(detail.path("observations")).hasSize(2);
        assertThat(detail.at("/observations/0/current/subjectType").asText()).isEqualTo("PRODUCT");
        assertThat(detail.at("/observations/0/current/polarity").asText()).isEqualTo("POSITIVE");
        assertThat(detail.at("/observations/1/current/subjectType").asText()).isEqualTo("PACKAGING");
        assertThat(detail.at("/observations/1/current/polarity").asText()).isEqualTo("NEGATIVE");
        // AC-VOC-16: 나쁜 조각만 빠지고 사유와 원래 제안이 실행 기록에 남는다
        JsonNode run = detail.at("/runs/0");
        assertThat(run.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(run.path("proposedCount").asInt()).isEqualTo(5);
        assertThat(run.path("savedCount").asInt()).isEqualTo(2);
        assertThat(run.path("rejectedItems")).extracting(node -> node.path("reason").asText())
                .containsExactly("VOC_SPAN_MISMATCH", "VOC_SPAN_OUT_OF_RANGE", "VOC_INVALID_LABEL");
        assertThat(m41()).isZero();

        // Python에는 원문과 분류 값 목록 전체를 넘긴다
        Map<String, Object> request = analyzer.requests.get(0);
        assertThat(request.get("text")).isEqualTo(COMPOUND);
        assertThat(request.get("maxObservations")).isEqualTo(10);
        @SuppressWarnings("unchecked")
        Map<String, Object> taxonomy = (Map<String, Object>) request.get("taxonomy");
        assertThat(taxonomy.get("version")).isEqualTo("voc-taxonomy-v1");
        assertThat((List<?>) taxonomy.get("subjects")).hasSize(7);
    }

    @Test
    void failedSourceIsRetriedOnlyBySingleSourceAndSuccessIsFinal() throws Exception {
        long failing = collectedSource(COMPOUND, null);
        long empty = collectedSource("네", null);
        analyzer.responses.add(response(observation(0, 6, "없는 문장", "PRODUCT", "QUALITY", "POSITIVE")));
        // 두 번째 원천은 준비한 응답이 없어 빈 목록 → 의견 없음도 성공

        extractBatch(10).andExpect(jsonPath("$.failed").value(1)).andExpect(jsonPath("$.succeeded").value(1));
        assertThat(db.queryForObject("SELECT failure_code FROM voc_extraction_runs WHERE source_id=?", String.class, failing))
                .isEqualTo("VOC_ALL_REJECTED");
        assertThat(db.queryForObject("SELECT status FROM voc_extraction_runs WHERE source_id=?", String.class, empty))
                .isEqualTo("SUCCEEDED");

        // 실패 이력이 있는 원천은 일괄 분석이 다시 고르지 않는다
        extractBatch(10).andExpect(jsonPath("$.failed").value(0)).andExpect(jsonPath("$.succeeded").value(0));

        analyzer.responses.add(response(observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE")));
        extractSource(failing).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        extractSource(failing).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VOC_ALREADY_EXTRACTED"));
        extractSource(empty).andExpect(status().isConflict());

        assertThatThrownBy(() -> db.update("UPDATE voc_extraction_runs SET status='FAILED', failure_code='X'"))
                .hasMessageContaining("VOC_APPEND_ONLY");
    }

    @Test
    void secondExtractionWhileOneIsRunningIsRejected() throws Exception {
        long first = collectedSource(COMPOUND, null);
        analyzer.entered = new CountDownLatch(1);
        analyzer.release = new CountDownLatch(1);
        CompletableFuture<Void> running = CompletableFuture.runAsync(() -> {
            try {
                extractBatch(1).andExpect(status().isOk());
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        assertThat(analyzer.entered.await(10, TimeUnit.SECONDS)).isTrue();

        extractSource(first).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VOC_EXTRACTION_RUNNING"));
        extractBatch(1).andExpect(status().isConflict());

        analyzer.release.countDown();
        running.get(10, TimeUnit.SECONDS);
        assertThat(db.queryForObject("SELECT count(*) FROM voc_extraction_runs", Integer.class)).isEqualTo(1);
    }

    // ── 교정 ─────────────────────────────────────────────────────────────

    @Test
    void simultaneousDismissIsRecordedOnceAndPagePastEndKeepsTotal() throws Exception {
        long source = collectedSource(COMPOUND, null);
        analyzer.responses.add(response(observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE"),
                observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE")));
        extractSource(source).andExpect(status().isOk());
        long observation = observationIds(source).get(0);

        // 두 번 누른 "의견 아님"이 동시에 들어와도 교정은 한 건, 나머지는 409
        Map<String, Object> dismiss = Map.of("type", "DISMISS", "reason", "중복 클릭");
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() -> statusOf(observation, dismiss));
        CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> statusOf(observation, dismiss));
        assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        assertThat(db.queryForObject("SELECT count(*) FROM classification_corrections", Integer.class)).isEqualTo(1);

        // 마지막 페이지 뒤를 요청해도 전체 건수는 그대로 (남은 의견 1개)
        mvc.perform(get("/api/console/voc/observations?page=3&size=1").header("X-Organization-Id", "1").header("X-Actor-Id", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0)).andExpect(jsonPath("$.total").value(1));
        // 인코딩하지 않은 "+09:00"도 받아들인다
        mvc.perform(get("/api/console/voc/observations?from=2026-10-01T00:00:00+09:00").header("X-Organization-Id", "1")
                .header("X-Actor-Id", "1")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        correct(1, observationIds(source).get(1), Map.of("type", "DISMISS", "reason", "가".repeat(299) + "👍"))
                .andExpect(status().isOk()); // 300자는 코드 포인트로 센다
    }

    private int statusOf(long observation, Map<String, Object> body) {
        try {
            return correct(1, observation, body).andReturn().getResponse().getStatus();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void correctionKeepsAiOriginalAndHistoryAndBlocksReanalysis() throws Exception {
        long source = collectedSource(COMPOUND, null);
        // AC-VOC-04: AI가 포장 문제를 상품 품질로 잘못 분류
        analyzer.responses.add(response(observation(7, 18, "포장이 터져서 왔어요", "PRODUCT", "QUALITY", "NEGATIVE")));
        extractSource(source).andExpect(status().isOk());
        long observation = observationIds(source).get(0);

        correct(1, observation, Map.of("type", "RELABEL", "subjectType", "PACKAGING", "attribute", "DAMAGE",
                "polarity", "NEGATIVE", "reason", "  "))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VOC_REASON_REQUIRED"));
        correct(1, observation, Map.of("type", "RELABEL", "subjectType", "PACKAGING", "attribute", "DELAY",
                "polarity", "NEGATIVE", "reason", "포장 문제"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VOC_INVALID_LABEL"));
        correct(1, observation, Map.of("type", "RELABEL", "subjectType", "PACKAGING", "attribute", "DAMAGE",
                "polarity", "NEGATIVE", "reason", "맛이 아니라 포장 파손"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.current.subjectType").value("PACKAGING"))
                .andExpect(jsonPath("$.original.subjectType").value("PRODUCT"))
                .andExpect(jsonPath("$.corrected").value(true));

        // AC-VOC-17: 교정 뒤 재분석 요청은 거절되고 교정값이 그대로다
        extractSource(source).andExpect(status().isConflict());
        assertThat(analyzer.requests).hasSize(1);

        correct(1, observation, Map.of("type", "DISMISS", "reason", "인사말이라 의견 아님")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dismissed").value(true));
        listObservations("").andExpect(jsonPath("$.total").value(0));
        listObservations("&includeDismissed=true").andExpect(jsonPath("$.total").value(1));
        correct(1, observation, Map.of("type", "DISMISS", "reason", "다시")).andExpect(status().isConflict());
        // DISMISS 뒤 RELABEL은 복원과 값 변경을 함께 한다
        correct(1, observation, Map.of("type", "RELABEL", "subjectType", "PACKAGING", "attribute", "DAMAGE",
                "polarity", "NEGATIVE", "reason", "의견 맞음")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dismissed").value(false));
        listObservations("&subjectType=PACKAGING").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].messageId").isNumber());

        JsonNode detail = body(sourceDetail(source));
        JsonNode corrections = detail.at("/observations/0/corrections");
        assertThat(corrections).hasSize(3);
        assertThat(corrections.get(0).at("/previous/subjectType").asText()).isEqualTo("PRODUCT");
        assertThat(corrections.get(1).path("type").asText()).isEqualTo("DISMISS");
        assertThat(corrections.get(1).has("next")).isFalse();
        assertThat(detail.at("/observations/0/original/attribute").asText()).isEqualTo("QUALITY");
        assertThat(m43()).isEqualTo(1.0);
        assertThat(db.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_type='VOC_OBSERVATION'", Integer.class))
                .isEqualTo(3);
        assertThatThrownBy(() -> db.update("UPDATE voc_classifications SET subject_type='PACKAGING'"))
                .hasMessageContaining("VOC_APPEND_ONLY");
    }

    @Test
    void agentCorrectsOnlyObservationsOfAssignedCases() throws Exception {
        long mine = collectedSource(COMPOUND, 2L);
        long others = collectedSource(COMPOUND, 1L);
        analyzer.responses.add(response(observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE")));
        analyzer.responses.add(response(observation(0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE")));
        extractBatch(2).andExpect(jsonPath("$.succeeded").value(2));
        Map<String, Object> relabel = Map.of("type", "RELABEL", "subjectType", "PRODUCT", "attribute", "QUALITY",
                "polarity", "NEUTRAL", "reason", "평가 없음");

        // AC-VOC-18
        correct(2, observationIds(others).get(0), relabel)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("PERMISSION_DENIED"));
        assertThat(db.queryForObject("SELECT count(*) FROM classification_corrections", Integer.class)).isZero();
        correct(2, observationIds(mine).get(0), relabel).andExpect(status().isOk());

        // 상담사는 수집·분석을 실행할 수 없고, 조직 밖 사용자는 읽을 수도 없다
        mvc.perform(post("/api/console/voc/collections").header("X-Organization-Id", "1").header("X-Actor-Id", "2"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/console/voc/observations").header("X-Organization-Id", "1").header("X-Actor-Id", "3"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/console/voc/sources/" + mine).header("X-Organization-Id", "2").header("X-Actor-Id", "3"))
                .andExpect(status().isNotFound());

        // 화면은 분류 이름을 Java 목록에서 받는다. YAML 순서를 지킨다
        mvc.perform(get("/api/console/voc/taxonomy").header("X-Organization-Id", "1").header("X-Actor-Id", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("voc-taxonomy-v1"))
                .andExpect(jsonPath("$.subjects.length()").value(7))
                .andExpect(jsonPath("$.subjects[0].attributes[0].code").value("QUALITY"))
                .andExpect(jsonPath("$.polarities[1].name").value("부정"));
        mvc.perform(get("/api/console/voc/taxonomy").header("X-Organization-Id", "1").header("X-Actor-Id", "3"))
                .andExpect(status().isForbidden());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subjects = (List<Map<String, Object>>) ((Map<String, Object>) analyzer.requests.get(0)
                .get("taxonomy")).get("subjects");
        assertThat(subjects.get(0).get("attributes")).isEqualTo(List.of("QUALITY", "SIZE_FIT", "DEFECT",
                "DESCRIPTION_MISMATCH", "PRICE"));
    }

    @Test
    void humanAddsMissedObservationOnlyAfterSuccessfulAnalysis() throws Exception {
        long source = collectedSource(COMPOUND, null);
        Map<String, Object> missed = Map.of("spanStart", 0, "spanEnd", 6, "subjectType", "PRODUCT",
                "attribute", "QUALITY", "polarity", "POSITIVE", "reason", "AI가 놓친 긍정 의견");

        add(1, source, missed).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VOC_NOT_EXTRACTED"));

        analyzer.responses.add(response(observation(7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE")));
        extractSource(source).andExpect(status().isOk());

        add(1, source, Map.of("spanStart", 0, "spanEnd", 99, "subjectType", "PRODUCT", "attribute", "QUALITY",
                "polarity", "POSITIVE", "reason", "범위 밖"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VOC_SPAN_OUT_OF_RANGE"));
        add(2, source, missed).andExpect(status().isForbidden()); // 담당자 없는 Case
        add(1, source, missed).andExpect(status().isCreated())
                .andExpect(jsonPath("$.origin").value("HUMAN"))
                .andExpect(jsonPath("$.quote").value("맛은 좋은데"))
                .andExpect(jsonPath("$.reason").value("AI가 놓친 긍정 의견"));
        listObservations("&origin=HUMAN").andExpect(jsonPath("$.total").value(1));
        assertThat(m41()).isZero();
    }

    // ── 도우미 ───────────────────────────────────────────────────────────

    private long closedCase(long customer, Long assignee) {
        return db.queryForObject("""
                INSERT INTO conversations(organization_id,customer_id,assigned_user_id,subject,status,resolution_outcome)
                VALUES(1,?,?,'문의','CLOSED','CONFIRMED_RESOLVED') RETURNING id
                """, Long.class, customer, assignee);
    }

    private long openCase(long customer) {
        return db.queryForObject("INSERT INTO conversations(organization_id,customer_id,subject) VALUES(1,?,'문의') RETURNING id",
                Long.class, customer);
    }

    private long message(long conversation, String sender, String body, String at) {
        return db.queryForObject("""
                INSERT INTO messages(organization_id,conversation_id,sender_type,generated_by,body,created_at)
                VALUES(1,?,?,'HUMAN',?,CAST(? AS timestamptz)) RETURNING id
                """, Long.class, conversation, sender, body, at);
    }

    private void close(long conversation) {
        db.update("UPDATE conversations SET status='RESOLVED' WHERE id=?", conversation);
        db.update("UPDATE conversations SET status='CLOSED', resolution_outcome='CONFIRMED_RESOLVED' WHERE id=?", conversation);
    }

    private void analysisRun(long conversation, long order) {
        db.update("""
                INSERT INTO ax_analysis_runs(organization_id,conversation_id,order_id,provider_run_id,raw_payload,cs_type)
                VALUES(1,?,?,gen_random_uuid()::text,'{}'::jsonb,'B3')
                """, conversation, order);
    }

    /** 종료 Case 하나를 만들어 수집하고 원천 id를 돌려준다. */
    private long collectedSource(String text, Long assignee) throws Exception {
        long conversation = closedCase(1, assignee);
        message(conversation, "CUSTOMER", text, "2026-10-01T10:00:00+09:00");
        collect().andExpect(jsonPath("$.created").value(1));
        return db.queryForObject("SELECT id FROM voc_sources WHERE conversation_id=?", Long.class, conversation);
    }

    private Long orderOf(long conversation) {
        return db.queryForObject("SELECT order_id FROM voc_sources WHERE conversation_id=?", Long.class, conversation);
    }

    private List<Long> observationIds(long source) {
        return db.queryForList("SELECT id FROM voc_observations WHERE source_id=? ORDER BY span_start, id", Long.class, source);
    }

    /** M-41: 저장된 조각 중 quote가 원문 구간과 다른 수. PostgreSQL substring은 문자(코드 포인트) 단위다. */
    private int m41() {
        return db.queryForObject("""
                SELECT count(*) FROM voc_observations o JOIN voc_sources s ON s.id=o.source_id
                WHERE substring(s.original_text FROM o.span_start + 1 FOR o.span_end - o.span_start) <> o.quote
                """, Integer.class);
    }

    /** M-43: 원래 값·교정값·사유·행위자·시각이 모두 남은 교정 비율 */
    private double m43() {
        return db.queryForObject("""
                SELECT avg(CASE WHEN k.subject_type IS NOT NULL AND x.previous_subject_type IS NOT NULL
                                 AND (x.correction_type='DISMISS' OR x.new_subject_type IS NOT NULL)
                                 AND length(trim(x.reason)) > 0 AND x.actor_id IS NOT NULL AND x.created_at IS NOT NULL
                            THEN 1.0 ELSE 0.0 END)
                FROM classification_corrections x JOIN voc_classifications k ON k.observation_id=x.observation_id
                """, Double.class);
    }

    private ResultActions collect() throws Exception {
        return mvc.perform(post("/api/console/voc/collections").header("X-Organization-Id", "1").header("X-Actor-Id", "1")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk());
    }

    private ResultActions extractBatch(Integer limit) throws Exception {
        return mvc.perform(post("/api/console/voc/extractions").header("X-Organization-Id", "1").header("X-Actor-Id", "1")
                .contentType(MediaType.APPLICATION_JSON).content(limit == null ? "{}" : "{\"limit\":" + limit + "}"));
    }

    private ResultActions extractSource(long source) throws Exception {
        return mvc.perform(post("/api/console/voc/sources/" + source + "/extractions")
                .header("X-Organization-Id", "1").header("X-Actor-Id", "1"));
    }

    private ResultActions sourceDetail(long source) throws Exception {
        return mvc.perform(get("/api/console/voc/sources/" + source).header("X-Organization-Id", "1").header("X-Actor-Id", "2"))
                .andExpect(status().isOk());
    }

    private ResultActions listObservations(String query) throws Exception {
        return mvc.perform(get("/api/console/voc/observations?page=0" + query)
                .header("X-Organization-Id", "1").header("X-Actor-Id", "2")).andExpect(status().isOk());
    }

    private ResultActions correct(long actor, long observation, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/console/voc/observations/" + observation + "/corrections")
                .header("X-Organization-Id", "1").header("X-Actor-Id", String.valueOf(actor))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private ResultActions add(long actor, long source, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/console/voc/sources/" + source + "/observations")
                .header("X-Organization-Id", "1").header("X-Actor-Id", String.valueOf(actor))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private ObjectNode response(ObjectNode... observations) {
        ObjectNode body = json.createObjectNode();
        body.put("provider", "fake").put("model", "fake-1").put("promptVersion", "voc-obs-test")
                .put("taxonomyVersion", "voc-taxonomy-v1");
        ArrayNode list = body.putArray("observations");
        for (ObjectNode observation : observations) list.add(observation);
        return body;
    }

    private ObjectNode observation(int start, int end, String quote, String subject, String attribute, String polarity) {
        ObjectNode node = json.createObjectNode();
        node.put("spanStart", start).put("spanEnd", end).put("quote", quote).put("subjectType", subject)
                .put("attribute", attribute).put("polarity", polarity).put("confidence", 0.8);
        return node;
    }
}
