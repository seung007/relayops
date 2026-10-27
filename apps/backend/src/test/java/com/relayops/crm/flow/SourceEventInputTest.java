package com.relayops.crm.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.cdp.CdpService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 주문 원천 사건과 회사별 커밋 순번(부록 B-8 "주문 원천 사건과 재구매 선정 입력 경계"): 늦은 커밋, 경계 뒤 취소·결제 환불·반품 환불과 원래 입력 재현,
 * 같은 사건 재수신, 중간 실패 롤백, 회사 간 격리, 경계 뒤 재구매의 최신 검사, 전환 기준선 표시.
 */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class SourceEventInputTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @Autowired TransactionTemplate transaction;
    @Autowired ConsumableFlowService flows;
    @Autowired CdpService cdp;
    @Autowired ObjectMapper json;
    long orgA;
    long orgB;
    long marketer;

    @BeforeEach
    void setUp() {
        orgA = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        orgB = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 B'", Long.class);
        marketer = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-marketer@f0.relayops.test'", Long.class);
        for (long org : new long[]{orgA, orgB}) {
            db.update("""
                    INSERT INTO crm_flows(organization_id, flow_key, enabled, activated_at, control_percent) VALUES (?, 'CONSUMABLE_REORDER_V1', TRUE, now() - interval '90 days', 10)
                    ON CONFLICT (organization_id, flow_key) DO UPDATE SET enabled = TRUE, activated_at = EXCLUDED.activated_at, emergency_paused = FALSE""", org);
        }
    }

    long seq(long org) {
        return db.queryForObject("SELECT COALESCE(max(committed_input_seq), 0) FROM crm_tenant_cursors WHERE organization_id = ?", Long.class, org);
    }

    long events(long org) {
        return db.queryForObject("SELECT count(*) FROM crm_source_events WHERE organization_id = ?", Long.class, org);
    }

    long product(long org) {
        long id = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SRC-" + System.nanoTime());
        long setter = org == orgA ? marketer : db.queryForObject("SELECT user_id FROM organization_members WHERE organization_id = ? LIMIT 1", Long.class, org);
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, 30, '합성', ?)",
                org, id, setter);
        return id;
    }

    long customer(long org) {
        long id = db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "src-" + System.nanoTime());
        db.update("""
                INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
                VALUES (?, ?, 'EMAIL', 'ADVERTISING', 'GRANTED', 'FAKE_SHOP', ?, now() - interval '90 days', 'fake-evidence', TRUE)""", org, id, "consent-src-" + id);
        return id;
    }

    /** 1단계 예정(구매일 + 27일 10:00)이 지금 기준 48시간 창 안에 드는 구매일. */
    static Instant dueOrderedAt() {
        ZonedDateTime now = ZonedDateTime.now(SEOUL);
        return now.toLocalDate().minusDays(now.getHour() < 10 ? 28 : 27).atTime(12, 0).atZone(SEOUL).toInstant();
    }

    long order(long org, long customer, long product) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "SRC-" + System.nanoTime(), Timestamp.from(dueOrderedAt()));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                org, order, product);
        db.update("INSERT INTO payments(order_id, organization_id, status, amount) VALUES (?, ?, 'PAID', 9000)", order, org);
        return order;
    }

    List<ConsumableFlowService.Line> at(long org, long customer, long boundary) {
        return flows.eventLines(org, customer, Instant.now(), boundary).lines();
    }

    @Test
    void aSmallerOrderIdCommittedLateStaysOutOfTheEventBoundaryButNotOutOfTheOrderIdBoundary() throws Exception {
        long p = product(orgA);
        long late = customer(orgA);
        long other = customer(orgA);
        try (Connection t1 = dataSource.getConnection()) {
            t1.setAutoCommit(false);
            long smallId;
            try (ResultSet rs = t1.createStatement().executeQuery("SELECT nextval(pg_get_serial_sequence('orders', 'id'))")) {
                rs.next();
                smallId = rs.getLong(1);
            }
            // 큰 주문 ID가 먼저 커밋됨
            long bigId = order(orgA, other, p);
            assertThat(bigId).isGreaterThan(smallId);
            long boundary = seq(orgA);
            long orderIdBoundary = db.queryForObject("SELECT max(id) FROM orders WHERE organization_id = ?", Long.class, orgA);

            // 작은 주문 ID를 먼저 받은 트랜잭션이 경계를 정한 뒤 커밋
            try (PreparedStatement insert = t1.prepareStatement("""
                    INSERT INTO orders(id, organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, ?, 'PAID', 9000, ?)""")) {
                insert.setLong(1, smallId);
                insert.setLong(2, orgA);
                insert.setLong(3, late);
                insert.setString(4, "SRC-LATE-" + System.nanoTime());
                insert.setTimestamp(5, Timestamp.from(dueOrderedAt()));
                insert.executeUpdate();
            }
            try (PreparedStatement item = t1.prepareStatement("""
                    INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)""")) {
                item.setLong(1, orgA);
                item.setLong(2, smallId);
                item.setLong(3, p);
                item.executeUpdate();
            }
            t1.commit();

            long lateSeq = db.queryForObject("SELECT input_seq FROM crm_source_events WHERE source_type = 'ORDER' AND order_id = ?", Long.class, smallId);
            assertThat(lateSeq).as("커밋 순서대로 번호: 늦게 커밋된 작은 주문 ID가 더 큰 번호").isGreaterThan(boundary);
            assertThat(at(orgA, late, boundary)).as("사건 번호 경계는 늦은 커밋을 넣지 않음").isEmpty();
            assertThat(flows.validLines(orgA, late, Instant.now(), orderIdBoundary)).as("주문 ID 경계였다면 들어왔음").hasSize(1);
            assertThat(at(orgA, late, seq(orgA))).as("다음 경계에서는 들어옴").hasSize(1);
        }
    }

    @Test
    void cancellationPaymentRefundAndReturnRefundAfterTheBoundaryDoNotChangeTheReproducedInput() {
        long p = product(orgA);
        long canceled = customer(orgA);
        long refunded = customer(orgA);
        long returned = customer(orgA);
        long canceledOrder = order(orgA, canceled, p);
        long refundedOrder = order(orgA, refunded, p);
        long returnedOrder = order(orgA, returned, p);
        long boundary = seq(orgA);

        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE id = ?", canceledOrder);
        db.update("UPDATE order_items SET status = 'CANCELED' WHERE order_id = ?", canceledOrder);
        db.update("UPDATE payments SET status = 'REFUNDED' WHERE order_id = ?", refundedOrder);
        db.update("INSERT INTO order_returns(order_id, organization_id, received_at, refunded_at) VALUES (?, ?, now() - interval '1 hour', now())", returnedOrder, orgA);

        for (long c : new long[]{canceled, refunded, returned}) {
            assertThat(at(orgA, c, boundary)).as("원래 경계로 다시 계산하면 그때 입력").hasSize(1);
            assertThat(at(orgA, c, seq(orgA))).as("새 경계에서는 빠짐").isEmpty();
            assertThat(flows.validLines(orgA, c, Instant.now())).as("지금 원장에서도 빠짐(최신 검사의 입력)").isEmpty();
        }
        Map<String, Object> refund = db.queryForMap("""
                SELECT event_type, occurred_at, source_revision FROM crm_source_events WHERE source_type = 'PAYMENT' AND order_id = ? ORDER BY input_seq DESC LIMIT 1""",
                refundedOrder);
        assertThat(refund.get("event_type")).isEqualTo("PAYMENT_REFUNDED");
        assertThat(refund.get("occurred_at")).as("결제 환불 시각은 원장에 없어 만들지 않음").isNull();
        assertThat(refund.get("source_revision")).isEqualTo("2");
        assertThat(db.queryForList("SELECT event_type FROM crm_source_events WHERE order_id = ? AND source_type IN ('ORDER', 'ORDER_LINE') ORDER BY input_seq",
                String.class, canceledOrder)).containsExactly("ORDER_PLACED", "ORDER_LINE_ADDED", "ORDER_CANCELED", "ORDER_LINE_CANCELED");
        assertThat(db.queryForObject("SELECT event_type FROM crm_source_events WHERE source_type = 'RETURN' AND order_id = ?", String.class, returnedOrder))
                .isEqualTo("RETURN_REFUNDED");
    }

    @Test
    void theSameFactReceivedAgainAddsNoEvent() throws Exception {
        long admin = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-admin@f0.relayops.test'", Long.class);
        String sku = "SRC-SKU-" + System.nanoTime();
        String batch = """
                {"sourceSystem":"COMMERCE","batchKey":"%s","products":[{"sku":"%s","name":"합성 세제","category":"HOME_APPLIANCE","unitCost":3000,"listPrice":9000}],
                 "customers":[{"sourceCustomerId":"src-c-1","recordKind":"MEMBER","displayName":"합성 고객","email":"src-%s@example.test"}],
                 "orders":[{"sourceOrderId":"src-o-1-%s","sourceCustomerId":"src-c-1","orderedAt":"2026-09-01T10:00:00+09:00",
                   "items":[{"sku":"%s","quantity":1,"unitPrice":9000}],"payment":{"amount":9000}}]}""";
        String stamp = Long.toString(System.nanoTime());
        cdp.ingest(orgA, admin, json.readTree(batch.formatted("src-b1-" + stamp, sku, stamp, stamp, sku)));
        long afterFirst = events(orgA);
        long seqAfterFirst = seq(orgA);
        cdp.ingest(orgA, admin, json.readTree(batch.formatted("src-b2-" + stamp, sku, stamp, stamp, sku)));
        assertThat(events(orgA)).as("같은 원천 주문 재수신은 사건 없음").isEqualTo(afterFirst);
        assertThat(seq(orgA)).isEqualTo(seqAfterFirst);

        long order = db.queryForObject("SELECT id FROM orders WHERE source_order_id = ?", Long.class, "src-o-1-" + stamp);
        db.update("UPDATE orders SET status = 'PAID', updated_at = now() WHERE id = ?", order);
        db.update("UPDATE payments SET status = 'PAID' WHERE order_id = ?", order);
        assertThat(events(orgA)).as("같은 값으로 다시 쓰면 사건 없음").isEqualTo(afterFirst);
        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = now() WHERE id = ?", order);
        long afterCancel = events(orgA);
        db.update("UPDATE orders SET status = 'CANCELED' WHERE id = ?", order);
        assertThat(events(orgA)).as("취소 재실행은 사건 없음").isEqualTo(afterCancel);
        assertThat(db.queryForList("SELECT source_revision FROM crm_source_events WHERE source_type = 'ORDER' AND order_id = ? ORDER BY input_seq", String.class, order))
                .containsExactly("1", "2");
    }

    @Test
    void aFailedWriteRollsBackTheBusinessRowEventsAndCursorTogether() {
        long p = product(orgA);
        long c = customer(orgA);
        long before = seq(orgA);
        long eventsBefore = events(orgA);
        long ordersBefore = db.queryForObject("SELECT count(*) FROM orders WHERE organization_id = ?", Long.class, orgA);
        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
            order(orgA, c, p);
            throw new IllegalStateException("중간 실패");
        })).hasMessage("중간 실패");
        assertThat(seq(orgA)).isEqualTo(before);
        assertThat(events(orgA)).isEqualTo(eventsBefore);
        assertThat(db.queryForObject("SELECT count(*) FROM orders WHERE organization_id = ?", Long.class, orgA)).isEqualTo(ordersBefore);
        // 사건 표는 고칠 수 없음(커밋된 사건 하나로 확인)
        long kept = order(orgA, c, p);
        assertThatThrownBy(() -> db.update("UPDATE crm_source_events SET event_type = 'X' WHERE order_id = ?", kept)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.update("DELETE FROM crm_source_events WHERE order_id = ?", kept)).hasMessageContaining("append-only");
    }

    @Test
    void companiesHaveSeparateCursorsAndBoundaries() throws Exception {
        long pa = product(orgA);
        long pb = product(orgB);
        long a = customer(orgA);
        long b = customer(orgB);
        long seqA = seq(orgA);
        order(orgB, b, pb);
        assertThat(seq(orgA)).as("다른 회사 쓰기는 이 회사 번호를 바꾸지 않음").isEqualTo(seqA);
        assertThat(at(orgA, b, seq(orgA))).as("다른 회사 고객의 사실은 보이지 않음").isEmpty();

        // 회사 B 쓰기가 커서를 잡고 있어도 회사 A 쓰기는 기다리지 않음
        try (Connection holdB = dataSource.getConnection()) {
            holdB.setAutoCommit(false);
            holdB.createStatement().execute("SELECT crm_next_input_seq(" + orgB + ")");
            transaction.executeWithoutResult(tx -> {
                db.execute("SET LOCAL statement_timeout = '3s'");
                order(orgA, a, pa);
            });
            holdB.rollback();
        }
        assertThat(at(orgA, a, seq(orgA))).hasSize(1);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM (SELECT input_seq FROM crm_source_events WHERE organization_id = ?
                                      UNION ALL SELECT input_seq FROM crm_product_cycles WHERE organization_id = ?
                                      UNION ALL SELECT input_seq FROM crm_flow_setting_versions WHERE organization_id = ?) s""", Long.class, orgA, orgA, orgA))
                .as("회사 A 번호는 사건·상품 주기·흐름 설정을 합쳐 1부터 빈틈 없이 쓰임(롤백된 번호는 다시 쓰임)").isEqualTo(seq(orgA));
    }

    /** 고정 입력으로 고른 뒤 경계 뒤 같은 상품 재구매가 있으면 진입하지 않음(근거·고정 입력은 그대로). */
    @Test
    void aRepurchaseAfterTheBoundaryBlocksEntryAtTheLatestCheck() {
        long p = product(orgA);
        long c = customer(orgA);
        order(orgA, c, p);
        long boundary = seq(orgA);
        long orderIdBoundary = flows.maxOrderId(orgA);
        long again = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, now() - interval '1 hour') RETURNING id""",
                Long.class, orgA, c, "SRC-AGAIN-" + System.nanoTime());
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)", orgA, again, p);
        Instant now = Instant.now();
        ConsumableFlowService.Evaluation result = flows.evaluate(orgA, c, now,
                new ConsumableFlowService.Selection("JOB_RUN", null, LocalDate.now(SEOUL), now, orderIdBoundary, boundary));
        assertThat(result.enrolled()).isEmpty();
        assertThat(result.skippedReasons()).containsExactly("PURCHASED_AFTER_INPUT_BOUNDARY");
        assertThat(at(orgA, c, boundary)).as("고정 입력은 그대로 하나").hasSize(1);
    }

    /** 전환 기준선: 마이그레이션 때 있던 행은 그때 상태 한 번만(이력 없음), 시각이 원장에 없으면 비움. 기준선 사실로 고르면 근거에 표시. */
    @Test
    void theTransitionBaselineHoldsStateOnlyAndIsMarkedWhenUsed() throws Exception {
        // 마이그레이션 때 있던 회사(이전 시드 회사)는 기준선이 있고, 그 뒤 생긴 F0 시험 회사는 기준선 0(처음부터 사건으로 기록)
        assertThat(db.queryForObject("SELECT count(*) FROM crm_tenant_cursors WHERE baseline_at IS NOT NULL AND baseline_input_seq > 0", Long.class))
                .as("마이그레이션 때 있던 회사의 기준선").isPositive();
        assertThat(db.queryForObject("""
                SELECT count(*) FROM crm_source_events e JOIN crm_tenant_cursors c ON c.organization_id = e.organization_id
                WHERE e.baseline AND e.input_seq > c.baseline_input_seq""", Long.class)).as("기준선 사건은 회사마다 기준선 번호 안").isZero();
        Map<String, Object> cursor = db.queryForMap("SELECT baseline_input_seq, baseline_at FROM crm_tenant_cursors WHERE organization_id = ?", orgA);
        long baselineSeq = ((Number) cursor.get("baseline_input_seq")).longValue();
        assertThat(baselineSeq).as("마이그레이션 뒤 생긴 회사").isZero();
        assertThat(cursor.get("baseline_at")).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM crm_source_events WHERE baseline AND source_revision <> '1'", Long.class))
                .as("기준선은 행마다 상태 한 번(만든 이력 없음)").isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM crm_source_events WHERE baseline AND source_type = 'PAYMENT' AND occurred_at IS NOT NULL", Long.class))
                .as("결제 시각은 만들지 않음").isZero();
        assertThat(db.queryForObject("""
                SELECT count(*) FROM orders o WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.source_type = 'ORDER' AND e.order_id = o.id)""", Long.class))
                .as("모든 주문에 사건이 있음(기준선 또는 쓰기 때)").isZero();

        // 시험 준비: 트리거를 잠시 끄고 넣은 행에 기준선 사건을 적어 "전환 때 이미 있던 주문"을 만든다
        long p = product(orgA);
        long c = customer(orgA);
        db.execute("ALTER TABLE orders DISABLE TRIGGER crm_orders_source_event");
        db.execute("ALTER TABLE order_items DISABLE TRIGGER crm_order_items_source_event");
        db.execute("ALTER TABLE payments DISABLE TRIGGER crm_payments_source_event");
        long order;
        try {
            order = order(orgA, c, p);
        } finally {
            db.execute("ALTER TABLE orders ENABLE TRIGGER crm_orders_source_event");
            db.execute("ALTER TABLE order_items ENABLE TRIGGER crm_order_items_source_event");
            db.execute("ALTER TABLE payments ENABLE TRIGGER crm_payments_source_event");
        }
        db.queryForList("""
                SELECT crm_record_source_event(o.organization_id, o.customer_id, o.id, 'ORDER', o.id::text, 'ORDER_BASELINE', o.ordered_at, crm_order_facts(o), TRUE)
                FROM orders o WHERE o.id = ?""", order);
        db.queryForList("""
                SELECT crm_record_source_event(l.organization_id, ?, l.order_id, 'ORDER_LINE', l.id::text, 'ORDER_LINE_BASELINE', NULL, crm_line_facts(l), TRUE)
                FROM order_items l WHERE l.order_id = ?""", c, order);
        Instant now = Instant.now();
        ConsumableFlowService.Evaluation result = flows.evaluate(orgA, c, now,
                new ConsumableFlowService.Selection("EVALUATION", null, LocalDate.now(SEOUL), now, flows.maxOrderId(orgA), seq(orgA)));
        assertThat(result.enrolled()).hasSize(1);
        JsonNode snapshot = json.readTree(db.queryForObject("SELECT input_snapshot::text FROM crm_flow_enrollments WHERE customer_id = ?", String.class, c));
        assertThat(snapshot.get("chosen").get("factsFromBaseline").asBoolean()).as("기준선 사실로 고름 → 그 이전 이력 재현 아님").isTrue();
        assertThat(snapshot.get("inputBoundary").get("kind").asText()).isEqualTo("EVENT_SEQ");
        assertThat(snapshot.get("inputBoundary").get("baselineInputSeq").asLong()).isEqualTo(baselineSeq);
        assertThat(snapshot.get("flow").has("settingsInputSeq")).isTrue();
    }
}
