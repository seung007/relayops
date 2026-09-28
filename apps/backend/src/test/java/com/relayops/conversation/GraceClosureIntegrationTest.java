package com.relayops.conversation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {"relayops.commerce.worker-enabled=false", "relayops.closure.worker-enabled=false"})
@Testcontainers
class GraceClosureIntegrationTest { // FR-121 유예 종결, REQUIREMENTS 3.2·3.6
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired ConversationService conversations;
    long caseId;

    @BeforeEach
    void prepare() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT')");
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'one','Demo customer')");
        caseId = conversations.create(1, 1, "문의", "배송 문의입니다.", null).conversation().id();
    }

    @Test
    void finalAnswerWithoutObjectionClosesAsAssumedResolvedAfterGrace() {
        conversations.addAgentMessage(1, 1, caseId, "송장번호로 확인하실 수 있습니다.", false);
        conversations.transition(1, 1, caseId, ConversationStatus.RESOLVED, "답변 완료", null, null, null);

        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(71)))).isEqualTo("NONE");
        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(73)))).isEqualTo("CLOSED_ASSUMED");
        assertThat(value("SELECT status FROM conversations WHERE id=?")).isEqualTo("CLOSED");
        assertThat(value("SELECT resolution_outcome FROM conversations WHERE id=?")).isEqualTo("ASSUMED_RESOLVED");
    }

    @Test
    void customerInformationWaitRemindsOnceThenClosesAsAbandoned() {
        Instant until = Instant.now().plus(Duration.ofHours(48));
        conversations.transition(1, 1, caseId, ConversationStatus.SNOOZED, "주문번호 요청", "주문번호 대기", until, null);

        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(10)))).isEqualTo("NONE");
        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(30)))).isEqualTo("REMINDED");
        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(31)))).isEqualTo("NONE");
        assertThat(count("SELECT count(*) FROM messages WHERE conversation_id=? AND sender_type='SYSTEM' AND is_internal=FALSE")).isEqualTo(1);

        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(49)))).isEqualTo("CLOSED_ABANDONED");
        assertThat(value("SELECT resolution_outcome FROM conversations WHERE id=?")).isEqualTo("ABANDONED_NO_RESPONSE");
        assertThat(count("SELECT count(*) FROM messages WHERE conversation_id=? AND sender_type='SYSTEM' AND is_internal=FALSE")).isEqualTo(2);
    }

    @Test
    void expiredWaitWithoutReminderIsRemindedFirstAndGivenOneMoreDay() {
        conversations.transition(1, 1, caseId, ConversationStatus.SNOOZED, "주문번호 요청", "주문번호 대기",
                Instant.now().plus(Duration.ofHours(1)), null);
        Instant late = Instant.now().plus(Duration.ofHours(5));
        assertThat(conversations.closeIfExpired(1, caseId, late)).isEqualTo("REMINDED");
        assertThat(value("SELECT status FROM conversations WHERE id=?")).isEqualTo("SNOOZED");
        assertThat(conversations.closeIfExpired(1, caseId, late.plus(Duration.ofHours(25)))).isEqualTo("CLOSED_ABANDONED");
    }

    @Test
    void customerReplyReturnsToWorkAndResetsReminder() {
        conversations.transition(1, 1, caseId, ConversationStatus.SNOOZED, "주문번호 요청", "주문번호 대기",
                Instant.now().plus(Duration.ofHours(48)), null);
        conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofHours(30)));
        conversations.addCustomerMessage(1, 1, caseId, "주문번호는 O-1입니다.");
        assertThat(value("SELECT status FROM conversations WHERE id=?")).isEqualTo("IN_PROGRESS");
        assertThat(value("SELECT snooze_reminded_at::text FROM conversations WHERE id=?")).isNull();
        assertThat(conversations.closeIfExpired(1, caseId, Instant.now().plus(Duration.ofDays(10)))).isEqualTo("NONE");
    }

    private String value(String sql) {
        return db.queryForObject(sql, String.class, caseId);
    }

    private int count(String sql) {
        return db.queryForObject(sql, Integer.class, caseId);
    }
}
