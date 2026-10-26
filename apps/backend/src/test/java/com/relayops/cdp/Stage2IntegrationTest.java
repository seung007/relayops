package com.relayops.cdp;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.ApiException;
import com.relayops.summary.CustomerSummaryService;
import com.relayops.summary.SummaryAnalyzer;
import com.relayops.voc.VocAnalyzer;
import com.relayops.voc.VocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MVP 2~3 구현 단계 2: 원천 4종 수집, AC-VOC-03, 후기 원천의 AC-VOC-01·02·04, 파생 축·교정 상호작용·안전 표현 검토,
 * 고객 누적 요약 AC-VOC-34·35와 36 앞부분(inputChanged). 사용자 1 팀장, 2 상담사, 3 CS/CX 관리자, 4 기획자.
 */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage2IntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static Function<Map<String, Object>, JsonNode> vocAnswer = request -> null;
    static Function<Map<String, Object>, JsonNode> summaryAnswer = request -> null;
    static final List<Map<String, Object>> summaryRequests = new ArrayList<>();

    @TestConfiguration
    static class Fakes {
        @Bean @Primary
        VocAnalyzer fakeVoc() {
            return request -> new VocAnalyzer.Result(vocAnswer.apply(request), null, 1);
        }

        @Bean @Primary
        SummaryAnalyzer fakeSummary() {
            return request -> {
                summaryRequests.add(request);
                return new SummaryAnalyzer.Result(summaryAnswer.apply(request), null);
            };
        }
    }

    @Autowired CdpService cdp;
    @Autowired VocService voc;
    @Autowired CustomerSummaryService summaries;
    @Autowired JdbcTemplate db;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner')");
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
        summaryRequests.clear();
    }

    JsonNode ingest(String body) {
        try {
            return cdp.ingest(1, 1, JSON.readTree(body));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static final String BASE = """
            {"sourceSystem":"COMMERCE","batchKey":"%s",
             "products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"},{"sku":"B-200","name":"미니 블렌더","category":"HOME_APPLIANCE"}],
             "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"김민수","email":"m@example.com","phone":"010-1234-5678"}],
             "orders":[
               {"sourceOrderId":"o-1","sourceCustomerId":"c-1","orderedAt":"2026-02-01T10:00:00+09:00","items":[{"sku":"F-1","quantity":1,"unitPrice":12000}],
                "fulfillment":{"status":"DELIVERED","shippedAt":"2026-02-02T10:00:00+09:00","deliveredAt":"2026-02-03T10:00:00+09:00"}},
               {"sourceOrderId":"o-2","sourceCustomerId":"c-1","orderedAt":"2026-02-04T10:00:00+09:00","items":[{"sku":"B-200","quantity":1,"unitPrice":39000}],
                "cancellation":{"canceledAt":"2026-02-04T12:00:00+09:00","reasonText":"배송이 너무 늦을 것 같아서 취소해요"}},
               {"sourceOrderId":"o-3","sourceCustomerId":"c-1","orderedAt":"2026-02-05T10:00:00+09:00","items":[{"sku":"B-200","quantity":1,"unitPrice":39000}],
                "fulfillment":{"status":"DELIVERED","deliveredAt":"2026-02-06T10:00:00+09:00"},
                "return":{"requestedAt":"2026-02-08T10:00:00+09:00","reasonCode":"DEFECT","reasonText":"전원이 안 켜지고 손을 데였어요"}},
               {"sourceOrderId":"o-4","sourceCustomerId":"c-1","orderedAt":"2026-02-07T10:00:00+09:00","items":[{"sku":"F-1","quantity":1,"unitPrice":12000}],
                "return":{"requestedAt":"2026-02-09T10:00:00+09:00","reasonCode":"CHANGE_OF_MIND"}}],
             "reviews":[
               {"sourceReviewId":"r-1","sourceOrderId":"o-1","sku":"F-1","sourceCustomerId":"c-1","rating":3,"text":"맛은 좋은데 포장이 터져서 왔어요","writtenAt":"2026-02-04T10:00:00+09:00"},
               {"sourceReviewId":"r-2","sourceOrderId":"o-1","sku":"F-1","sourceCustomerId":"c-1","rating":5,"writtenAt":"2026-02-04T11:00:00+09:00"}]}""";

    long source(String recordId) {
        return db.queryForObject("SELECT id FROM voc_sources WHERE source_record_id=?", Long.class, recordId);
    }

    static ObjectNode observation(String quote, int start, String subject, String attribute, String polarity, String severity) {
        ObjectNode node = JSON.createObjectNode().put("spanStart", start).put("spanEnd", start + quote.codePointCount(0, quote.length()))
                .put("quote", quote).put("subjectType", subject).put("attribute", attribute).put("polarity", polarity).put("confidence", 0.9);
        if (severity != null) node.put("severity", severity);
        return node;
    }

    static JsonNode answer(ObjectNode... observations) {
        ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake")
                .put("taxonomyVersion", "voc-taxonomy-v1");
        ArrayNode items = body.putArray("observations");
        for (ObjectNode o : observations) items.add(o);
        return body;
    }

    @Test
    void fourSourceTypesAreIngestedAndEventsOnlyAreContext_AC_VOC_03() {
        JsonNode result = ingest(BASE.formatted("b1"));
        ingest("""
                {"sourceSystem":"INTERACTION","batchKey":"i1",
                 "customers":[{"sourceCustomerId":"i-1","recordKind":"CONTACT","displayName":"김민수","email":"m@example.com"}],
                 "chats":[{"sourceChatId":"ch-1","sourceCustomerId":"i-1","sourceOrderId":"o-1","contactReasonCode":"B1","closedAt":"2026-02-03T18:00:00+09:00",
                   "messages":[{"senderType":"CUSTOMER","body":"언제 와요?","sentAt":"2026-02-03T17:00:00+09:00"},
                               {"senderType":"AGENT","body":"내일 도착합니다","sentAt":"2026-02-03T17:05:00+09:00"},
                               {"senderType":"CUSTOMER","body":"네 감사합니다","sentAt":"2026-02-03T17:06:00+09:00"}]}]}""");
        assertThat(result.path("created").path("vocSources").asInt()).isEqualTo(3);
        assertThat(db.queryForList("SELECT source_type FROM voc_sources ORDER BY source_type", String.class))
                .containsExactly("CANCELLATION_REASON", "PRODUCT_REVIEW", "RETURN_REASON", "SUPPORT_REQUEST");
        // 배송 완료만 있는 o-1, 사유 코드만 있는 o-4 반품, 별점만 있는 r-2는 원천이 아니다
        assertThat(db.queryForObject("SELECT count(*) FROM voc_sources WHERE source_record_id IN ('return:o-4','review:r-2')", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM product_reviews", Integer.class)).isEqualTo(2);
        Map<String, Object> ret = db.queryForMap("SELECT contact_reason_kind, contact_reason_code, product_id FROM voc_sources WHERE source_record_id='return:o-3'");
        assertThat(ret.get("contact_reason_kind")).isEqualTo("RETURN_REASON_CODE");
        assertThat(ret.get("product_id")).isNotNull();
        Map<String, Object> chat = db.queryForMap("SELECT original_text, contact_reason_code, order_id FROM voc_sources WHERE source_record_id='chat:ch-1'");
        assertThat(chat.get("original_text")).isEqualTo("언제 와요?\n\n네 감사합니다");
        assertThat(chat.get("contact_reason_code")).isEqualTo("B1");
        assertThat(chat.get("order_id")).isNotNull();
        long customer = db.queryForObject("SELECT customer_id FROM voc_sources WHERE source_record_id='review:r-1'", Long.class);
        @SuppressWarnings("unchecked") List<Map<String, Object>> cases = (List<Map<String, Object>>) cdp.profile(1, 1, customer).get("cases");
        assertThat(cases).extracting(c -> c.get("origin")).contains("IMPORTED");
    }

    @Test
    void reviewSourceIsCreatedOnce_AC_VOC_01_andSplitAndCorrected_AC_VOC_02_04() {
        ingest(BASE.formatted("b1"));
        JsonNode again = ingest(BASE.formatted("b2"));
        assertThat(again.path("created").path("vocSources").asInt()).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM voc_sources WHERE source_record_id='review:r-1'", Integer.class)).isEqualTo(1);

        long review = source("review:r-1");
        vocAnswer = request -> {
            assertThat(((Map<?, ?>) request.get("context")).get("productName")).isEqualTo("과자 세트");
            assertThat(((Map<?, ?>) request.get("context")).get("rating")).isEqualTo(3);
            return answer(observation("맛은 좋은데", 0, "PRODUCT", "QUALITY", "POSITIVE", null),
                    observation("포장이 터져서 왔어요", 7, "PRODUCT", "QUALITY", "NEGATIVE", null));
        };
        voc.extractSource(1, 1, review);
        List<VocService.ObservationView> items = voc.source(1, 1, review).observations();
        assertThat(items).hasSize(2);
        VocService.ObservationView packaging = items.get(1);
        assertThat(packaging.productId()).isNotNull();
        voc.correct(1, 3, packaging.id(), "RELABEL", "PACKAGING", "DAMAGE", "NEGATIVE", "포장 문제");
        VocService.ObservationView corrected = voc.source(1, 1, review).observations().get(1);
        assertThat(corrected.original().attribute()).isEqualTo("QUALITY");
        assertThat(corrected.current().attribute()).isEqualTo("DAMAGE");
        assertThat(corrected.corrections()).hasSize(1);
        assertThat(corrected.journeyStage()).isEqualTo("DELIVERY");
        assertThat(corrected.severity()).isEqualTo("MEDIUM");
        // 담당 개념이 없는 후기 원천은 상담사가 교정하지 않는다(D26)
        assertThatThrownBy(() -> voc.correct(1, 2, packaging.id(), "DISMISS", null, null, null, "x")).isInstanceOf(ApiException.class);
    }

    @Test
    void severityDerivationRegradeInteractionAndSafetyFlags() {
        ingest(BASE.formatted("b1"));
        long ret = source("return:o-3");
        // AI가 화상 표현을 놓친 경우: 안전 표현 검토에 오른다
        vocAnswer = request -> answer(observation("전원이 안 켜지고", 0, "PRODUCT", "DEFECT", "NEGATIVE", "LOW"));
        voc.extractSource(1, 1, ret);
        VocService.ObservationView defect = voc.source(1, 1, ret).observations().get(0);
        assertThat(defect.severity()).isEqualTo("MEDIUM");  // 기본값 MEDIUM, AI 제안 LOW는 내리지 않음
        assertThat(defect.journeyStage()).isEqualTo("USE");
        assertThat(defect.contactReason()).containsEntry("code", "DEFECT");
        List<VocService.SafetyFlagView> flags = voc.safetyFlags(1, 3, 0, 50).items();
        assertThat(flags).extracting(VocService.SafetyFlagView::expression).contains("데였");
        assertThatThrownBy(() -> voc.safetyFlags(1, 2, 0, 50)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> voc.decideSafetyFlag(1, 2, flags.get(0).id(), "NOT_A_SAFETY_ISSUE", "x")).isInstanceOf(ApiException.class);

        // 사람이 놓친 조각을 CRITICAL 표현으로 추가하면 덮여서 목록에서 빠진다
        voc.addHuman(1, 3, ret, 10, 16, "PRODUCT", "DEFECT", "NEGATIVE", "화상 표현 추가");
        assertThat(voc.safetyFlags(1, 3, 0, 50).items()).isEmpty();

        // REGRADE로 올린 값은 뒤의 RELABEL에도 유지된다(새 파생값보다 낮아지지 않음)
        voc.correct(1, 1, defect.id(), "REGRADE", null, null, null, "HIGH", null, "반복 불량");
        assertThat(voc.source(1, 1, ret).observations().get(0).severity()).isEqualTo("HIGH");
        voc.correct(1, 1, defect.id(), "RELABEL", "PRODUCT", "QUALITY", "NEGATIVE", "품질로");
        VocService.ObservationView after = voc.source(1, 1, ret).observations().get(0);
        assertThat(after.severity()).isEqualTo("HIGH");
        assertThat(after.journeyStage()).isEqualTo("USE");
        voc.correct(1, 1, defect.id(), "DISMISS", null, null, null, "의견 아님");
        assertThatThrownBy(() -> voc.correct(1, 1, defect.id(), "REGRADE", null, null, null, "LOW", null, "x"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("REGRADE_NOT_ALLOWED");
        // 심각도로 거르기
        assertThat(voc.observations(1, 1, new VocService.ObservationFilter(null, null, null, null, false, null, null,
                "RETURN_REASON", null, "CRITICAL", null), 0, 50).items()).hasSize(1);
    }

    @Test
    void customerSummaryOnlyStoresCitationsInsideInput_AC_VOC_34_35_36() throws IOException {
        ingest(BASE.formatted("b1"));
        long customer = db.queryForObject("SELECT customer_id FROM voc_sources WHERE source_record_id='review:r-1'", Long.class);
        vocAnswer = request -> answer(observation("포장이 터져서 왔어요", 7, "PACKAGING", "DAMAGE", "NEGATIVE", null));
        voc.extractSource(1, 1, source("review:r-1"));
        long reviewSource = source("review:r-1");
        String asOf = "2026-03-01T00:00:00+09:00";

        summaryAnswer = request -> line("case:999");
        Map<String, Object> failed = summaries.run(1, 2, customer, asOf);
        assertThat(failed.get("status")).isEqualTo("FAILED");
        assertThat(failed.get("failureReason")).isEqualTo("SUMMARY_CITATION_OUT_OF_INPUT");
        assertThat(((Map<?, ?>) summaries.summary(1, 2, customer).get("result")).get("state")).isEqualTo("NONE");

        summaryAnswer = request -> line("source:" + reviewSource);
        assertThat(summaries.run(1, 2, customer, asOf).get("status")).isEqualTo("SUCCEEDED");
        Map<String, Object> view = summaries.summary(1, 1, customer);
        assertThat(((Map<?, ?>) view.get("result")).get("state")).isEqualTo("HAS_RESULT");
        assertThat(view.get("inputChanged")).isEqualTo(false);
        // 입력에 고객 가치·세그먼트·VIP 기준 충족이 없다
        String sent = JSON.writeValueAsString(summaryRequests.get(summaryRequests.size() - 1));
        assertThat(sent).doesNotContain("value", "segment", "vip", "tier");
        assertThatThrownBy(() -> summaries.summary(1, 4, customer)).isInstanceOf(ApiException.class);

        // 그 고객의 새 Case가 종료되면 inputChanged, 다시 만들면 새 실행이 쌓이고 이전 실행은 그대로
        long caseId = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome)
                VALUES (1, ?, '새 문의', 'CLOSED', 'CONFIRMED_RESOLVED') RETURNING id""", Long.class, customer);
        db.update("INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at) VALUES (1,?,'RESOLVED','CLOSED','종료','SYSTEM','2026-02-20T00:00:00Z')", caseId);
        assertThat(summaries.summary(1, 1, customer).get("inputChanged")).isEqualTo(true);
        summaryAnswer = request -> line("case:" + caseId);
        summaries.run(1, 3, customer, asOf);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_summary_runs WHERE status='SUCCEEDED'", Integer.class)).isEqualTo(2);
        assertThatThrownBy(() -> db.update("UPDATE customer_summary_runs SET failure_reason='x'")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> summaries.run(1, 1, customer, "2999-01-01T00:00:00Z")).isInstanceOf(ApiException.class);
    }

    @Test
    void summaryInputIsCappedAtTwentyCasesAndSixtyObservationsNewestFirst() throws IOException {
        StringBuilder reviews = new StringBuilder();
        for (int r = 0; r < 7; r++) {
            StringBuilder text = new StringBuilder();
            for (int w = 0; w < 9; w++) text.append(w == 0 ? "" : " ").append("포장").append(r).append(w);
            reviews.append(r == 0 ? "" : ",").append("""
                    {"sourceReviewId":"cap-r-%d","sku":"F-1","sourceCustomerId":"cap-1","rating":2,"text":"%s","writtenAt":"2026-02-%02dT10:00:00+09:00"}"""
                    .formatted(r, text, r + 1));
        }
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"cap","products":[{"sku":"F-1","name":"과자 세트","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"cap-1","recordKind":"MEMBER","displayName":"이상한","email":"cap@example.com"}],
                 "reviews":[%s]}""".formatted(reviews));
        long customer = db.queryForObject("SELECT customer_id FROM voc_sources WHERE source_record_id='review:cap-r-0'", Long.class);
        for (long source : db.queryForList("SELECT id FROM voc_sources WHERE source_record_id LIKE 'review:cap-r-%' ORDER BY id", Long.class)) {
            String text = db.queryForObject("SELECT original_text FROM voc_sources WHERE id=?", String.class, source);
            vocAnswer = request -> {
                ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake").put("taxonomyVersion", "voc-taxonomy-v1");
                ArrayNode list = body.putArray("observations");
                for (String word : text.split(" ")) {
                    int start = text.indexOf(word);
                    list.addObject().put("spanStart", start).put("spanEnd", start + word.length()).put("quote", word)
                            .put("subjectType", "PACKAGING").put("attribute", "DAMAGE").put("polarity", "NEGATIVE");
                }
                return body;
            };
            voc.extractSource(1, 1, source);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM voc_observations", Integer.class)).isEqualTo(63);
        for (int c = 0; c < 22; c++) {
            long caseId = db.queryForObject("""
                    INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome)
                    VALUES (1, ?, ?, 'CLOSED', 'CONFIRMED_RESOLVED') RETURNING id""", Long.class, customer, "문의 " + c);
            db.update("INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at) VALUES (1,?,'RESOLVED','CLOSED','종료','SYSTEM',?::timestamptz)",
                    caseId, "2026-02-%02dT00:00:00Z".formatted(c + 1));
        }
        summaryAnswer = request -> line("case:1");
        summaries.run(1, 3, customer, "2026-03-01T00:00:00+09:00");
        Map<String, Object> sent = summaryRequests.get(summaryRequests.size() - 1);
        List<?> cases = (List<?>) sent.get("cases"), observations = (List<?>) sent.get("observations");
        assertThat(cases).as("Case 상한 20").hasSize(20);
        assertThat(observations).as("조각 상한 60").hasSize(60);
        assertThat(((Map<?, ?>) cases.get(0)).get("closedAt").toString()).as("최근 종료 먼저").startsWith("2026-02-22");
        assertThat(((Map<?, ?>) cases.get(cases.size() - 1)).get("closedAt").toString()).as("오래된 2건이 빠짐").startsWith("2026-02-03");
        assertThat(observations).extracting(o -> ((Map<?, ?>) o).get("quote").toString()).as("가장 오래된 원천의 조각 3개가 빠짐")
                .doesNotContain("포장00", "포장01", "포장02");
    }

    static JsonNode line(String citation) {
        ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake");
        for (String field : List.of("situation", "needs", "problems", "actions", "outcomes")) body.putArray(field);
        ((ArrayNode) body.get("problems")).addObject().put("text", "포장 불만").putArray("citations").add(citation);
        return body;
    }

    @Test
    void routingApprovalLegalAndConversationCodeDoNotDependOnSummary_AC_VOC_35() throws IOException {
        Path main = Path.of("src/main/java/com/relayops");
        for (String pkg : List.of("ax", "commerce", "legal", "conversation")) {
            try (Stream<Path> files = Files.walk(main.resolve(pkg))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    assertThat(Files.readString(file)).as(file.toString()).doesNotContain("com.relayops.summary");
                }
            }
        }
    }
}
