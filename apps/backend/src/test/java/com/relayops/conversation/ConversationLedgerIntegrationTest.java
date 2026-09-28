package com.relayops.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties="relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class ConversationLedgerIntegrationTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void resetData() {
        jdbc.execute("""
                TRUNCATE TABLE
                    outbox_events, audit_events, approvals, task_runs,
                    conversation_status_history, messages, conversations,
                    organization_auto_reply_intents, organization_settings,
                    customers, organization_members, users, organizations
                RESTART IDENTITY CASCADE
                """);
        jdbc.update("INSERT INTO organizations(id, name) VALUES (1, 'RelayOps Demo')");
        jdbc.update("INSERT INTO users(id, display_name) VALUES (1, '운영 관리자'), (2, '상담사')");
        jdbc.update("INSERT INTO organization_members(organization_id, user_id, role) VALUES (1, 1, 'MANAGER'), (1, 2, 'AGENT')");
        jdbc.update("INSERT INTO organization_settings(organization_id, updated_by) VALUES (1, 1)");
        jdbc.update("INSERT INTO organization_auto_reply_intents(organization_id, intent) VALUES (1, 'SHIPPING_STATUS'), (1, 'POLICY_QUESTION')");
        jdbc.update("INSERT INTO customers(id, organization_id, external_key, name, phone_masked) VALUES (1, 1, 'demo-customer-1', '김민지', '010-****-1234')");
    }

    @Test
    void customerSubmissionCreatesCaseMessageHistoryAuditAndOutboxAtomically() throws Exception {
        long caseId = createCase();

        assertThat(count("conversations", caseId)).isEqualTo(1);
        assertThat(count("messages", caseId)).isEqualTo(1);
        assertThat(count("conversation_status_history", caseId)).isEqualTo(1);
        assertThat(count("audit_events", caseId)).isEqualTo(1);
        assertThat(count("outbox_events", caseId)).isEqualTo(1);

        mvc.perform(get("/api/customer/conversations/{id}", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.messages[0].senderType").value("CUSTOMER"));
    }

    @Test
    void tenantAndCustomerBoundaryReturnsNotFoundWithoutLeakingCase() throws Exception {
        long caseId = createCase();
        jdbc.update("INSERT INTO organizations(id, name) VALUES (2, 'Other Org')");
        jdbc.update("INSERT INTO customers(id, organization_id, external_key, name) VALUES (2, 2, 'other', '다른 고객')");

        mvc.perform(get("/api/customer/conversations/{id}", caseId)
                        .header("X-Organization-Id", 2)
                        .header("X-Customer-Id", 2))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CASE_NOT_FOUND"));

        mvc.perform(get("/api/console/conversations/{id}", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 999))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PERMISSION_DENIED"));

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 999)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"SNOOZED","reason":"대기","waitReason":"주문번호","snoozeUntil":"2030-01-01T00:00:00Z"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PERMISSION_DENIED"));
    }

    @Test
    void snoozeRequiresContextAndCustomerReplyResumesCase() throws Exception {
        long caseId = createCase();

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"SNOOZED","reason":"추가 정보 필요"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WAIT_CONTEXT_REQUIRED"));

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"SNOOZED","reason":"추가 정보 필요","waitReason":"주문번호 확인","snoozeUntil":"2030-01-01T00:00:00Z"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("SNOOZED"));

        mvc.perform(post("/api/customer/conversations/{id}/messages", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"주문번호는 ORD-1004입니다.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.conversation.waitReason").doesNotExist());

        assertThat(count("conversation_status_history", caseId)).isEqualTo(3);
        assertThat(count("audit_events", caseId)).isEqualTo(4);
        assertThat(count("outbox_events", caseId)).isEqualTo(4);
    }

    @Test
    void resolveRequiresFinalResponseAndClosedCaseCannotReopen() throws Exception {
        long caseId = createCase();

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"reason\":\"처리 완료\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FINAL_RESPONSE_REQUIRED"));

        addAgentAnswer(caseId);

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"reason\":\"답변 완료\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("RESOLVED"));

        mvc.perform(post("/api/customer/conversations/{id}/resolution", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolved\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("CLOSED"))
                .andExpect(jsonPath("$.conversation.resolutionOutcome").value("CONFIRMED_RESOLVED"));

        mvc.perform(post("/api/customer/conversations/{id}/messages", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"다시 열어주세요.\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CLOSED_CASE_IMMUTABLE"));

        assertThatThrownBy(() -> jdbc.update("UPDATE conversations SET status = 'IN_PROGRESS' WHERE id = ?", caseId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("CLOSED_CASE_IMMUTABLE");
    }

    @Test
    void unresolvedSelectionReopensAndPermanentlyBlocksAutoReply() throws Exception {
        long caseId = createCase();
        addAgentAnswer(caseId);
        transitionToResolved(caseId);

        mvc.perform(post("/api/customer/conversations/{id}/resolution", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolved\":false,\"reason\":\"배송 위치가 다릅니다.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("IN_PROGRESS"))
                // 자동 답변 차단은 내부 상태라 고객 응답에는 싣지 않고 원장에서 확인한다 (DOMAIN 5-1)
                .andExpect(jsonPath("$.conversation.autoReplyBlocked").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT auto_reply_blocked FROM conversations WHERE id=?", Boolean.class, caseId))
                .isTrue();
    }

    @Test
    void pendingApprovalPreventsResolvedStatus() throws Exception {
        long caseId = createCase();
        addAgentAnswer(caseId);
        jdbc.update("INSERT INTO approvals(organization_id, conversation_id, status) VALUES (1, ?, 'PENDING')", caseId);

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"reason\":\"처리 완료\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_PENDING"));
    }

    @Test
    void oldAgentAnswerDoesNotResolveAConversationAfterNewCustomerMessage() throws Exception {
        long caseId = createCase();
        addAgentAnswer(caseId);
        mvc.perform(post("/api/customer/conversations/{id}/messages", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"추가로 확인할 내용이 있습니다.\"}"))
                .andExpect(status().isOk());

        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"reason\":\"처리 완료\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FINAL_RESPONSE_REQUIRED"));
    }

    @Test
    void consoleBootstrapSeparatesUnreadAndResponseQueuePerUser() throws Exception {
        long caseId = createCase();

        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .param("queue", "HUMAN_RESPONSE_REQUIRED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].id").value(caseId))
                .andExpect(jsonPath("$.conversations[0].unread").value(true))
                .andExpect(jsonPath("$.queueCounts.HUMAN_RESPONSE_REQUIRED").value(1));

        mvc.perform(get("/api/console/conversations/{id}", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1))
                .andExpect(status().isOk());

        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].unread").value(false));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_reads WHERE conversation_id=? AND user_id=1",
                Integer.class, caseId)).isEqualTo(1);

        // FR-003: 한 사람이 읽어도 다른 사람의 읽음 상태는 바뀌지 않는다
        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 2)
                        .param("queue", "UNREAD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].id").value(caseId))
                .andExpect(jsonPath("$.queueCounts.UNREAD").value(1));
        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1))
                .andExpect(jsonPath("$.queueCounts.UNREAD").value(0));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_reads WHERE conversation_id=? AND user_id=2",
                Integer.class, caseId)).isZero();
    }

    @Test
    void approvalQueuesSplitByAuthorityAndOldestWaitFirst() throws Exception { // FR-002·FR-008·FR-117
        long newerAgent = createCase();
        long olderAgent = createCase();
        long manager = createCase();
        jdbc.update("""
                INSERT INTO approvals(organization_id, conversation_id, status, required_authority, requested_at) VALUES
                (1, ?, 'PENDING', 'AGENT', CURRENT_TIMESTAMP - INTERVAL '10 minutes'),
                (1, ?, 'PENDING', 'AGENT', CURRENT_TIMESTAMP - INTERVAL '2 hours'),
                (1, ?, 'PENDING', 'MANAGER', CURRENT_TIMESTAMP - INTERVAL '1 hour')
                """, newerAgent, olderAgent, manager);

        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "EXECUTION_CONFIRMATION"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations.length()").value(2))
                .andExpect(jsonPath("$.conversations[0].id").value(olderAgent))
                .andExpect(jsonPath("$.conversations[1].id").value(newerAgent))
                .andExpect(jsonPath("$.queueCounts.EXECUTION_CONFIRMATION").value(2))
                .andExpect(jsonPath("$.queueCounts.EXCEPTION_APPROVAL").value(1));
        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "EXCEPTION_APPROVAL"))
                .andExpect(jsonPath("$.conversations.length()").value(1))
                .andExpect(jsonPath("$.conversations[0].id").value(manager));
    }

    @Test
    void overdueCasesComeFirstInHumanResponseQueue() throws Exception { // FR-103
        long onTime = createCase();
        long overdue = createCase();
        jdbc.update("UPDATE conversations SET priority='HIGH', next_response_due_at=CURRENT_TIMESTAMP + INTERVAL '1 hour' WHERE id=?", onTime);
        jdbc.update("UPDATE conversations SET priority='NORMAL', next_response_due_at=CURRENT_TIMESTAMP - INTERVAL '5 minutes' WHERE id=?", overdue);

        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "HUMAN_RESPONSE_REQUIRED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].id").value(overdue))
                .andExpect(jsonPath("$.conversations[0].responseOverdue").value(true))
                .andExpect(jsonPath("$.conversations[1].id").value(onTime))
                .andExpect(jsonPath("$.conversations[1].responseOverdue").value(false));
    }

    @Test
    void inquiryTypeFilterCombinesWithQueues() throws Exception { // FR-119
        long shipping = createCase();
        long cancellation = createCase();
        long other = createCase();
        jdbc.update("""
                INSERT INTO ax_analysis_runs(organization_id, conversation_id, provider_run_id, intent, raw_payload, decided_at) VALUES
                (1, ?, 'type-1', 'SHIPPING_STATUS', '{}', CURRENT_TIMESTAMP),
                (1, ?, 'type-2', 'ORDER_CANCELLATION', '{}', CURRENT_TIMESTAMP),
                (1, ?, 'type-3', 'OTHER', '{}', CURRENT_TIMESTAMP)
                """, shipping, cancellation, other);

        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "HUMAN_RESPONSE_REQUIRED").param("type", "CANCELLATION"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations.length()").value(1))
                .andExpect(jsonPath("$.conversations[0].id").value(cancellation))
                .andExpect(jsonPath("$.queueCounts.HUMAN_RESPONSE_REQUIRED").value(1));
        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("type", "UNCLASSIFIED"))
                .andExpect(jsonPath("$.conversations.length()").value(1))
                .andExpect(jsonPath("$.conversations[0].id").value(other));
        mvc.perform(get("/api/console/bootstrap")
                        .header("X-Organization-Id", 1).header("X-Actor-Id", 1))
                .andExpect(jsonPath("$.conversations.length()").value(3));
    }

    @Test
    void teamLeadAssignsOnlyAvailableAgentAndResponsibilityMoves() throws Exception {
        long caseId = createCase();

        mvc.perform(patch("/api/console/conversations/{id}/assignee", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assigneeId\":2,\"reason\":\"직접 인수\"}"))
                .andExpect(status().isForbidden());

        jdbc.update("UPDATE organization_members SET available_for_assignment=FALSE WHERE organization_id=1 AND user_id=2");
        mvc.perform(patch("/api/console/conversations/{id}/assignee", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assigneeId\":2,\"reason\":\"업무 배정\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNEE_NOT_AVAILABLE"));

        jdbc.update("UPDATE organization_members SET available_for_assignment=TRUE WHERE organization_id=1 AND user_id=2");
        mvc.perform(patch("/api/console/conversations/{id}/assignee", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assigneeId\":2,\"reason\":\"업무 배정\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.assignedUserId").value(2))
                .andExpect(jsonPath("$.conversation.nextActor").value("AGENT"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_assignment_history WHERE conversation_id=?",
                Integer.class, caseId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_id=? AND event_type='CASE_ASSIGNED'",
                Integer.class, caseId)).isEqualTo(1);
    }

    @Test
    void messageAuthorCanEditAndManagerCanSoftDeleteWithAudit() throws Exception {
        long caseId = createCase();
        String response = mvc.perform(post("/api/console/conversations/{id}/messages", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"초기 답변\",\"internal\":false}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long messageId = objectMapper.readTree(response).path("messages").get(1).path("id").asLong();

        mvc.perform(patch("/api/console/messages/{id}", messageId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"권한 없는 수정\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(patch("/api/console/messages/{id}", messageId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"수정된 답변\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages[1].body").value("수정된 답변"))
                .andExpect(jsonPath("$.messages[1].editedAt").exists());

        mvc.perform(delete("/api/console/messages/{id}", messageId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages[1].body").value("삭제된 메시지입니다."))
                .andExpect(jsonPath("$.messages[1].deletedAt").exists());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE aggregate_id=? AND event_type IN ('MESSAGE_EDITED','MESSAGE_DELETED')",
                Integer.class, caseId)).isEqualTo(2);
    }

    @Test
    void closedCustomerCanSubmitSatisfactionExactlyOnce() throws Exception {
        long caseId = createCase();
        addAgentAnswer(caseId);
        transitionToResolved(caseId);
        mvc.perform(post("/api/customer/conversations/{id}/resolution", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolved\":true}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/customer/conversations/{id}/satisfaction", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"score\":5,\"comment\":\"빠르게 해결됐어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.score").value(5));

        mvc.perform(post("/api/customer/conversations/{id}/satisfaction", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"score\":4}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SATISFACTION_ALREADY_SUBMITTED"));
    }

    private long createCase() throws Exception {
        String response = mvc.perform(post("/api/customer/conversations")
                        .header("X-Organization-Id", 1)
                        .header("X-Customer-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"subject":"배송 위치 문의","message":"제 주문은 지금 어디에 있나요?"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.status").value("IN_PROGRESS"))
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("conversation").path("id").asLong();
    }

    private void addAgentAnswer(long caseId) throws Exception {
        mvc.perform(post("/api/console/conversations/{id}/messages", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"현재 배송 준비 중입니다.\",\"internal\":false}"))
                .andExpect(status().isOk());
    }

    private void transitionToResolved(long caseId) throws Exception {
        mvc.perform(patch("/api/console/conversations/{id}/status", caseId)
                        .header("X-Organization-Id", 1)
                        .header("X-Actor-Id", 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"reason\":\"답변 완료\"}"))
                .andExpect(status().isOk());
    }

    private int count(String table, long conversationId) {
        String aggregateColumn = table.equals("audit_events") || table.equals("outbox_events")
                ? "aggregate_id"
                : "conversation_id";
        if (table.equals("conversations")) {
            aggregateColumn = "id";
        }
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + aggregateColumn + " = ?", Integer.class, conversationId);
    }
}
