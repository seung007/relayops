package com.relayops.cdp;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** 검토 반영(2026-10-14): 조직 단위 잠금(D8), 요약 입력의 cutoff·asOf, 안전 표현 읽기 전용, 모호 식별자(D10), 자리표시 값 제외(D5·D9), 수집 기록 상태. */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class ReviewFixesIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static Function<Map<String, Object>, JsonNode> vocAnswer = request -> null;
    static final List<Map<String, Object>> SUMMARY_REQUESTS = new java.util.concurrent.CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Fakes {
        @Bean @Primary
        VocAnalyzer fakeVoc() {
            return request -> new VocAnalyzer.Result(vocAnswer.apply(request), null, 1);
        }

        @Bean @Primary
        SummaryAnalyzer fakeSummary() {
            return request -> {
                SUMMARY_REQUESTS.add(request);
                return new SummaryAnalyzer.Result(null, "PROVIDER_FAILURE");
            };
        }
    }

    @Autowired CdpService cdp;
    @Autowired VocService voc;
    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @Autowired com.relayops.summary.CustomerSummaryService summaries;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner'),(5,'Owner')");
        // 5: 대표. 고객 가치는 대표·운영 관리자·마케팅 담당자만 봄(결정사항 D31)
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER'),(1,5,'OWNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
    }

    JsonNode ingest(String body) {
        try {
            return cdp.ingest(1, 1, JSON.readTree(body));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    long reviewSource(String text) {
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"b-%d","products":[{"sku":"F-1","name":"과자","category":"FOOD"}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"김민수"}],
                 "reviews":[{"sourceReviewId":"r-%d","sku":"F-1","sourceCustomerId":"c-1","rating":2,"text":"%s","writtenAt":"2026-02-04T10:00:00+09:00"}]}"""
                .formatted(System.nanoTime(), System.nanoTime(), text));
        return db.queryForObject("SELECT max(id) FROM voc_sources", Long.class);
    }

    static JsonNode answer(String quote, int start) {
        ObjectNode body = JSON.createObjectNode().put("provider", "fake").put("model", "fake").put("promptVersion", "fake")
                .put("taxonomyVersion", "voc-taxonomy-v1");
        body.putArray("observations").addObject().put("spanStart", start).put("spanEnd", start + quote.length()).put("quote", quote)
                .put("subjectType", "PACKAGING").put("attribute", "DAMAGE").put("polarity", "NEGATIVE");
        return body;
    }

    /** 수정 1: 교정은 다른 트랜잭션이 조직 단위 잠금을 잡고 있으면 기다린다(D8). */
    @Test
    void correctionWaitsForOrganizationLock() throws Exception {
        long source = reviewSource("포장이 터져서 왔어요");
        vocAnswer = r -> answer("포장이 터져서 왔어요", 0);
        voc.extractSource(1, 1, source);
        long observation = voc.source(1, 1, source).observations().get(0).id();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement st = holder.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(7001, 1)");
            }
            CompletableFuture<VocService.ObservationView> pending = CompletableFuture.supplyAsync(
                    () -> voc.correct(1, 1, observation, "DISMISS", null, null, null, "의견 아님"));
            Thread.sleep(800);
            assertThat(pending).isNotDone();
            holder.commit();
            assertThat(pending.get(10, TimeUnit.SECONDS).dismissed()).isTrue();
        }
    }

    /** 수정 1: 요약 입력의 교정·파생 축은 cutoff 이하만 본다. */
    @Test
    void currentValuesAtIgnoresCorrectionsAfterCutoff() throws Exception {
        long source = reviewSource("포장이 터져서 왔어요");
        vocAnswer = r -> answer("포장이 터져서 왔어요", 0);
        voc.extractSource(1, 1, source);
        long observation = voc.source(1, 1, source).observations().get(0).id();
        Instant before = db.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
        Thread.sleep(20);
        voc.correct(1, 1, observation, "RELABEL", "PRODUCT", "QUALITY", "NEGATIVE", "상품 문제");
        Map<String, Object> old = db.queryForMap("SELECT v.attribute, v.severity FROM (" + VocService.currentValuesAt(before)
                + " WHERE o.id=?) v", observation);
        Map<String, Object> now = db.queryForMap("SELECT v.attribute, v.severity FROM (" + VocService.CURRENT_VALUES
                + " WHERE o.id=?) v", observation);
        assertThat(old.get("attribute")).isEqualTo("DAMAGE");
        assertThat(old.get("severity")).isEqualTo("MEDIUM");
        assertThat(now.get("attribute")).isEqualTo("QUALITY");
        assertThat(now.get("severity")).isEqualTo("LOW");
    }

    /** 수정 1: 요약 입력의 Case 요약은 asOf 이후에 만든 분석을 쓰지 않는다. */
    @Test
    @SuppressWarnings("unchecked")
    void caseSummaryAfterAsOfIsNotUsed() {
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(900,1,'k','김민지')");
        long caseId = db.queryForObject("INSERT INTO conversations(organization_id,customer_id,subject,status,resolution_outcome) VALUES(1,900,'문의','CLOSED','CONFIRMED_RESOLVED') RETURNING id", Long.class);
        db.update("INSERT INTO conversation_status_history(organization_id,conversation_id,from_status,to_status,reason,actor_type,created_at) VALUES(1,?,'RESOLVED','CLOSED','종료','SYSTEM','2026-02-01T00:00:00Z')", caseId);
        db.update("INSERT INTO ax_analysis_runs(organization_id,conversation_id,provider_run_id,raw_payload,summary,created_at) VALUES(1,?,'p1','{}','이전 요약','2026-01-31T00:00:00Z')", caseId);
        db.update("INSERT INTO ax_analysis_runs(organization_id,conversation_id,provider_run_id,raw_payload,summary,created_at) VALUES(1,?,'p2','{}','나중 요약','2026-03-15T00:00:00Z')", caseId);
        SUMMARY_REQUESTS.clear();
        summaries.run(1, 1, 900, "2026-03-01T00:00:00Z");
        List<Map<String, Object>> cases = (List<Map<String, Object>>) SUMMARY_REQUESTS.get(0).get("cases");
        assertThat(cases).hasSize(1);
        assertThat(cases.get(0).get("summary")).isEqualTo("이전 요약");
    }

    /** 수정 2: 안전 표현 기록은 수집 때 생기고, 목록 조회는 쓰지 않으며 10.8.2 형식이다. */
    @Test
    void safetyFlagsAreRecordedAtIngestionAndListIsReadOnly() {
        reviewSource("먹다가 이물질이 나왔고 배탈이 났어요");
        Integer recorded = db.queryForObject("SELECT count(*) FROM voc_safety_flags", Integer.class);
        assertThat(recorded).isEqualTo(2);
        VocService.SafetyFlagPage first = voc.safetyFlags(1, 1, 0, 1);
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.items()).hasSize(1);
        assertThat(first.items().get(0).expression()).isEqualTo("이물질");
        assertThat(voc.safetyFlags(1, 1, 1, 1).items().get(0).expression()).isEqualTo("배탈");
        assertThat(voc.safetyFlags(1, 1, 5, 1).total()).isEqualTo(2);
        // 조회해도 기록이 늘지 않는다(쓰지 않음)
        db.update("DELETE FROM voc_safety_flag_decisions");
        assertThat(db.queryForObject("SELECT count(*) FROM voc_safety_flags", Integer.class)).isEqualTo(recorded);
    }

    String linkRule(String system, String id) {
        return db.queryForObject("""
                SELECT l.link_rule FROM source_customer_records r JOIN identity_links l ON l.record_id=r.id
                WHERE r.source_system=? AND r.source_customer_id=? ORDER BY l.id DESC LIMIT 1""", String.class, system, id);
    }

    /** 수정 3: 서로 다른 검증 ID 둘이 같은 이메일을 쓰면 모호 식별자가 되고, 이후 그 이메일로는 자동 연결하지 않는다(D10). */
    @Test
    void identifierSharedByTwoVerifiedIdsBecomesAmbiguous() {
        ingest("""
                {"sourceSystem":"CRM","batchKey":"c1","customers":[
                  {"sourceCustomerId":"m-1","recordKind":"MEMBER","displayName":"김엄마","email":"home@example.com"},
                  {"sourceCustomerId":"m-2","recordKind":"MEMBER","displayName":"김아들","email":"home@example.com"}]}""");
        assertThat(linkRule("CRM", "m-2")).isEqualTo("REVIEW_REQUIRED");
        assertThat(db.queryForObject("SELECT count(*) FROM identity_ambiguous_identifiers WHERE identifier_kind='EMAIL'", Integer.class)).isEqualTo(1);
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"o1","customers":[
                  {"sourceCustomerId":"g-1","recordKind":"GUEST","displayName":"김손님","email":"home@example.com"}]}""");
        assertThat(linkRule("COMMERCE", "g-1")).isEqualTo("NEW_PROFILE");
        // 다른 원천의 회원 하나와 같은 이메일은 모호하지 않다(같은 사람일 수 있음)
        ingest("""
                {"sourceSystem":"CRM","batchKey":"c2","customers":[{"sourceCustomerId":"m-9","recordKind":"MEMBER","displayName":"박","email":"solo@example.com"}]}""");
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"o2","customers":[{"sourceCustomerId":"u-9","recordKind":"MEMBER","displayName":"박","email":"solo@example.com"}]}""");
        assertThat(linkRule("COMMERCE", "u-9")).isEqualTo("EMAIL");
        assertThat(db.queryForObject("SELECT count(*) FROM identity_ambiguous_identifiers", Integer.class)).isEqualTo(1);
    }

    /** 수정 4: (d)·(e) 비교에서 기존 레코드의 자리표시 전화·050 번호도 빼고 본다(D5·D9). */
    @Test
    void placeholderValuesAreIgnoredOnBothSidesOfReasonsDAndE() {
        ingest("""
                {"sourceSystem":"CRM","batchKey":"c1","customers":[
                  {"sourceCustomerId":"m-1","recordKind":"MEMBER","displayName":"이","email":"lee@example.com","phone":"0000000000"},
                  {"sourceCustomerId":"m-2","recordKind":"MEMBER","displayName":"최","email":"choi@example.com","phone":"0505-123-4567"}]}""");
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"o1","customers":[
                  {"sourceCustomerId":"u-1","recordKind":"MEMBER","displayName":"이","email":"lee@example.com","phone":"010-1111-2222"},
                  {"sourceCustomerId":"u-2","recordKind":"MEMBER","displayName":"최","email":"choi@example.com","phone":"010-3333-4444"}]}""");
        assertThat(linkRule("COMMERCE", "u-1")).isEqualTo("EMAIL");
        assertThat(linkRule("COMMERCE", "u-2")).isEqualTo("EMAIL");
        // 새 레코드 쪽이 자리표시 이메일이면 (e)의 비교에 쓰지 않는다
        ingest("""
                {"sourceSystem":"CRM","batchKey":"c2","customers":[{"sourceCustomerId":"m-3","recordKind":"MEMBER","displayName":"정","email":"jung@example.com","phone":"010-5555-6666"}]}""");
        ingest("""
                {"sourceSystem":"INTERACTION","batchKey":"i1","customers":[{"sourceCustomerId":"k-3","recordKind":"CONTACT","displayName":"정","email":"test@example.com","phone":"010-5555-6666"}]}""");
        assertThat(linkRule("INTERACTION", "k-3")).isEqualTo("PHONE");
    }

    /** 수정 5: 수집 기록 목록은 lastRun·inputCount를 싣는다. 조건에 맞는 행이 0건이어도 입력 0건과 구분된다(10.8.1). */
    @Test
    @SuppressWarnings("unchecked")
    void ingestionListCarriesLastRunAndInputCount() {
        Map<String, Object> empty = cdp.ingestionRuns(1, 1, null, null, 0, 50);
        assertThat(empty.get("inputCount")).isEqualTo(0L);
        assertThat(empty.get("lastRun")).isNull();
        ingest("""
                {"sourceSystem":"CRM","batchKey":"c1","customers":[{"sourceCustomerId":"m-1","recordKind":"MEMBER","displayName":"이"}]}""");
        Map<String, Object> filtered = cdp.ingestionRuns(1, 1, "COMMERCE", null, 0, 50);
        assertThat((List<?>) filtered.get("items")).isEmpty();
        assertThat(filtered.get("inputCount")).isEqualTo(1L);
        assertThat(((Map<String, Object>) filtered.get("lastRun")).get("status")).isEqualTo("SUCCEEDED");
    }

    long order(long customer, String number, String status, long amount, Instant orderedAt, String fulfillment) {
        Long id = db.queryForObject("INSERT INTO orders(organization_id,customer_id,order_number,status,amount,ordered_at) VALUES(1,?,?,?,?,?) RETURNING id",
                Long.class, customer, number, status, amount, java.sql.Timestamp.from(orderedAt));
        db.update("INSERT INTO payments(order_id,organization_id,status,amount) VALUES(?,1,'PAID',?)", id, amount);
        db.update("INSERT INTO fulfillments(order_id,organization_id,status) VALUES(?,1,?)", id, fulfillment);
        return id;
    }

    /** C(2026-10-14): VIP 기준 충족은 등급(tier)이 아니라 D40 기준(최근 12개월 순결제액 또는 완료 주문)으로 계산한다. */
    @Test
    void vipCriteriaUsesNetPaymentAndCompletedOrdersNotTier() {
        Instant now = Instant.now();
        Instant recent = now.minus(java.time.Duration.ofDays(30));
        db.update("INSERT INTO customers(id,organization_id,external_key,name,tier) VALUES(500,1,'vip-tier','등급만VIP','VIP'),(501,1,'buyer','순결제','STANDARD'),(502,1,'frequent','완료주문','STANDARD')");
        Long[] tierOnly = {500L}, buyer = {501L}, frequent = {502L};
        assertThat(cdp.vipCriteriaMet(1, tierOnly, now)).as("등급 VIP여도 주문이 없으면 미충족").isFalse();
        assertThat(cdp.profile(1, 5, 500L).get("value")).extracting("vipCriteriaMet").isEqualTo(false);

        order(501, "V-1", "PAID", 600_000, recent, "DELIVERED");
        long refunded = order(501, "V-2", "PAID", 500_000, recent, "DELIVERED");
        db.update("UPDATE payments SET status='REFUNDED' WHERE order_id=?", refunded);
        order(501, "V-3", "CANCELED", 900_000, recent, "CANCELED");
        order(501, "V-4", "PAID", 900_000, now.minus(java.time.Duration.ofDays(400)), "DELIVERED");
        long partial = order(501, "V-5", "PAID", 400_000, recent, "DELIVERED");
        db.update("INSERT INTO order_returns(order_id,organization_id,received_at,refunded_at,refund_amount) VALUES(?,1,?,?,100000)",
                partial, java.sql.Timestamp.from(recent), java.sql.Timestamp.from(recent));
        assertThat(cdp.vipCriteriaMet(1, buyer, now)).as("600,000 + (400,000 − 100,000) = 900,000 < 1,000,000").isFalse();
        order(501, "V-6", "PAID", 100_000, recent, "SHIPPED");
        assertThat(cdp.vipCriteriaMet(1, buyer, now)).as("순결제액 1,000,000 이상").isTrue();
        assertThat(cdp.vipCriteriaMet(1, buyer, now.minus(java.time.Duration.ofDays(60)))).as("asOf 전 주문만 센다").isFalse();

        db.update("UPDATE organization_settings SET vip_min_completed_orders=2 WHERE organization_id=1");
        order(502, "F-1", "PAID", 10_000, recent, "DELIVERED");
        order(502, "F-2", "PAID", 10_000, recent, "SHIPPED");
        assertThat(cdp.vipCriteriaMet(1, frequent, now)).as("배송 완료 1건뿐").isFalse();
        long third = order(502, "F-3", "PAID", 10_000, recent, "DELIVERED");
        assertThat(cdp.vipCriteriaMet(1, frequent, now)).as("완료 주문 2건").isTrue();
        db.update("UPDATE payments SET status='REFUNDED' WHERE order_id=?", third);
        assertThat(cdp.vipCriteriaMet(1, frequent, now)).as("환불된 주문은 완료로 세지 않음").isFalse();
        assertThat(db.queryForObject("SELECT tier FROM customers WHERE id=502", String.class)).as("등급은 바꾸지 않음").isEqualTo("STANDARD");
    }

    /** E(2026-10-14) TEST-PLAN 4.5 단계 1 "동시 수집": 같은 사람을 가리키는 두 원천 묶음을 동시에 넣어도 고객이 하나로 이어진다(D8 조직 잠금). */
    @Test
    void concurrentIngestionOfSamePersonCreatesOneCustomer() {
        String crm = """
                {"sourceSystem":"CRM","batchKey":"par-crm","customers":[{"sourceCustomerId":"m-1","recordKind":"MEMBER","displayName":"이동시","email":"same@example.com","phone":"010-5555-1234"}]}""";
        String commerce = """
                {"sourceSystem":"COMMERCE","batchKey":"par-com","customers":[{"sourceCustomerId":"c-9","recordKind":"MEMBER","displayName":"이동시","email":"same@example.com","phone":"010-5555-1234"}]}""";
        for (int round = 0; round < 3; round++) {
            reset();
            String suffix = "-" + round;
            CompletableFuture<JsonNode> a = CompletableFuture.supplyAsync(() -> ingest(crm.replace("par-crm", "par-crm" + suffix)));
            CompletableFuture<JsonNode> b = CompletableFuture.supplyAsync(() -> ingest(commerce.replace("par-com", "par-com" + suffix)));
            CompletableFuture.allOf(a, b).join();
            assertThat(db.queryForObject("SELECT count(DISTINCT customer_id) FROM identity_links", Integer.class))
                    .as("라운드 %d: 두 레코드가 한 고객", round).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM source_customer_records", Integer.class)).isEqualTo(2);
        }
    }
}
