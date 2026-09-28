package com.relayops.commerce;

import com.relayops.conversation.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** ADR-049: 거절 사유 코드(A-1)와 출고 전 취소의 환급 기한(A-2, LEGAL L-17). 승인 구조(ADR-038)는 그대로다. */
@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class CancellationLegalIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired CancellationService service;
    @Autowired ConversationService conversations;
    @Autowired MockMvc mvc;

    @BeforeEach
    void prepare() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT')");
        db.update("INSERT INTO organization_settings(organization_id,agent_cancellation_limit_krw) VALUES(1,0)"); // 팀장 예외 승인 경로
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'one','A'),(2,1,'two','B')");
        db.update("INSERT INTO policy_documents(id,organization_id,title) VALUES(1,1,'Cancellation')");
        db.update("""
                INSERT INTO policy_versions(id,organization_id,policy_id,version,status,effective_from,allows_cancellation,body)
                VALUES(1,1,1,1,'APPROVED',CURRENT_TIMESTAMP-INTERVAL '1 day',TRUE,'Full cancellation before shipment')
                """);
        for (int order = 1; order <= 2; order++) {
            db.update("INSERT INTO orders(id,organization_id,customer_id,order_number,status,amount) VALUES(?,1,?,?,'PAID',50000)",
                    order, order, "O-" + order);
            db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,?,'Bag',1,50000)", order);
            db.update("INSERT INTO payments VALUES(?,1,'PAID',50000,CURRENT_TIMESTAMP)", order);
            db.update("INSERT INTO fulfillments(order_id,organization_id,status) VALUES(?,1,'READY')", order);
            db.update("INSERT INTO mock_commerce_orders(organization_id,order_id,amount) VALUES(1,?,50000)", order);
        }
    }

    @Test
    void rejectionNeedsAnAllowedReasonCode() throws Exception {
        long caseId = createCase(1);
        var view = service.request(1, 1, caseId, 1, 1, "k-1", "고객 요청");

        decide(view.approvalId(), "1", "{\"decision\":\"REJECTED\",\"reason\":\"한도 초과\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REJECTION_REASON_REQUIRED"));
        decide(view.approvalId(), "1", "{\"decision\":\"REJECTED\",\"reasonCode\":\"AGENT_LIMIT_EXCEEDED\",\"reason\":\"한도 초과\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REJECTION_REASON"));
        // 권한 검사는 기존과 같다: 팀장 예외 승인 건을 상담사가 결정하지 못한다
        decide(view.approvalId(), "2", "{\"decision\":\"REJECTED\",\"reasonCode\":\"DUPLICATE_REQUEST\",\"reason\":\"중복\"}")
                .andExpect(status().isForbidden());
        assertThat(db.queryForObject("SELECT status FROM approvals WHERE id=?", String.class, view.approvalId())).isEqualTo("PENDING");

        decide(view.approvalId(), "1", "{\"decision\":\"REJECTED\",\"reasonCode\":\"EXCLUSION_APPLIES\",\"reason\":\"주문제작 서면 동의 확인(동의서 #12)\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.rejectionReasonCode").value("EXCLUSION_APPLIES"));
        assertThat(db.queryForObject("SELECT rejection_reason_code FROM approvals WHERE id=?", String.class, view.approvalId()))
                .isEqualTo("EXCLUSION_APPLIES");
        assertThat(db.queryForObject("SELECT status FROM orders WHERE id=1", String.class)).isEqualTo("PAID");
    }

    @Test
    void approvalIsUnchangedAndStoresNoReasonCode() throws Exception {
        long caseId = createCase(1);
        var view = service.request(1, 1, caseId, 1, 1, "k-1", "고객 요청");
        decide(view.approvalId(), "1", "{\"decision\":\"APPROVED\",\"reason\":\"정책 확인\"}").andExpect(status().isOk());
        assertThat(db.queryForObject("SELECT rejection_reason_code FROM approvals WHERE id=?", String.class, view.approvalId())).isNull();
        assertThat(db.queryForObject("SELECT status FROM orders WHERE id=1", String.class)).isEqualTo("CANCELED");
    }

    @Test
    void refundDueSkipsWeekendAndCalendarHolidays() {
        db.update("INSERT INTO organization_business_calendar VALUES(1,'2026-09-24',FALSE,'추석 연휴'),(1,'2026-09-25',FALSE,'추석')");
        long caseId = createCase(1);
        // 수요일 오전 10시(KST)에 취소 의사를 보냄 → 목·금 공휴일, 토·일 주말 → 월·화·수
        db.update("UPDATE messages SET created_at='2026-09-23T01:00:00Z' WHERE conversation_id=?", caseId);
        var view = service.request(1, 1, caseId, 1, 1, "k-1", "고객 요청");
        assertThat(view.withdrawalDeclaredOn()).isEqualTo(LocalDate.of(2026, 9, 23));
        assertThat(view.refundDueOn()).isEqualTo(LocalDate.of(2026, 9, 30));
    }

    @Test
    void overdueRefundComesFirstEvenIfRequestedLater() throws Exception {
        long overdue = createCase(1);
        long onTime = createCase(2);
        db.update("UPDATE messages SET created_at=CURRENT_TIMESTAMP-INTERVAL '20 days' WHERE conversation_id=?", overdue);
        service.request(1, 1, overdue, 1, 1, "k-1", "고객 요청");
        service.request(1, 1, onTime, 2, 1, "k-2", "고객 요청");
        // 기한이 남은 건이 더 오래 기다렸어도 환급 기한을 넘긴 건이 먼저다
        db.update("UPDATE approvals SET requested_at=CURRENT_TIMESTAMP-INTERVAL '2 hours' WHERE conversation_id=?", onTime);

        mvc.perform(get("/api/console/bootstrap").header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "EXCEPTION_APPROVAL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].id").value(overdue))
                .andExpect(jsonPath("$.conversations[0].refundOverdue").value(true))
                .andExpect(jsonPath("$.conversations[1].id").value(onTime))
                .andExpect(jsonPath("$.conversations[1].refundOverdue").value(false))
                .andExpect(jsonPath("$.conversations[1].refundDueOn").isNotEmpty());
    }

    @Test
    void expiredApprovalCaseKeepsTheRefundDeadline() throws Exception {
        long caseId = createCase(1);
        var view = service.request(1, 1, caseId, 1, 1, "k-1", "고객 요청");
        db.update("UPDATE approvals SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?", view.approvalId());
        assertThat(service.run(1, view.taskId(), 1L).approvalStatus()).isEqualTo("EXPIRED");
        assertThat(db.queryForObject("SELECT handoff_reason FROM conversations WHERE id=?", String.class, caseId))
                .isEqualTo("APPROVAL_EXPIRED");

        mvc.perform(get("/api/console/bootstrap").header("X-Organization-Id", 1).header("X-Actor-Id", 1)
                        .param("queue", "HUMAN_RESPONSE_REQUIRED"))
                .andExpect(jsonPath("$.conversations[0].id").value(caseId))
                .andExpect(jsonPath("$.conversations[0].refundDueOn").value(view.refundDueOn().toString()));
    }

    private long createCase(long customerId) {
        return conversations.create(1, customerId, "취소", "주문 취소해 주세요", null).conversation().id();
    }

    private org.springframework.test.web.servlet.ResultActions decide(long approvalId, String actor, String body) throws Exception {
        return mvc.perform(post("/api/console/approvals/{id}/decision", approvalId)
                .header("X-Organization-Id", 1).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
