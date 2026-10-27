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
 * 비회원 방문자 문의와 FAKE 주문 증명(설계서 2부 7장, 결정 D34, 시험표 "비회원"). 실제 HTTP, 머리글 방문자 토큰만. 주문번호·끝 4자리만으로는 주문 정보 0,
 * 코드 통과 뒤 그 주문 하나만, 존재를 드러내지 않는 같은 응답, 만료·5회 오답 잠금·60초 재전송·1시간 5회, 세션 회전, 다른 방문자·다른 회사 차단, 원문 비저장.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "relayops.visitor.fake-code-visible=true")
@ActiveProfiles({F0Profile.NAME, "crm"})
@Testcontainers
class VisitorOrderProofApiTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String TOKEN = "X-Visitor-Token";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    long orgA;
    long orgB;

    @BeforeEach
    void setUp() {
        orgA = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_A));
        orgB = Long.parseLong(organizationId(db, F0SyntheticSeed.ORGANIZATION_B));
    }

    String order(long org, String number, String phoneMasked) {
        long customer = db.queryForObject("INSERT INTO customers(organization_id, external_key, name, phone_masked) VALUES (?, ?, '합성 주문자', ?) RETURNING id",
                Long.class, org, "guest:" + number + System.nanoTime(), phoneMasked);
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 15000, now()) RETURNING id""",
                Long.class, org, customer, number);
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price) VALUES (?, ?, '합성 수건', 1, 15000)", org, order);
        return number;
    }

    record Visitor(HttpProbe http, String token, String conversation) {
        HttpProbe.Reply get() {
            return http.get("/api/customer/visitor-conversations/" + conversation, TOKEN, token);
        }

        HttpProbe.Reply post(String suffix, Object body) {
            return http.post("/api/customer/visitor-conversations/" + conversation + suffix, body, TOKEN, token);
        }

        Visitor with(String newToken) {
            return new Visitor(http, newToken, conversation);
        }
    }

    Visitor visitor(long org) {
        HttpProbe http = new HttpProbe(port);
        HttpProbe.Reply started = http.post("/api/customer/visitor-conversations",
                Map.of("organizationId", Long.toString(org), "subject", "배송 문의", "message", "주문한 수건이 언제 오나요?"));
        assertThat(started.status()).isEqualTo(201);
        return new Visitor(http, started.json().get("visitorToken").asText(), started.json().get("conversationId").asText());
    }

    @Test
    void aVisitorAsksWithoutIdentityAndSeesAnOrderOnlyAfterTheCode() {
        String number = order(orgA, "FU-V-1001", "010-****-5678");
        order(orgA, "FU-V-1002", "010-****-5678");
        Visitor v = visitor(orgA);
        JsonNode first = v.get().json();
        assertThat(first.get("messages").get(0).get("body").asText()).contains("수건");
        assertThat(first.get("verifiedOrders").size()).as("확인 전 주문 정보 0").isZero();
        assertThat(v.post("/messages", Map.of("body", "주문번호는 FU-V-1001이에요")).status()).isEqualTo(201);
        assertThat(v.get().json().get("verifiedOrders").size()).as("주문번호를 말해도 주문 정보 0").isZero();
        Map<String, Object> customer = db.queryForMap("SELECT c.name, c.automation_excluded, c.external_key FROM customers c JOIN conversations v ON v.customer_id = c.id WHERE v.id = ?",
                Long.parseLong(v.conversation()));
        assertThat(customer).containsEntry("name", "방문자").containsEntry("automation_excluded", true);
        assertThat((String) customer.get("external_key")).startsWith("visitor:");

        HttpProbe.Reply challenged = v.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "5678"));
        assertThat(challenged.status()).isEqualTo(202);
        String code = challenged.json().get("delivery").get("fakeInboxCode").asText();
        assertThat(code).matches("\\d{8}");
        assertThat(v.get().json().get("verifiedOrders").size()).as("끝 4자리가 맞아도 코드 전에는 0").isZero();
        String challengeId = challenged.json().get("challengeId").asText();
        Map<String, Object> stored = db.queryForMap("SELECT * FROM order_verification_challenges WHERE id = ?", Long.parseLong(challengeId));
        assertThat(stored.values().stream().map(String::valueOf).toList()).as("코드·주문번호·끝 4자리 원문 없음")
                .noneMatch(value -> value.contains(code) || value.contains(number) || value.equals("5678"));

        String wrong = code.equals("00000000") ? "11111111" : "00000000";
        HttpProbe.Reply miss = v.post("/order-check/verify", Map.of("challengeId", challengeId, "code", wrong));
        assertThat(miss.status()).isEqualTo(422);
        assertThat(miss.json().get("remainingAttempts").asInt()).isEqualTo(4);
        HttpProbe.Reply ok = v.post("/order-check/verify", Map.of("challengeId", challengeId, "code", code));
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.json().get("order").get("orderNumber").asText()).isEqualTo(number);
        String rotated = ok.json().get("visitorToken").asText();
        assertThat(rotated).isNotEqualTo(v.token());
        assertThat(v.get().status()).as("옛 토큰은 폐기").isEqualTo(401);
        Visitor now = v.with(rotated);
        JsonNode after = now.get().json();
        assertThat(after.get("verifiedOrders").size()).as("증명한 주문 하나만(같은 고객의 다른 주문 제외)").isEqualTo(1);
        assertThat(after.get("verifiedOrders").get(0).get("items").get(0).get("name").asText()).isEqualTo("합성 수건");
        assertThat(now.post("/order-check/verify", Map.of("challengeId", challengeId, "code", code)).status()).as("1회 사용").isEqualTo(404);

        // 다른 방문자·다른 회사·토큰 없음
        Visitor other = visitor(orgA);
        assertThat(other.http().get("/api/customer/visitor-conversations/" + v.conversation(), TOKEN, other.token()).status()).isEqualTo(404);
        assertThat(new HttpProbe(port).get("/api/customer/visitor-conversations/" + v.conversation()).status()).isEqualTo(401);
        assertThat(other.http().post("/api/customer/visitor-conversations", Map.of("organizationId", Long.toString(orgB), "subject", "다른 회사", "message", "질문"),
                TOKEN, other.token()).status()).as("토큰 회사와 다른 회사").isEqualTo(404);
        db.update("UPDATE customer_order_claims SET issued_at = issued_at - interval '1 hour', expires_at = issued_at - interval '30 minutes' WHERE session_id IN (SELECT id FROM visitor_sessions WHERE token_hash IS NOT NULL)");
        assertThat(now.get().json().get("verifiedOrders").size()).as("열람 권한 만료").isZero();
    }

    @Test
    void wrongLast4OrUnknownOrdersLookTheSameAndNeverVerify() {
        String number = order(orgA, "FU-V-2001", "010-****-1111");
        String otherCompany = order(orgB, "FU-V-2002", "010-****-2222");
        Visitor v = visitor(orgA);
        for (Map<String, Object> body : List.of(Map.<String, Object>of("orderNumber", number, "phoneLast4", "9999"),
                Map.<String, Object>of("orderNumber", "FU-V-NONE", "phoneLast4", "1111"),
                Map.<String, Object>of("orderNumber", otherCompany, "phoneLast4", "2222"))) {
            HttpProbe.Reply challenged = v.post("/order-check/challenges", body);
            assertThat(challenged.status()).as("후보가 없어도 같은 응답 %s", body).isEqualTo(202);
            assertThat(challenged.json().fieldNames()).toIterable().containsExactly("challengeId", "expiresAt", "delivery");
            String code = challenged.json().get("delivery").get("fakeInboxCode").asText();
            HttpProbe.Reply verified = v.post("/order-check/verify", Map.of("challengeId", challenged.json().get("challengeId").asText(), "code", code));
            assertThat(verified.status()).as("주문 없는 도전은 코드가 맞아도 실패").isEqualTo(422);
        }
        assertThat(v.get().json().get("verifiedOrders").size()).isZero();
    }

    @Test
    void codesExpireAndFiveMissesLockWhileResendAndHourlyLimitsHold() {
        String number = order(orgA, "FU-V-3001", "010-****-3333");
        Visitor v = visitor(orgA);
        HttpProbe.Reply first = v.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "3333"));
        assertThat(v.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "3333")).status()).as("60초 안 재전송").isEqualTo(429);
        String id = first.json().get("challengeId").asText();
        db.update("UPDATE order_verification_challenges SET expires_at = now() - interval '1 second' WHERE id = ?", Long.parseLong(id));
        assertThat(v.post("/order-check/verify", Map.of("challengeId", id, "code", first.json().get("delivery").get("fakeInboxCode").asText())).status())
                .as("5분 만료").isEqualTo(410);

        db.update("UPDATE order_verification_challenges SET created_at = created_at - interval '2 minutes' WHERE id = ?", Long.parseLong(id));
        HttpProbe.Reply second = v.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "3333"));
        assertThat(second.status()).isEqualTo(202);
        String secondId = second.json().get("challengeId").asText();
        String code = second.json().get("delivery").get("fakeInboxCode").asText();
        String wrong = code.equals("00000000") ? "11111111" : "00000000";
        int last = 0;
        for (int i = 0; i < 5; i++) last = v.post("/order-check/verify", Map.of("challengeId", secondId, "code", wrong)).status();
        assertThat(last).as("다섯 번째 오답이면 폐기·잠금").isEqualTo(429);
        assertThat(v.post("/order-check/verify", Map.of("challengeId", secondId, "code", code)).status()).as("폐기된 도전은 맞는 코드도 안 됨").isEqualTo(409);
        db.update("UPDATE order_verification_challenges SET created_at = created_at - interval '2 minutes'");
        HttpProbe.Reply locked = v.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "3333"));
        assertThat(locked.status()).isEqualTo(429);
        assertThat(locked.json().get("code").asText()).isEqualTo("LOCKED");
        Visitor fresh = visitor(orgA);
        assertThat(fresh.post("/order-check/challenges", Map.of("orderNumber", number, "phoneLast4", "3333")).json().get("code").asText())
                .as("새 세션으로도 같은 주문 잠금 우회 불가").isEqualTo("LOCKED");

        // 1시간 5회: 잠금이 풀린 뒤에도 같은 주문번호의 도전이 이미 5번이면 거절
        db.update("UPDATE order_verification_challenges SET closed_at = ? WHERE status = 'FAILED'", Timestamp.from(Instant.now().minus(Duration.ofMinutes(20))));
        String other = order(orgA, "FU-V-3002", "010-****-4444");
        Visitor many = visitor(orgA);
        for (int i = 0; i < 5; i++) {
            assertThat(many.post("/order-check/challenges", Map.of("orderNumber", other, "phoneLast4", "4444")).status()).isEqualTo(202);
            db.update("UPDATE order_verification_challenges SET created_at = created_at - interval '61 seconds' WHERE session_id = (SELECT session_id FROM order_verification_challenges ORDER BY id DESC LIMIT 1)");
        }
        HttpProbe.Reply tooMany = many.post("/order-check/challenges", Map.of("orderNumber", other, "phoneLast4", "4444"));
        assertThat(tooMany.status()).isEqualTo(429);
        assertThat(tooMany.json().get("code").asText()).isEqualTo("TOO_MANY_CHALLENGES");
    }
}
