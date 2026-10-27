package com.relayops.crm.flow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 상품 주기 조정 제안(설계서 2부 5장 "일수 조정" 1~4). 실제 계산 경로로 제안을 만들고 마케팅 담당자 결정으로 새 주기 판이 되는지 본다. */
@SpringBootTest
@ActiveProfiles({"f0", "crm"})
@Testcontainers
class CycleProposalsTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired CycleProposals proposals;
    long org;
    long marketer;
    Instant now;

    @BeforeEach
    void setUp() {
        org = db.queryForObject("SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'", Long.class);
        marketer = db.queryForObject("SELECT id FROM users WHERE email_normalized = 'f0-marketer@f0.relayops.test'", Long.class);
        now = Instant.now();
    }

    @Test
    void theTargetIsTheRoundedUpMedianOfCustomerMediansAndOneStepStaysWithin20Percent() {
        assertThat(CycleProposals.target(List.of(List.of(40), List.of(30, 50, 10), List.of(41, 42)))).as("고객 중앙값 40·30·41.5 → 40").isEqualTo(40);
        assertThat(CycleProposals.target(List.of(List.of(40), List.of(41)))).as("40.5 올림").isEqualTo(41);
        assertThat(CycleProposals.target(List.of(List.of(2), List.of(3)))).as("하한 7").isEqualTo(7);
        assertThat(CycleProposals.proposal(40, 30)).contains(36);
        assertThat(CycleProposals.proposal(20, 30)).contains(24);
        assertThat(CycleProposals.proposal(36, 30)).as("정확히 20%면 제안").contains(36);
        assertThat(CycleProposals.proposal(35, 30)).isEqualTo(Optional.empty());
        assertThat(CycleProposals.proposal(7, 8)).isEqualTo(Optional.empty());
        assertThat(CycleProposals.proposal(365, 360)).isEqualTo(Optional.empty());
        assertThat(CycleProposals.proposal(7, 30)).as("하한 max(7, ceil(0.8C))").contains(24);
    }

    long product(int cycleDays) {
        long id = db.queryForObject("INSERT INTO products(organization_id, sku, name, category) VALUES (?, ?, '합성 세제', 'HOME_APPLIANCE') RETURNING id",
                Long.class, org, "SKU-CP-" + System.nanoTime());
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 1, TRUE, ?, '합성', ?)",
                org, id, cycleDays, marketer);
        return id;
    }

    long customer() {
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?, ?, '합성 고객') RETURNING id",
                Long.class, org, "cp-" + System.nanoTime());
    }

    long buy(long customer, long product, Instant when) {
        long order = db.queryForObject("""
                INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (?, ?, ?, 'PAID', 9000, ?) RETURNING id""",
                Long.class, org, customer, "ORD-CP-" + System.nanoTime(), Timestamp.from(when));
        db.update("INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (?, ?, '합성 세제', 1, 9000, ?)",
                org, order, product);
        return order;
    }

    Instant daysAgo(int days) {
        return now.minus(Duration.ofDays(days));
    }

    /** n명이 days일 간격으로 두 번 산다(창 안 양 끝). */
    void customers(long product, int n, int days) {
        for (int i = 0; i < n; i++) {
            long c = customer();
            buy(c, product, daysAgo(80));
            buy(c, product, daysAgo(80 - days));
        }
    }

    void syncedNow() {
        db.update("""
                INSERT INTO cdp_ingestion_runs(organization_id, source_system, batch_key, requested_by, status, received_at)
                VALUES (?, 'COMMERCE', ?, ?, 'COMPLETED', ?)""", org, "cp-sync-" + System.nanoTime(), marketer, Timestamp.from(now));
    }

    @Test
    void aProposalNeedsHistorySyncAnd30CustomersAndBecomesANewVersionOnlyAfterApproval() {
        long p = product(30);
        buy(customer(), p, daysAgo(120));
        customers(p, 29, 40);
        db.update("DELETE FROM cdp_ingestion_runs WHERE organization_id = ? AND source_system = 'COMMERCE' AND received_at >= ?", org,
                Timestamp.from(now.minus(Duration.ofDays(2))));
        assertThat(proposals.compute(org, p, now).status()).as("동기화 확인 전").isEqualTo("SOURCE_SYNC_NOT_CONFIRMED");
        syncedNow();
        CycleProposals.Outcome few = proposals.compute(org, p, now);
        assertThat(few.status()).isEqualTo("FEWER_THAN_30_CUSTOMERS");
        assertThat(few.evidence().get("customersWithInterval")).isEqualTo(29);

        // 같은 날 두 번 산 고객은 구매일 하나, 환불된 두 번째 구매는 간격이 안 됨
        long sameDay = customer();
        buy(sameDay, p, daysAgo(80));
        buy(sameDay, p, daysAgo(80).plusSeconds(1));
        buy(sameDay, p, daysAgo(40));
        long refunded = customer();
        buy(refunded, p, daysAgo(80));
        long refundedOrder = buy(refunded, p, daysAgo(40));
        db.update("UPDATE orders SET status = 'CANCELED', canceled_at = ? WHERE id = ?", Timestamp.from(daysAgo(39)), refundedOrder);

        CycleProposals.Outcome made = proposals.compute(org, p, now);
        assertThat(made.status()).isEqualTo("PROPOSED");
        assertThat(made.evidence()).containsEntry("customersWithInterval", 30).containsEntry("intervals", 30).containsEntry("targetDays", 40)
                .containsEntry("proposedDays", 36).containsEntry("currentDays", 30).containsEntry("calcVersion", "CYCLE_PROPOSAL_V1");
        assertThat((Integer) made.evidence().get("excludedCanceledOrRefundedLines")).isGreaterThanOrEqualTo(1);
        assertThat(proposals.compute(org, p, now).proposalId()).as("열린 제안은 하나").isEqualTo(made.proposalId());
        assertThat(db.queryForObject("SELECT max(version) FROM crm_product_cycles WHERE product_id = ?", Integer.class, p)).as("제안만으로는 안 바뀜").isEqualTo(1);

        CycleProposals.Decided approved = proposals.decide(org, made.proposalId(), true, "실제 간격 반영", marketer, now);
        assertThat(approved.version()).isEqualTo(2);
        Map<String, Object> cycle = db.queryForMap("SELECT cycle_days, enabled, set_by FROM crm_product_cycles WHERE product_id = ? AND version = 2", p);
        assertThat(cycle).containsEntry("cycle_days", 36).containsEntry("enabled", true).containsEntry("set_by", marketer);
        assertThat(proposals.decide(org, made.proposalId(), false, "다시", marketer, now).failure()).isEqualTo("ALREADY_DECIDED");
        assertThat(proposals.list(org, "APPROVED")).anySatisfy(row -> assertThat(row.get("approvedVersion")).isEqualTo(2));
    }

    @Test
    void smallChangesAreNotProposedAndADirectChangeMakesAnOpenProposalStale() {
        syncedNow();
        long small = product(30);
        buy(customer(), small, daysAgo(120));
        customers(small, 30, 33);
        assertThat(proposals.compute(org, small, now).status()).isEqualTo("CHANGE_BELOW_20_PERCENT");

        long p = product(60);
        buy(customer(), p, daysAgo(120));
        customers(p, 30, 30);
        CycleProposals.Outcome made = proposals.compute(org, p, now);
        assertThat(made.evidence()).containsEntry("targetDays", 30).containsEntry("proposedDays", 48);
        db.update("INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by) VALUES (?, ?, 2, TRUE, 45, '직접', ?)",
                org, p, marketer);
        assertThat(proposals.decide(org, made.proposalId(), true, "승인", marketer, now).failure()).isEqualTo("STALE_PROPOSAL");
        assertThat(db.queryForObject("SELECT status FROM crm_product_cycle_proposals WHERE id = ?", String.class, made.proposalId())).isEqualTo("STALE");
        assertThat(db.queryForObject("SELECT max(version) FROM crm_product_cycles WHERE product_id = ?", Integer.class, p)).isEqualTo(2);

        CycleProposals.Outcome again = proposals.compute(org, p, now);
        assertThat(again.status()).as("새 판 기준으로 다시 제안(45 → 36)").isEqualTo("PROPOSED");
        assertThat(again.evidence()).containsEntry("currentVersion", 2).containsEntry("proposedDays", 36);
        assertThat(proposals.decide(org, again.proposalId(), false, "시즌 영향", marketer, now).failure()).isNull();
        assertThat(db.queryForObject("SELECT max(version) FROM crm_product_cycles WHERE product_id = ?", Integer.class, p)).as("반려는 판 그대로").isEqualTo(2);
    }
}
