package com.relayops.ax;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** FR-104·FR-105 상담 보조: 콘솔 상세에만 싣고 고객 API에는 내부 값이 나가지 않는다 (ADR-047, DOMAIN 5-1). */
@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class AgentAssistIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    private static final String SUMMARY = "고객이 배송 분실을 의심한다. 택배사 확인은 아직 하지 않았다.";
    private static final String DRAFT = "택배사에 배송 상태를 확인한 뒤 다시 안내드리겠습니다.";

    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired ConversationService conversations;
    @Autowired AxRoutingService routes;
    long caseId;

    @BeforeEach
    void prepare() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT')");
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1)");
        db.update("INSERT INTO organization_auto_reply_intents VALUES(1,'SHIPPING_STATUS'),(1,'POLICY_QUESTION')");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'one','Demo customer')");
        db.update("INSERT INTO policy_documents(id,organization_id,code,title) VALUES(1,1,'POL-SHIP-01','배송 안내')");
        db.update("""
                INSERT INTO policy_versions(id,organization_id,policy_id,version,status,effective_from,allows_cancellation,body)
                VALUES(1,1,1,1,'APPROVED',CURRENT_TIMESTAMP-INTERVAL '1 day',TRUE,'배송과 취소 정책')
                """);
        db.update("INSERT INTO policy_index_entries VALUES(1,1,'policy-index-v1','ACTIVE',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO policy_cs_types VALUES(1,1,'B1')");
        db.update("INSERT INTO orders(id,organization_id,customer_id,order_number,status,amount) VALUES(1,1,1,'O-1','PAID',50000)");
        db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,1,'Bag',1,50000)");
        db.update("INSERT INTO payments VALUES(1,1,'PAID',50000,CURRENT_TIMESTAMP)");
        db.update("""
                INSERT INTO fulfillments(order_id,organization_id,status,tracking_number,carrier,shipped_at)
                VALUES(1,1,'SHIPPED','TRACK-1','대한택배',CURRENT_TIMESTAMP-INTERVAL '1 day')
                """);
        db.update("INSERT INTO mock_commerce_orders(organization_id,order_id,amount) VALUES(1,1,50000)");
        caseId = conversations.create(1, 1, "배송 문의", "택배가 분실된 것 같아요.", null).conversation().id();
    }

    @Test
    void handoffPutsAssistOnConsoleDetailOnly() throws Exception {
        ObjectNode request = request("SHIPPING_STATUS", "ESCALATE", "B2");
        routes.route(1, caseId, request);

        JsonNode assist = console(caseId).path("agentAssist");
        assertThat(assist.path("reasonCode").asText()).isEqualTo("HUMAN_JUDGMENT_REQUIRED");
        assertThat(assist.path("csType").asText()).isEqualTo("B2");
        JsonNode evidence = assist.path("evidence").get(0);
        assertThat(evidence.path("policyCode").asText()).isEqualTo("POL-SHIP-01");
        assertThat(evidence.path("version").asInt()).isEqualTo(1);
        assertThat(evidence.path("excerpt").asText()).isEqualTo("분실 시 택배사 확인 후 안내");
        assertThat(evidence.path("currentlyValid").asBoolean()).isTrue();
        assertThat(assist.path("orderFacts").path("orderNumber").asText()).isEqualTo("O-1");
        assertThat(assist.path("orderFacts").path("fulfillmentStatus").asText()).isEqualTo("SHIPPED");
        assertThat(assist.path("summary").asText()).isEqualTo(SUMMARY);
        assertThat(assist.path("recommendedAction").asText()).isEqualTo("ESCALATE");
        assertThat(assist.path("referenceKnowledge").get(0).path("id").asText()).isEqualTo("DELIVERY_INCIDENT");
        assertThat(assist.path("draftResponse").asText()).isEqualTo(DRAFT);
        assertThat(assist.path("uncertainties")).isEmpty(); // 주문·근거·유형·확신도가 모두 확인됨

        String customer = customer(caseId);
        for (String hidden : List.of("agentAssist", "handoffReason", "HUMAN_JUDGMENT_REQUIRED", "automationMode",
                "autoReplyBlocked", "nextActor", "assignedUserId", "senderId", "analysisRunId", "draftResponse",
                "referenceKnowledge", SUMMARY, DRAFT)) {
            assertThat(customer).as("고객 API에 %s 노출", hidden).doesNotContain(hidden);
        }
        assertThat(json.readTree(customer).path("conversation").path("status").asText()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void uncertaintiesComeFromTheLedgerNotFromAi() throws Exception {
        db.update("UPDATE policy_index_entries SET status='RETIRED'");
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", "UNKNOWN");
        request.withObject("analysis").put("confidence", 0.3);
        request.remove("orderId");
        routes.route(1, caseId, request);

        JsonNode assist = console(caseId).path("agentAssist");
        assertThat(codes(assist.path("uncertainties")))
                .contains("ORDER_NOT_LINKED", "EVIDENCE_NOT_CURRENT", "CS_TYPE_UNKNOWN", "LOW_CONFIDENCE");
        assertThat(assist.path("orderFacts").isMissingNode()).isTrue();
    }

    @Test
    void approvalShowsTheTransactionStateThatWouldChange() throws Exception {
        db.update("UPDATE fulfillments SET status='READY', tracking_number=NULL, carrier=NULL, shipped_at=NULL WHERE order_id=1");
        ObjectNode request = request("ORDER_CANCELLATION", "REQUEST_CANCELLATION_APPROVAL", "UNKNOWN");
        request.put("requestedOperation", "FULL_ORDER_CANCELLATION").put("idempotencyKey", "assist-cancel-1");
        request.withObject("analysis").put("riskLevel", "HIGH").put("requiresApproval", true);
        routes.route(1, caseId, request);

        JsonNode assist = console(caseId).path("agentAssist");
        assertThat(assist.path("route").asText()).isEqualTo("R3_APPROVAL");
        JsonNode pending = assist.path("pendingTransactions").get(0);
        assertThat(pending.path("operation").asText()).isEqualTo("FULL_ORDER_CANCELLATION");
        assertThat(pending.path("requiredAuthority").asText()).isEqualTo("AGENT");
        assertThat(pending.path("approvalStatus").asText()).isEqualTo("PENDING");
        assertThat(pending.path("changes").toString())
                .contains("\"target\":\"ORDER\",\"from\":\"PAID\",\"to\":\"CANCELED\"")
                .contains("\"target\":\"PAYMENT\",\"from\":\"PAID\",\"to\":\"REFUNDED\"")
                .contains("\"target\":\"FULFILLMENT\",\"from\":\"READY\",\"to\":\"CANCELED\"");
        assertThat(customer(caseId)).doesNotContain("pendingTransactions").doesNotContain("requiredAuthority");
    }

    @Test
    void failureShowsConfirmedContextAndReasonWithoutDraft() throws Exception {
        // 스키마 위반 응답에 초안이 들어 있어도 R4에서는 상담사에게 넣지 않는다
        ObjectNode invalid = request("SHIPPING_STATUS", "ESCALATE", "B2");
        invalid.withObject("analysis").remove("summary");
        routes.route(1, caseId, invalid);

        JsonNode assist = console(caseId).path("agentAssist");
        assertThat(assist.path("route").asText()).isEqualTo("R4_FAILURE");
        assertThat(assist.path("reasonCode").asText()).isEqualTo("INVALID_AI_OUTPUT");
        assertThat(assist.path("failureStage").asText()).isEqualTo("SCHEMA");
        assertThat(assist.path("orderFacts").path("orderNumber").asText()).isEqualTo("O-1");
        assertThat(codes(assist.path("uncertainties"))).contains("AI_ANALYSIS_FAILED");
        assertThat(assist.has("draftResponse")).isFalse();
        assertThat(assist.has("summary")).isFalse();
        assertThat(assist.has("recommendedAction")).isFalse();
        assertThat(assist.path("draftUnavailableReason").asText()).isNotBlank();
        assertThat(console(caseId).toString()).doesNotContain(DRAFT);
    }

    @Test
    void directAutoAnswerHasNoAssist() throws Exception {
        routes.route(1, caseId, request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", "B1"));
        JsonNode assist = console(caseId).path("agentAssist");
        assertThat(assist.isMissingNode() || assist.isNull()).isTrue();
    }

    @Test
    void referenceKnowledgeTableIsValidatedAtStartup() {
        assertThatThrownBy(() -> new AgentReferenceKnowledge("""
                groups:
                  - { id: A, name: a, csTypes: [B2], evidence: e, standard: s, nextSteps: n }
                  - { id: B, name: b, csTypes: [B2], evidence: e, standard: s, nextSteps: n }
                """)).hasMessageContaining("두 묶음");
        assertThatThrownBy(() -> new AgentReferenceKnowledge("""
                groups:
                  - { id: A, name: a, csTypes: [Z9], evidence: e, standard: s, nextSteps: n }
                """)).hasMessageContaining("알 수 없는 유형");
    }

    private JsonNode console(long id) throws Exception {
        String body = mvc.perform(get("/api/console/conversations/{id}", id)
                        .header("X-Organization-Id", "1").header("X-Actor-Id", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body);
    }

    private String customer(long id) throws Exception {
        return mvc.perform(get("/api/customer/conversations/{id}", id)
                        .header("X-Organization-Id", "1").header("X-Customer-Id", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private List<String> codes(JsonNode items) {
        List<String> codes = new ArrayList<>();
        items.forEach(item -> codes.add(item.path("code").asText()));
        return codes;
    }

    private ObjectNode request(String intent, String action, String csType) {
        ObjectNode root = json.createObjectNode();
        root.put("orderId", 1);
        ObjectNode analysis = root.putObject("analysis");
        analysis.put("runId", UUID.randomUUID().toString());
        analysis.put("summary", SUMMARY);
        analysis.put("intent", intent).put("csType", csType).put("confidence", 0.9).put("sentiment", "NEUTRAL");
        analysis.putArray("sentimentSignals");
        analysis.putArray("signalMessageIds");
        analysis.put("riskLevel", "LOW").put("recommendedAction", action).put("requiresApproval", false);
        analysis.put("draftResponse", DRAFT);
        analysis.putArray("evidence").addObject().put("policyId", 1).put("policyVersionId", 1).put("version", "v1")
                .put("indexVersion", "policy-index-v1").put("sourceRef", "POL-SHIP-01#1")
                .put("excerpt", "분실 시 택배사 확인 후 안내");
        analysis.put("provider", "local").put("model", "test-model").put("promptVersion", "v1").put("durationMs", 10);
        return root;
    }
}
