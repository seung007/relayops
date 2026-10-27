package com.relayops.value;

import com.relayops.support.LegacyCxManagerFixture;
import com.relayops.api.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 구현 단계 4 고객 가치(설계 v6 D34~D36·D39·D40, AC-VOC-15·22). 예측 CLV는 보류. */
@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false"})
@Testcontainers
class Stage4IntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired CustomerValueService values;
    @Autowired JdbcTemplate db;
    int seq;

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results,products,cdp_ingestion_runs RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'CX'),(4,'Planner'),(5,'Owner')");
        // 5: 대표. 고객 가치는 대표·운영 관리자·마케팅 담당자만 봄(결정사항 D31)
        db.update("INSERT INTO organization_members(organization_id,user_id,role) VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(1,4,'PLANNER'),(1,5,'OWNER')");
        LegacyCxManagerFixture.restore(db, 1, 3);
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(601,1,'a','가'),(602,1,'b','나'),(603,1,'c','다')");
    }

    static Instant daysAgo(int d) {
        return Instant.now().minus(Duration.ofDays(d));
    }

    long order(long customer, String status, long amount, Long unitCost, int orderedDaysAgo, Integer deliveredDaysAgo) {
        Long id = db.queryForObject("INSERT INTO orders(organization_id,customer_id,order_number,status,amount,ordered_at,canceled_at) VALUES(1,?,?,?,?,?,?) RETURNING id",
                Long.class, customer, "N-" + (++seq), status, amount, Timestamp.from(daysAgo(orderedDaysAgo)),
                "CANCELED".equals(status) ? Timestamp.from(daysAgo(orderedDaysAgo - 1)) : null);
        db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price,unit_cost) VALUES(1,?,'상품',1,?,?)", id, amount, unitCost);
        db.update("INSERT INTO payments(order_id,organization_id,status,amount) VALUES(?,1,'PAID',?)", id, amount);
        db.update("INSERT INTO fulfillments(order_id,organization_id,status,delivered_at) VALUES(?,1,?,?)", id,
                deliveredDaysAgo == null ? "READY" : "DELIVERED", deliveredDaysAgo == null ? null : Timestamp.from(daysAgo(deliveredDaysAgo)));
        return id;
    }

    void refund(long order, String reason, long amount, int daysAgo) {
        db.update("INSERT INTO order_returns(order_id,organization_id,received_at,refunded_at,reason_code,refund_amount) VALUES(?,1,?,?,?,?)",
                order, Timestamp.from(daysAgo(daysAgo)), Timestamp.from(daysAgo(daysAgo)), reason, amount);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> snapshot(long runId, long customer) {
        return ((List<Map<String, Object>>) values.snapshots(1, 5, runId, 0, 200).get("items")).stream()
                .filter(m -> ((Number) m.get("customerId")).longValue() == customer).findFirst().orElseThrow();
    }

    @Test
    void observedValueFollowsD35_andSegmentsFollowD39() {
        order(601, "PAID", 100_000, 40_000L, 100, 95);                       // 완료, 공헌 60,000
        refund(order(601, "PAID", 50_000, 20_000L, 80, 75), "CHANGE_OF_MIND", 50_000, 70); // 회수: 매출 0, 원가 0
        refund(order(601, "PAID", 30_000, 10_000L, 60, 55), "DEFECT", 30_000, 50);         // 회수 불가: 매출 0, 원가 10,000
        order(601, "CANCELED", 70_000, 30_000L, 40, null);                    // 취소: 0
        order(601, "PAID", 20_000, null, 30, null);                           // 원가 없음
        order(602, "PAID", 10_000, 5_000L, 10, 5);                            // 첫 주문 90일 안 → NEW
        order(603, "PAID", 10_000, 1_000L, 200, 198);
        order(603, "PAID", 10_000, 1_000L, 170, 168);                         // 간격 30일, 마지막 170일 전 → AT_RISK

        Map<String, Object> run = values.run(1, 1, Instant.now().toString(), null);
        long runId = ((Number) run.get("runId")).longValue();
        assertThat(run.get("costMissingOrders")).isEqualTo(1);
        Map<String, Object> a = snapshot(runId, 601);
        assertThat(a.get("revenue")).isEqualTo(120_000L);
        assertThat(a.get("cost")).isEqualTo(50_000L);
        assertThat(a.get("contribution")).isEqualTo(70_000L);
        assertThat(a.get("completedOrders")).isEqualTo(1);
        assertThat(a.get("costMissingOrders")).isEqualTo(1);
        assertThat(snapshot(runId, 602).get("segments")).isEqualTo(List.of("NEW"));
        assertThat(snapshot(runId, 603).get("segments")).isEqualTo(List.of("AT_RISK"));
        assertThat(a.get("segments")).isEqualTo(List.of("HIGH_VALUE"));

        assertThatThrownBy(() -> values.latest(1, 2)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> values.run(1, 3, Instant.now().toString(), null)).isInstanceOf(ApiException.class);
        assertThat(values.latest(1, 5).get("result")).extracting("state").isEqualTo("HAS_RESULT");
        // 대표·운영 관리자·마케팅 담당자 외에는 결과를 읽지 못함(D31): 팀장·기획 담당자도 거절
        assertThatThrownBy(() -> values.latest(1, 1)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> values.latest(1, 4)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> db.update("UPDATE customer_value_snapshots SET cost=0")).hasMessageContaining("append-only");
    }

    @Test
    void atRiskStartsAfterSixtyDaysWhenTwiceMedianGapIsShorter_D39() {
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(604,1,'d','라'),(605,1,'e','마')");
        order(604, "PAID", 10_000, 1_000L, 70, 68);
        order(604, "PAID", 10_000, 1_000L, 60, 58);                           // 주문 간격 10일 → 기준 max(20, 60) = 60일, 마지막 완료 주문 정확히 60일 전
        order(605, "PAID", 10_000, 1_000L, 71, 69);
        order(605, "PAID", 10_000, 1_000L, 61, 59);                           // 61일 전
        long runId = ((Number) values.run(1, 1, Instant.now().toString(), null).get("runId")).longValue();
        assertThat(snapshot(runId, 604).get("segments").toString()).as("60일은 아직 아님").doesNotContain("AT_RISK");
        assertThat(snapshot(runId, 605).get("segments").toString()).as("60일 초과").contains("AT_RISK");
    }

    @Test
    void highValueIncludesTiesAtTheTwentyPercentCut_D39() {
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(611,1,'f','바'),(612,1,'g','사')");
        order(601, "PAID", 100_000, 50_000L, 200, 198);                       // 공헌 50,000
        order(602, "PAID", 100_000, 50_000L, 200, 198);                       // 공헌 50,000 (동점)
        order(603, "PAID", 30_000, 10_000L, 200, 198);
        order(611, "PAID", 20_000, 10_000L, 200, 198);
        order(612, "PAID", 10_000, 5_000L, 200, 198);                         // 5명 → 상위 20% = 1명, 동점이라 2명
        long runId = ((Number) values.run(1, 1, Instant.now().toString(), null).get("runId")).longValue();
        assertThat(snapshot(runId, 601).get("segments").toString()).contains("HIGH_VALUE");
        assertThat(snapshot(runId, 602).get("segments").toString()).contains("HIGH_VALUE");
        for (long c : List.of(603L, 611L, 612L)) assertThat(snapshot(runId, c).get("segments").toString()).doesNotContain("HIGH_VALUE");
    }

    @Test
    void recalculationIsIdenticalUntilLedgerChanges_AC_VOC_22() {
        order(601, "PAID", 100_000, 40_000L, 100, 95);
        long b = order(602, "PAID", 30_000, 10_000L, 50, 45);
        String asOf = daysAgo(1).toString();
        long runId = ((Number) values.run(1, 1, asOf, null).get("runId")).longValue();
        Map<String, Object> same = values.recalculate(1, 1, runId);
        assertThat(same.get("sameAsOriginal")).isEqualTo(true);
        assertThat(same.get("inputChanged")).isEqualTo(false);
        refund(b, "DEFECT", 30_000, 10);
        Map<String, Object> changed = values.recalculate(1, 1, runId);
        assertThat(changed.get("inputChanged")).isEqualTo(true);
        assertThat(changed.get("sameAsOriginal")).isEqualTo(false);
    }

    @Test
    void rfmScoreUsesMinimumRankForTies_D36() {
        Map<Long, Integer> s = CustomerValueService.scores(Map.of(1L, 10L, 2L, 10L, 3L, 20L));
        assertThat(s.get(1L)).isEqualTo(1);
        assertThat(s.get(2L)).isEqualTo(1);
        assertThat(s.get(3L)).isEqualTo(1 + (5 * 2) / 3);
    }

    @Test
    void routingApprovalLegalAndConversationCodeDoNotDependOnValue_AC_VOC_15() throws IOException {
        Path main = Path.of("src/main/java/com/relayops");
        for (String pkg : List.of("ax", "commerce", "legal", "conversation")) {
            try (Stream<Path> files = Files.walk(main.resolve(pkg))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String text = Files.readString(file);
                    assertThat(text).as(file.toString()).doesNotContain("com.relayops.value").doesNotContain("customer_value_snapshots")
                            .doesNotContain("segment_memberships");
                }
            }
        }
    }
}
