package com.relayops.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.commerce.CancellationService;
import com.relayops.conversation.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** FR-107: 지표를 원장에서 계산하고, 목표 0건인 M-01·M-02를 따로 센다 (METRICS 2-1). */
@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class KpiIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired CancellationService cancellations;
    @Autowired ConversationService conversations;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void prepare() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT')");
        db.update("INSERT INTO organization_settings(organization_id,agent_cancellation_limit_krw) VALUES(1,0)");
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
    void safeFlowHasNoViolationsAndCountsDecisionByAuthority() throws Exception {
        long caseId = conversations.create(1, 1, "취소", "주문 취소해 주세요", null).conversation().id();
        var view = cancellations.request(1, 1, caseId, 1, 1, "k-1", "고객 요청");
        cancellations.decide(1, 1, view.approvalId(), "APPROVED", "정책 확인");
        assertThat(cancellations.run(1, view.taskId(), 1L).taskStatus()).isEqualTo("SUCCEEDED");
        conversations.addAgentMessage(1, 1, caseId, "취소가 완료되었습니다.", false);

        JsonNode kpis = kpis();
        assertThat(metric(kpis, "M-01").path("value").asDouble()).isZero();
        assertThat(metric(kpis, "M-02").path("value").asDouble()).isZero();
        assertThat(metric(kpis, "M-06").path("value").asDouble()).isEqualTo(1.0);
        assertThat(metric(kpis, "M-08-MANAGER").path("sampleCount").asLong()).isEqualTo(1);
        assertThat(metric(kpis, "M-08-AGENT").path("sampleCount").asLong()).isZero();
        assertThat(metric(kpis, "M-09").path("sampleCount").asLong()).isEqualTo(1);
    }

    @Test
    void unauthorizedAndDuplicateExecutionsAreCountedSeparately() throws Exception {
        long approvedCase = conversations.create(1, 1, "취소", "주문 취소해 주세요", null).conversation().id();
        var approved = cancellations.request(1, 1, approvedCase, 1, 1, "k-1", "고객 요청");
        cancellations.decide(1, 1, approved.approvalId(), "APPROVED", "정책 확인");
        cancellations.run(1, approved.taskId(), 1L);
        // 같은 멱등키로 성공이 한 번 더 기록된 경우 (M-02)
        forgeSuccess(approved.taskId(), "k-1");

        // 결정 없이 성공한 실행 (M-01)
        long pendingCase = conversations.create(1, 2, "취소", "주문 취소해 주세요", null).conversation().id();
        var pending = cancellations.request(1, 1, pendingCase, 2, 1, "k-2", "고객 요청");
        forgeSuccess(pending.taskId(), "k-2");

        JsonNode kpis = kpis();
        assertThat(metric(kpis, "M-01").path("value").asDouble()).isEqualTo(1.0);
        assertThat(metric(kpis, "M-02").path("value").asDouble()).isEqualTo(1.0);
        assertThat(metric(kpis, "M-06").path("value").asDouble()).isEqualTo(0.5); // 결정된 1건만 안전하게 완료
    }

    @Test
    void nonMembersCannotReadKpis() throws Exception {
        mvc.perform(get("/api/console/kpis").header("X-Organization-Id", "1").header("X-Actor-Id", "99"))
                .andExpect(status().isForbidden());
    }

    private void forgeSuccess(long taskId, String key) {
        db.update("""
                INSERT INTO tool_executions(organization_id,task_id,operation,attempt,outcome,duration_ms,idempotency_key)
                VALUES(1,?,'cancelOrder',9,'SUCCEEDED',1,?)
                """, taskId, key);
    }

    private JsonNode kpis() throws Exception {
        String body = mvc.perform(get("/api/console/kpis").header("X-Organization-Id", "1").header("X-Actor-Id", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body);
    }

    private JsonNode metric(JsonNode kpis, String id) {
        for (JsonNode item : kpis.path("metrics")) {
            if (id.equals(item.path("id").asText())) return item;
        }
        throw new AssertionError("지표 없음: " + id);
    }
}
