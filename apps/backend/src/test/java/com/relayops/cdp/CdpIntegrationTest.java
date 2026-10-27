package com.relayops.cdp;

import com.relayops.support.LegacyCxManagerFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.ApiException;
import com.relayops.conversation.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MVP 2~3 구현 단계 1: 수집과 고객 식별 연결 (CONTRACTS 10.1·10.8.3, DOMAIN 10-4).
 * AC-VOC-05(수용 위험 예외 포함)·20·21·33과 AC-VOC-24의 권한 부분. 사용자 1 팀장, 2 상담사, 3 CS/CX 관리자, 4 기획자.
 */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false", "relayops.ai.enabled=false"})
@Testcontainers
class CdpIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired CdpService cdp;
    @Autowired ConversationService conversations;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner'),(5,'Owner')");
        // 5: 대표. 고객 가치는 대표·운영 관리자·마케팅 담당자만 봄(결정사항 D31)
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER'),(1,5,'OWNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'demo-customer-1','김민지')");
        db.execute("SELECT setval(pg_get_serial_sequence('customers','id'), 1)");
    }

    JsonNode ingest(String body) {
        try {
            return cdp.ingest(1, 1, json.readTree(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String crm(String batch, String customers) {
        return """
                {"sourceSystem":"CRM","batchKey":"%s","customers":[%s]}""".formatted(batch, customers);
    }

    static String member(String id, String name, String email, String phone) {
        return """
                {"sourceCustomerId":"%s","recordKind":"MEMBER","displayName":"%s","email":%s,"phone":%s}"""
                .formatted(id, name, email == null ? "null" : "\"" + email + "\"", phone == null ? "null" : "\"" + phone + "\"");
    }

    List<Map<String, Object>> records() {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) cdp.identityRecords(1, 1, null, null, 0, 200).get("items");
        return items;
    }

    Map<String, Object> record(String sourceSystem, String sourceId) {
        return records().stream().filter(r -> sourceSystem.equals(r.get("sourceSystem")) && sourceId.equals(r.get("sourceCustomerId")))
                .findFirst().orElseThrow();
    }

    @Test
    void rawContactValuesAreNeverStored() {
        ingest(crm("b1", member("m-1", "김민수", "Min.Su@Example.com ", "010-1234-5678")));
        Map<String, Object> row = db.queryForMap("SELECT * FROM source_customer_records");
        assertThat(row.get("masked_name")).isEqualTo("김*수");
        assertThat(row.get("masked_email")).isEqualTo("m*@example.com");
        assertThat(row.get("masked_phone")).isEqualTo("010-****-5678");
        assertThat(row.values().stream().map(String::valueOf)).noneMatch(v -> v.contains("min.su") || v.contains("12345678") || v.contains("김민수"));
        assertThat(db.queryForObject("SELECT name FROM customers WHERE external_key='CRM:m-1'", String.class)).isEqualTo("김*수");
    }

    @Test
    void sharedEmailWithDifferentPhonesGoesToReview_AC_VOC_05() {
        ingest(crm("b1", member("m-1", "김엄마", "family@example.com", "010-1111-1111")));
        JsonNode result = ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"g-1","recordKind":"MEMBER",
                 "displayName":"김딸","email":"family@example.com","phone":"010-2222-2222"}]}""");
        assertThat(result.path("identity").path("reviewRequired").asInt()).isEqualTo(1);
        Map<String, Object> pending = record("COMMERCE", "g-1");
        assertThat(pending.get("linkStatus")).isEqualTo("REVIEW_REQUIRED");
        Map<String, Object> reviews = cdp.identityReviews(1, 3, "PENDING", 0, 50);
        @SuppressWarnings("unchecked") List<Map<String, Object>> groups = (List<Map<String, Object>>) reviews.get("items");
        assertThat(groups).hasSize(1);
        @SuppressWarnings("unchecked") Map<String, Object> rec = ((List<Map<String, Object>>) groups.get(0).get("records")).get(0);
        assertThat(rec.get("conflictReasons").toString()).contains("d");
        assertThat(reviews.get("inputCount")).isEqualTo(1L);
        assertThat(reviews.get("lastRun")).isNotNull();
    }

    @Test
    void emailMatchWithMissingPhoneLinksAutomaticallyAsAcceptedRisk() {
        ingest(crm("b1", member("m-1", "김민수", "shared@example.com", null)));
        JsonNode result = ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"u-9","recordKind":"MEMBER",
                 "displayName":"김민수","email":"shared@example.com","phone":"010-3333-3333"}]}""");
        assertThat(result.path("identity").path("matched").asInt()).isEqualTo(1);
        long customer = ((Number) record("CRM", "m-1").get("customerId")).longValue();
        Map<String, Object> profile = cdp.profile(1, 1, customer);
        @SuppressWarnings("unchecked") List<Map<String, Object>> sources = (List<Map<String, Object>>) profile.get("sourceRecords");
        assertThat(sources).extracting(s -> s.get("linkEvidence")).contains("EMAIL_ONLY");
    }

    @Test
    void sameCrmMembersAreNotMerged_reasonC_and_phoneOnlyWithDifferentEmail_reasonE() {
        ingest(crm("b1", member("m-1", "김엄마", "mom@example.com", "010-4444-4444")));
        ingest(crm("b2", member("m-2", "김아들", "mom@example.com", null)));
        assertThat(record("CRM", "m-2").get("linkStatus")).isEqualTo("REVIEW_REQUIRED");
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"k-1","recordKind":"MEMBER",
                 "displayName":"김자녀","email":"kid@example.com","phone":"010-4444-4444"}]}""");
        assertThat(record("COMMERCE", "k-1").get("linkStatus")).isEqualTo("REVIEW_REQUIRED");
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> reviewRecord(String sourceCustomerId) {
        for (Map<String, Object> g : (List<Map<String, Object>>) cdp.identityReviews(1, 3, "PENDING", 0, 50).get("items")) {
            for (Map<String, Object> r : (List<Map<String, Object>>) g.get("records")) {
                if (sourceCustomerId.equals(r.get("sourceCustomerId"))) return r;
            }
        }
        throw new AssertionError("검토 대기 레코드 없음: " + sourceCustomerId);
    }

    @Test
    void emailAndPhonePointingToDifferentCustomersIsReasonB_thenSharedPhoneIsReasonA() {
        ingest(crm("b1", member("m-1", "김하나", "one@example.com", null)));
        ingest(crm("b2", member("m-2", "김두울", null, "010-7777-7777")));
        long a = ((Number) record("CRM", "m-1").get("customerId")).longValue();
        long b = ((Number) record("CRM", "m-2").get("customerId")).longValue();
        assertThat(a).isNotEqualTo(b);
        // (b) 이메일은 A, 전화는 B를 가리킴
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"k-1","recordKind":"MEMBER",
                 "displayName":"김셋","email":"one@example.com","phone":"010-7777-7777"}]}""");
        Map<String, Object> first = reviewRecord("k-1");
        assertThat(first.get("conflictReasons").toString()).contains("b");
        // 사람이 A로 결정하면 전화 P가 A(k-1)와 B(m-2) 두 고객에 있게 된다 → 그 전화만 가진 새 레코드는 (a)
        cdp.decide(1, 3, ((Number) first.get("recordId")).longValue(), "SAME_CUSTOMER", a, "주문자 확인");
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c2","customers":[{"sourceCustomerId":"k-2","recordKind":"GUEST",
                 "displayName":"김넷","phone":"010-7777-7777"}]}""");
        Map<String, Object> second = reviewRecord("k-2");
        assertThat(second.get("conflictReasons").toString()).contains("a");
        assertThat(second.get("candidateCustomerIds").toString()).contains(String.valueOf(a)).contains(String.valueOf(b));
    }

    @Test
    void sameCustomerDecisionAddsAliasOnlyAndProfileShowsBoth_AC_VOC_20() {
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c0","products":[{"sku":"B-200","name":"미니 블렌더","category":"HOME_APPLIANCE","unitCost":21000,"listPrice":39000}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"박공용","email":"home@example.com","phone":"010-5555-5555"}],
                 "orders":[{"sourceOrderId":"o-1","sourceCustomerId":"c-1","orderedAt":"2026-02-03T10:00:00+09:00",
                   "items":[{"sku":"B-200","quantity":1,"unitPrice":39000}],"payment":{"amount":39000},
                   "fulfillment":{"status":"DELIVERED","shippedAt":"2026-02-04T10:00:00+09:00","deliveredAt":"2026-02-05T10:00:00+09:00"}}]}""");
        ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"c-2","recordKind":"MEMBER","displayName":"박가족","email":"home@example.com","phone":"010-6666-6666"}],
                 "orders":[{"sourceOrderId":"o-2","sourceCustomerId":"c-2","orderedAt":"2026-02-10T10:00:00+09:00",
                   "items":[{"sku":"B-200","quantity":1,"unitPrice":39000}],"payment":{"amount":39000}}]}""");
        Map<String, Object> pending = record("COMMERCE", "c-2");
        assertThat(pending.get("linkStatus")).isEqualTo("REVIEW_REQUIRED");
        long target = ((Number) record("COMMERCE", "c-1").get("customerId")).longValue();
        long recordId = ((Number) pending.get("recordId")).longValue();
        Map<Long, Long> ordersBefore = orderOwners();

        assertThatThrownBy(() -> cdp.decide(1, 2, recordId, "SAME_CUSTOMER", target, "가족 공용"))
                .isInstanceOf(ApiException.class).hasMessageContaining("팀장·CS/CX");
        assertThatThrownBy(() -> cdp.decide(1, 3, recordId, "SAME_CUSTOMER", null, "가족 공용"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("TARGET_CUSTOMER_REQUIRED");
        Map<String, Object> decided = cdp.decide(1, 3, recordId, "SAME_CUSTOMER", target, "같은 가구 확인");
        assertThat(decided.get("linkRule")).isEqualTo("MANUAL");
        assertThatThrownBy(() -> cdp.decide(1, 3, recordId, "SEPARATE", null, "다시"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo("IDENTITY_RECORD_NOT_PENDING");

        assertThat(orderOwners()).isEqualTo(ordersBefore);
        assertThat(db.queryForObject("SELECT count(*) FROM customer_aliases", Integer.class)).isEqualTo(1);
        Map<String, Object> profile = cdp.profile(1, 1, target);
        assertThat((List<?>) profile.get("sourceRecords")).hasSize(2);
        assertThat((List<?>) profile.get("orders")).hasSize(2);
        long alias = db.queryForObject("SELECT alias_customer_id FROM customer_aliases", Long.class);
        assertThat(cdp.profile(1, 1, alias).get("redirectedFrom")).isEqualTo(alias);
        assertThat(db.queryForObject("SELECT delivered_at IS NOT NULL FROM fulfillments f JOIN orders o ON o.id=f.order_id WHERE o.source_order_id='o-1'", Boolean.class)).isTrue();
        // 고객 가치·세그먼트·VIP 기준 충족은 대표·운영 관리자·마케팅 담당자만(D31): 상담사·팀장에게는 칸이 없음
        assertThat(cdp.profile(1, 2, target)).doesNotContainKey("value");
        assertThat(cdp.profile(1, 1, target)).as("팀장").doesNotContainKey("value");
        assertThat(cdp.profile(1, 5, target)).as("대표").containsKey("value");
        assertThatThrownBy(() -> cdp.profile(1, 4, target)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> db.update("UPDATE customer_aliases SET reason='x'")).hasMessageContaining("append-only");
        // 합친 뒤에도 고객 화면은 원래 고객 번호로 본인 것만 본다(출력물 설계 S2 시험)
        db.update("INSERT INTO conversations(organization_id, customer_id, subject) VALUES (1, ?, '대상 고객 문의')", target);
        assertThat(conversations.customerBootstrap(1, alias).conversations()).isEmpty();
        assertThat(conversations.customerBootstrap(1, target).conversations()).hasSize(1);
    }

    Map<Long, Long> orderOwners() {
        Map<Long, Long> owners = new java.util.TreeMap<>();
        db.query("SELECT id, customer_id FROM orders ORDER BY id", rs -> { owners.put(rs.getLong(1), rs.getLong(2)); });
        return owners;
    }

    @Test
    void reingestingOrShufflingBatchCreatesNothingAndKeepsIdentity_AC_VOC_21() {
        String customers = String.join(",",
                member("m-3", "이하나", "one@example.com", "010-1000-0001"),
                member("m-1", "최둘", "two@example.com", "010-1000-0002"),
                member("m-2", "정셋", "two@example.com", "010-1000-0003"));
        ingest(crm("b1", customers));
        List<Map<String, Object>> first = records();
        assertThatThrownBy(() -> ingest(crm("b1", customers))).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("INGESTION_BATCH_DUPLICATE");
        String shuffled = String.join(",",
                member("m-2", "정셋", "two@example.com", "010-1000-0003"),
                member("m-3", "이하나", "one@example.com", "010-1000-0001"),
                member("m-1", "최둘", "two@example.com", "010-1000-0002"));
        JsonNode again = ingest(crm("b2", shuffled));
        assertThat(again.path("created").path("customers").asInt()).isZero();
        assertThat(again.path("duplicates").path("customers").asInt()).isEqualTo(3);
        assertThat(records()).isEqualTo(first);
        // 묶음 안 순서가 달라도 같은 결과: 빈 상태에서 섞은 순서로 다시 받는다
        reset();
        ingest(crm("b9", shuffled));
        assertThat(records()).extracting(r -> r.get("sourceCustomerId") + ":" + r.get("linkStatus"))
                .isEqualTo(first.stream().map(r -> r.get("sourceCustomerId") + ":" + r.get("linkStatus")).toList());
        Map<String, Object> runs = cdp.ingestionRuns(1, 1, "CRM", "b9", 0, 50);
        assertThat(runs.get("total")).isEqualTo(1L);
        long runId = ((JsonNode) ((List<?>) runs.get("items")).get(0)).path("runId").asLong();
        assertThat(cdp.ingestionRun(1, 1, runId).path("rejected").isArray()).isTrue();
        assertThatThrownBy(() -> cdp.ingestionRuns(1, 3, null, null, 0, 50)).isInstanceOf(ApiException.class);
    }

    @Test
    void returnWithRefundButNoReceivedAtIsRejectedAlone_AC_VOC_33() {
        JsonNode result = ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","products":[{"sku":"S-1","name":"셔츠","category":"APPAREL"}],
                 "customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"홍길동","email":"h@example.com"}],
                 "orders":[
                  {"sourceOrderId":"o-1","sourceCustomerId":"c-1","orderedAt":"2026-01-01T10:00:00+09:00","items":[{"sku":"S-1","quantity":1,"unitPrice":20000}],
                   "return":{"requestedAt":"2026-01-05T10:00:00+09:00","reasonCode":"SIZE","refundedAt":"2026-01-08T10:00:00+09:00","refundAmount":20000}},
                  {"sourceOrderId":"o-2","sourceCustomerId":"c-1","orderedAt":"2026-01-02T10:00:00+09:00","items":[{"sku":"S-1","quantity":1,"unitPrice":20000}],
                   "return":{"requestedAt":"2026-01-05T10:00:00+09:00","reasonCode":"DEFECT","receivedAt":"2026-01-06T10:00:00+09:00","refundedAt":"2026-01-08T10:00:00+09:00","refundAmount":20000}}]}""");
        assertThat(result.path("created").path("orders").asInt()).isEqualTo(1);
        assertThat(result.path("rejected").toString()).contains("RETURN_RECEIVED_AT_REQUIRED").contains("o-1");
        // MVP 1 규칙(환불 시각이 있으면 도착일 필수)은 그대로다
        assertThatThrownBy(() -> db.update("UPDATE order_returns SET received_at=NULL")).isNotNull();
        assertThat(db.queryForObject("SELECT return_product_id IS NOT NULL FROM order_returns", Boolean.class)).isTrue();
    }

    @Test
    void verifiedLinkTargetMissingIsRejected() {
        JsonNode result = ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c1","customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"홍","verifiedLinks":[{"sourceSystem":"CRM","sourceCustomerId":"m-404"}]}]}""");
        assertThat(result.path("rejected").toString()).contains("VERIFIED_LINK_TARGET_MISSING");
        ingest(crm("b1", member("m-404", "홍길동", null, null)));
        JsonNode retry = ingest("""
                {"sourceSystem":"COMMERCE","batchKey":"c2","customers":[{"sourceCustomerId":"c-1","recordKind":"MEMBER","displayName":"홍","verifiedLinks":[{"sourceSystem":"CRM","sourceCustomerId":"m-404"}]}]}""");
        assertThat(retry.path("identity").path("matched").asInt()).isEqualTo(1);
        assertThat(record("COMMERCE", "c-1").get("linkRule")).isEqualTo("SOURCE_ID");
    }

    @Test
    void interactionRecordWithRelayOpsKeyLinksToExistingCustomer_D12() {
        ingest("""
                {"sourceSystem":"INTERACTION","batchKey":"i1","customers":[{"sourceCustomerId":"demo-customer-1","recordKind":"CONTACT","displayName":"김민지"}]}""");
        assertThat(record("INTERACTION", "demo-customer-1").get("customerId")).isEqualTo(1L);
        assertThat(cdp.customers(1, 1, "김*지", 0, 50).get("total")).isEqualTo(1L);
    }

    @Test
    void plannerCannotReadCasesOrKpisButSeesMembers_AC_VOC_24() {
        assertThat(conversations.consoleBootstrap(1, 4, ConversationService.QueueKey.ALL, null).conversations()).isEmpty();
        assertThatThrownBy(() -> conversations.queues(1, 4)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> cdp.ingest(1, 4, json.createObjectNode())).isInstanceOf(ApiException.class);
        assertThat(cdp.members(1, 4)).extracting(CdpService.MemberView::role).contains("CX_MANAGER", "PLANNER");
    }
}
