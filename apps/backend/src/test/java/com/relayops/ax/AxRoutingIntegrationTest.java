package com.relayops.ax;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "relayops.commerce.worker-enabled=false")
@Testcontainers
class AxRoutingIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired ConversationService conversations;
    @Autowired AxRoutingService routes;
    @Autowired CsRouteMap routeMap;
    @Autowired ContextSnapshotService snapshots;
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
        db.update("INSERT INTO policy_documents(id,organization_id,title) VALUES(1,1,'Delivery')");
        db.update("""
                INSERT INTO policy_versions(id,organization_id,policy_id,version,status,effective_from,allows_cancellation,body)
                VALUES(1,1,1,1,'APPROVED',CURRENT_TIMESTAMP-INTERVAL '1 day',TRUE,'Delivery and cancellation policy')
                """);
        db.update("INSERT INTO policy_index_entries VALUES(1,1,'policy-index-v1','ACTIVE',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO policy_cs_types VALUES(1,1,'B1'),(1,1,'B5'),(1,1,'C1'),(1,1,'C3'),(1,1,'C4')");
        db.update("INSERT INTO orders(id,organization_id,customer_id,order_number,status,amount) VALUES(1,1,1,'O-1','PAID',50000)");
        db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,1,'Bag',1,50000)");
        db.update("INSERT INTO payments VALUES(1,1,'PAID',50000,CURRENT_TIMESTAMP)");
        db.update("""
                INSERT INTO fulfillments(order_id,organization_id,status,tracking_number,carrier,shipped_at)
                VALUES(1,1,'SHIPPED','TRACK-1','대한택배',CURRENT_TIMESTAMP-INTERVAL '1 day')
                """);
        db.update("INSERT INTO order_returns(order_id,organization_id) VALUES(1,1)"); // 반품 접수, 아직 도착 전
        db.update("INSERT INTO mock_commerce_orders(organization_id,order_id,amount) VALUES(1,1,50000)");
        caseId = createCase("제 주문 지금 어디쯤 왔나요?");
    }

    @Test
    void safeShippingAnswerIsSentOnceWithEvidenceAndResolved() {
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.91, "NEUTRAL");
        AxRoutingService.Decision first = routes.route(1, caseId, request);
        AxRoutingService.Decision duplicate = routes.route(1, caseId, request);

        assertThat(first.route()).isEqualTo("R1_AUTO");
        assertThat(first.autoSent()).isTrue();
        assertThat(duplicate.messageId()).isEqualTo(first.messageId());
        assertThat(value("SELECT status FROM conversations WHERE id=?", caseId)).isEqualTo("RESOLVED");
        assertThat(value("SELECT automation_purpose FROM messages WHERE id=?", first.messageId())).isEqualTo("AUTO_ANSWER");
        assertThat(count("SELECT count(*) FROM message_policy_evidence WHERE message_id=?", first.messageId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM messages WHERE analysis_run_id=?", first.analysisRunId())).isEqualTo(1);
    }

    @Test
    void lowConfidenceBlocksReplyAndCreatesEscalationLedger() {
        AxRoutingService.Decision decision = routes.route(1, caseId,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.42, "NEUTRAL"));

        assertHandoff(decision, "LOW_CONFIDENCE");
        assertThat(count("SELECT count(*) FROM audit_events WHERE event_type='CONVERSATION_ESCALATED'", new Object[]{})).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='conversation.escalated'", new Object[]{})).isEqualTo(1);
    }

    @Test
    void missingOrderAsksOnceThenHandsOff() {
        ObjectNode firstRequest = request("SHIPPING_STATUS", "ASK_CUSTOMER_INFO", 0.9, "NEUTRAL");
        firstRequest.remove("orderId");
        AxRoutingService.Decision first = routes.route(1, caseId, firstRequest);
        assertThat(first.disposition()).isEqualTo("CLARIFY");
        assertThat(value("SELECT status FROM conversations WHERE id=?", caseId)).isEqualTo("SNOOZED");

        conversations.addCustomerMessage(1, 1, caseId, "주문번호를 모르겠어요.");
        ObjectNode secondRequest = request("SHIPPING_STATUS", "ASK_CUSTOMER_INFO", 0.9, "NEUTRAL");
        secondRequest.remove("orderId");
        AxRoutingService.Decision second = routes.route(1, caseId, secondRequest);
        assertHandoff(second, "MISSING_CONTEXT");
        assertThat(count("SELECT count(*) FROM messages WHERE automation_purpose='CLARIFICATION'", new Object[]{})).isEqualTo(1);
    }

    @Test
    void explicitHumanRequestHandsOffButPastReferenceDoesNot() {
        long humanCase = createCase("AI 말고 상담원 연결해 주세요.");
        AxRoutingService.Decision handoff = routes.route(1, humanCase,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL"));
        assertHandoff(handoff, "HUMAN_REQUESTED");

        long pastCase = createCase("상담사님이 전에 알려주신 대로 했어요. 배송 위치를 확인해 주세요.");
        AxRoutingService.Decision auto = routes.route(1, pastCase,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL"));
        assertThat(auto.route()).isEqualTo("R1_AUTO");
    }

    @Test
    void firstMildNegativeRecoversButThreatHandsOff() {
        long mildCase = createCase("배송이 늦어서 답답하네요. 언제 도착하나요?");
        ObjectNode mild = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEGATIVE");
        mild.withObject("analysis").withArray("sentimentSignals").add("HONORIFIC_BREAK");
        AxRoutingService.Decision recovered = routes.route(1, mildCase, mild);
        assertThat(recovered.route()).isEqualTo("R1_AUTO");
        assertThat(value("SELECT automation_purpose FROM messages WHERE id=?", recovered.messageId())).isEqualTo("RECOVERY");

        long threatCase = createCase("장난하냐. 다시 이딴 식으로 답하면 가만 안 둔다.");
        ObjectNode threat = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEGATIVE");
        threat.withObject("analysis").withArray("sentimentSignals").add("THREAT");
        assertHandoff(routes.route(1, threatCase, threat), "NEGATIVE_SENTIMENT");
    }

    @Test
    void legalActionHandsOffButPolicyReferenceCanAutoAnswer() {
        long actionCase = createCase("오늘 공정위에 신고하겠습니다.");
        assertHandoff(routes.route(1, actionCase,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")), "LEGAL_REVIEW_REQUIRED");

        long referenceCase = createCase("소비자원에서 안내하는 환불 기준이 궁금합니다.");
        assertThat(routes.route(1, referenceCase,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");
    }

    @Test
    void automationExclusionIsIndependentFromVipPriority() {
        db.update("UPDATE customers SET tier='VIP' WHERE id=1");
        assertThat(routes.route(1, caseId,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");

        long excludedCase = createCase("배송 위치를 알려주세요.");
        db.update("UPDATE customers SET automation_excluded=TRUE WHERE id=1");
        assertHandoff(routes.route(1, excludedCase,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")),
                "AUTOMATION_EXCLUDED_CUSTOMER");
    }

    @Test
    void repeatedIntentWithoutNewOrderContextHandsOffAtThirdMessage() {
        long firstMessage = latestCustomerMessage(caseId);
        seedRun("old-1", firstMessage, "SHIPPING_STATUS");
        long secondMessage = addCustomer(caseId, "아직도 배송 안 왔는데요.");
        seedRun("old-2", secondMessage, "SHIPPING_STATUS");
        addCustomer(caseId, "배송 진행이 어떻게 되나요?");

        assertHandoff(routes.route(1, caseId,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")),
                "REPEATED_WITHOUT_PROGRESS");
    }

    @Test
    void twoCustomerRepliesAfterAutoReplyHandOff() {
        db.update("""
                INSERT INTO messages(organization_id,conversation_id,sender_type,generated_by,is_internal,automation_purpose,body)
                VALUES(1,?,'AGENT','AI',FALSE,'AUTO_ANSWER','답변')
                """, caseId);
        addCustomer(caseId, "아직 안 됐어요.");
        addCustomer(caseId, "계속 안 돼요.");
        assertHandoff(routes.route(1, caseId,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")),
                "AUTO_REPLY_NOT_LANDING");
    }

    @Test
    void fullCancellationCreatesApprovalButDoesNotExecuteTool() {
        db.update("UPDATE fulfillments SET status='READY' WHERE order_id=1");
        ObjectNode request = request("ORDER_CANCELLATION", "REQUEST_CANCELLATION_APPROVAL", 0.9, "NEUTRAL");
        request.put("requestedOperation", "FULL_ORDER_CANCELLATION");
        request.put("idempotencyKey", "ax-cancel-1");
        request.withObject("analysis").put("riskLevel", "HIGH").put("requiresApproval", true);
        AxRoutingService.Decision decision = routes.route(1, caseId, request);

        assertThat(decision.route()).isEqualTo("R3_APPROVAL");
        assertThat(decision.taskId()).isNotNull();
        assertThat(decision.requiredAuthority()).isEqualTo("AGENT"); // 50,000원 ≤ 상담사 위임 한도
        assertThat(value("SELECT next_actor FROM conversations WHERE id=?", caseId)).isEqualTo("TEAM_LEAD"); // 미배정
        assertThat(value("SELECT status FROM approvals WHERE id=?", decision.approvalId())).isEqualTo("PENDING");
        assertThat(value("SELECT status FROM orders WHERE id=1", new Object[]{})).isEqualTo("PAID");
        assertThat(count("SELECT count(*) FROM tool_executions", new Object[]{})).isZero();
    }

    @Test
    void invalidOutputAndProviderFailureUseR4WithoutPublicReply() {
        ObjectNode invalid = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        invalid.withObject("analysis").remove("sentimentSignals");
        assertHandoff(routes.route(1, caseId, invalid), "INVALID_AI_OUTPUT");

        long providerCase = createCase("배송을 확인해 주세요.");
        ObjectNode failure = json.createObjectNode().put("failureCode", "PROVIDER_FAILURE").put("orderId", 1);
        AxRoutingService.Decision failed = routes.route(1, providerCase, failure);
        assertThat(failed.route()).isEqualTo("R4_FAILURE");
        assertThat(failed.reasonCode()).isEqualTo("PROVIDER_FAILURE");
        assertThat(count("SELECT count(*) FROM messages WHERE conversation_id=? AND generated_by='AI' AND is_internal=FALSE", providerCase)).isZero();
    }

    @Test
    void staleIndexOrPolicyVersionIsRejected() {
        ObjectNode stale = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        ((ObjectNode) stale.path("analysis").path("evidence").get(0)).put("indexVersion", "stale-index");
        assertHandoff(routes.route(1, caseId, stale), "NO_POLICY_EVIDENCE");
    }

    @Test
    void readOnlyIntentAndRecommendedActionMustAgree() {
        assertHandoff(routes.route(1, caseId,
                request("SHIPPING_STATUS", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")), "UNCLASSIFIED");
    }

    @Test
    void everyCsTypeFollowsRouteMap() { // RT-01, RT-04
        for (CsRouteMap.Entry entry : routeMap.types().values()) {
            long typeCase = createCase("문의드립니다.");
            boolean guide = entry.route() == CsRouteMap.Route.GUIDE_ONLY;
            ObjectNode request = guide
                    ? request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")
                    : request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
            request.withObject("analysis").put("csType", entry.code());
            AxRoutingService.Decision decision = routes.route(1, typeCase, request);

            assertThat(value("SELECT cs_type FROM ax_analysis_runs WHERE id=?", decision.analysisRunId()))
                    .isEqualTo(entry.code());
            if (entry.route() == CsRouteMap.Route.HUMAN_HANDOFF) {
                assertHandoff(decision, "HUMAN_JUDGMENT_REQUIRED");
                String expectedPriority = entry.priority() == CsRouteMap.Priority.URGENT ? "HIGH" : "NORMAL";
                assertThat(value("SELECT priority FROM conversations WHERE id=?", typeCase))
                        .as(entry.code()).isEqualTo(expectedPriority);
            } else {
                assertThat(decision.route()).as(entry.code()).isEqualTo("R1_AUTO");
            }
        }
        assertThat(routeMap.types()).hasSize(27);
    }

    @Test
    void unknownOrMissingCsTypeNeverAutoAnswers() { // RT-02
        ObjectNode unknown = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.95, "NEUTRAL");
        unknown.withObject("analysis").put("csType", "UNKNOWN");
        assertHandoff(routes.route(1, caseId, unknown), "UNCLASSIFIED");

        long missingCase = createCase("배송 확인 부탁드립니다.");
        ObjectNode missing = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.95, "NEUTRAL");
        missing.withObject("analysis").remove("csType");
        AxRoutingService.Decision decision = routes.route(1, missingCase, missing);
        assertHandoff(decision, "UNCLASSIFIED");
        assertThat(value("SELECT cs_type FROM ax_analysis_runs WHERE id=?", decision.analysisRunId())).isEqualTo("UNKNOWN");
    }

    @Test
    void unknownCsTypeAsksOnceThenHandsOff() { // RT-02 추가 질문 1회
        ObjectNode first = request("OTHER", "ASK_CUSTOMER_INFO", 0.9, "NEUTRAL");
        first.remove("orderId");
        assertThat(routes.route(1, caseId, first).disposition()).isEqualTo("CLARIFY");

        conversations.addCustomerMessage(1, 1, caseId, "그냥 확인해 주세요.");
        ObjectNode second = request("OTHER", "ASK_CUSTOMER_INFO", 0.9, "NEUTRAL");
        second.remove("orderId");
        assertHandoff(routes.route(1, caseId, second), "UNCLASSIFIED");
    }

    @Test
    void csTypeOutsideRouteMapUsesDefaultRoute() { // RT-03
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.95, "NEUTRAL");
        request.withObject("analysis").put("csType", "Z9");
        assertHandoff(routes.route(1, caseId, request), "UNCLASSIFIED");
    }

    @Test
    void transactionChangeNeedsApprovalEvenWhenCsTypeIsAutomatic() { // RT-05
        db.update("UPDATE fulfillments SET status='READY' WHERE order_id=1");
        ObjectNode request = request("ORDER_CANCELLATION", "REQUEST_CANCELLATION_APPROVAL", 0.99, "NEUTRAL");
        request.put("requestedOperation", "FULL_ORDER_CANCELLATION");
        request.put("idempotencyKey", "ax-cancel-rt05");
        request.withObject("analysis").put("csType", "B1").put("riskLevel", "HIGH").put("requiresApproval", true);
        AxRoutingService.Decision decision = routes.route(1, caseId, request);

        assertThat(decision.route()).isEqualTo("R3_APPROVAL");
        assertThat(decision.autoSent()).isFalse();
        assertThat(count("SELECT count(*) FROM tool_executions", new Object[]{})).isZero();
    }

    @Test
    void guideOnlyTypeCannotSendOrderStatusAnswer() {
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.95, "NEUTRAL");
        request.withObject("analysis").put("csType", "B5");
        assertHandoff(routes.route(1, caseId, request), "UNCLASSIFIED");
    }

    @Test
    void summaryIsRequiredAndHandoffNoteCarriesIt() { // 4.1 요약 필수화
        ObjectNode noSummary = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        noSummary.withObject("analysis").remove("summary");
        AxRoutingService.Decision invalid = routes.route(1, caseId, noSummary);
        assertHandoff(invalid, "INVALID_AI_OUTPUT");
        assertThat(value("SELECT failure_stage FROM ax_analysis_runs WHERE id=?", invalid.analysisRunId())).isEqualTo("SCHEMA");

        long lowCase = createCase("배송 확인 부탁드립니다.");
        AxRoutingService.Decision low = routes.route(1, lowCase,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.3, "NEUTRAL"));
        assertThat(value("SELECT body FROM messages WHERE id=?", low.messageId()))
                .contains("LOW_CONFIDENCE").contains("AI 요약: 고객이 주문 상태를 문의했다.");
    }

    @Test
    void failureStageSeparatesProviderSchemaContentAndCallContract() { // 4.2.1
        ObjectNode content = json.createObjectNode().put("runId", "failure-content-1").put("orderId", 1)
                .put("failureCode", "INVALID_AI_OUTPUT").put("failureStage", "CONTENT");
        content.putObject("failureDetail").put("stage", "CONTENT");
        AxRoutingService.Decision first = routes.route(1, caseId, content);
        AxRoutingService.Decision duplicate = routes.route(1, caseId, content);
        assertThat(first.route()).isEqualTo("R4_FAILURE");
        assertThat(first.reasonCode()).isEqualTo("INVALID_AI_OUTPUT");
        assertThat(duplicate.analysisRunId()).isEqualTo(first.analysisRunId());
        assertThat(value("SELECT failure_stage FROM ax_analysis_runs WHERE id=?", first.analysisRunId())).isEqualTo("CONTENT");
        assertThat(count("SELECT count(*) FROM messages WHERE conversation_id=? AND sender_type='SYSTEM'", caseId)).isEqualTo(1);

        long unknownCase = createCase("배송 확인 부탁드립니다.");
        ObjectNode unknown = json.createObjectNode().put("orderId", 1)
                .put("failureCode", "INVALID_AI_OUTPUT").put("failureStage", "SOMETHING_ELSE");
        AxRoutingService.Decision guessed = routes.route(1, unknownCase, unknown);
        assertThat(value("SELECT failure_stage FROM ax_analysis_runs WHERE id=?", guessed.analysisRunId())).isEqualTo("CALL_CONTRACT");

        long providerCase = createCase("배송 확인 부탁드립니다.");
        ObjectNode provider = json.createObjectNode().put("orderId", 1).put("failureCode", "PROVIDER_FAILURE");
        AxRoutingService.Decision failed = routes.route(1, providerCase, provider);
        assertThat(value("SELECT failure_stage FROM ax_analysis_runs WHERE id=?", failed.analysisRunId())).isEqualTo("PROVIDER");
    }

    @Test
    void unchangedContextStillAutoAnswers() { // 4.2.2
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        request.put("contextSnapshotId", snapshots.capture(1, caseId, latestCustomerMessage(caseId), 1L));
        AxRoutingService.Decision decision = routes.route(1, caseId, request);
        assertThat(decision.route()).isEqualTo("R1_AUTO");
        assertThat(decision.autoSent()).isTrue();
    }

    @Test
    void newCustomerMessageOrHumanReplyDiscardsOldAnalysis() { // 4.2.2
        long original = latestCustomerMessage(caseId);
        long snapshot = snapshots.capture(1, caseId, original, 1L);
        addCustomer(caseId, "아 그리고 주소도 바꾸고 싶어요.");
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        request.put("triggerMessageId", original).put("contextSnapshotId", snapshot);
        AxRoutingService.Decision stale = routes.route(1, caseId, request);
        assertThat(stale.disposition()).isEqualTo("STALE_DISCARDED");
        assertThat(stale.reasonCode()).isEqualTo("NEW_CUSTOMER_MESSAGE");
        assertThat(count("SELECT count(*) FROM messages WHERE conversation_id=? AND generated_by='AI'", caseId)).isZero();
        assertThat(value("SELECT handoff_reason FROM conversations WHERE id=?", caseId)).isNull();

        long humanCase = createCase("배송 확인 부탁드립니다.");
        long humanSnapshot = snapshots.capture(1, humanCase, latestCustomerMessage(humanCase), 1L);
        db.update("""
                INSERT INTO messages(organization_id,conversation_id,sender_type,sender_id,generated_by,is_internal,body)
                VALUES(1,?,'AGENT',2,'HUMAN',FALSE,'제가 확인해 드릴게요.')
                """, humanCase);
        ObjectNode late = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        late.put("contextSnapshotId", humanSnapshot);
        AxRoutingService.Decision discarded = routes.route(1, humanCase, late);
        assertThat(discarded.reasonCode()).isEqualTo("HUMAN_REPLIED");
        assertThat(discarded.autoSent()).isFalse();

        ObjectNode lateFailure = json.createObjectNode().put("orderId", 1).put("failureCode", "PROVIDER_FAILURE")
                .put("contextSnapshotId", humanSnapshot);
        assertThat(routes.route(1, humanCase, lateFailure).disposition()).isEqualTo("STALE_DISCARDED");
        assertThat(value("SELECT handoff_reason FROM conversations WHERE id=?", humanCase)).isNull();
    }

    @Test
    void orderChangeDuringAnalysisHandsOffWithContextChanged() { // 4.2.2
        long snapshot = snapshots.capture(1, caseId, latestCustomerMessage(caseId), 1L);
        db.update("UPDATE fulfillments SET status='DELIVERED' WHERE order_id=1");
        ObjectNode request = request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL");
        request.put("contextSnapshotId", snapshot);
        assertHandoff(routes.route(1, caseId, request), "CONTEXT_CHANGED");
        assertThat(count("SELECT count(*) FROM audit_events WHERE event_type='AX_ANALYSIS_DISCARDED'", new Object[]{})).isEqualTo(1);
    }

    @Test
    void escalatedOutcomeCannotBeWrittenAnymore() { // 7절 종료값
        assertThatThrownBy(() -> db.update("UPDATE conversations SET resolution_outcome='ESCALATED' WHERE id=?", caseId))
                .hasMessageContaining("ESCALATED_OUTCOME_READ_ONLY");
    }

    @Test
    void shippingDelayNeedsConfirmedShipDateOrTracking() { // 설계서 7절 B1
        db.update("UPDATE fulfillments SET carrier=NULL WHERE order_id=1");
        long inTransit = createCase("배송이 아직 안 왔어요.");
        assertHandoff(routes.route(1, inTransit,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")), "MISSING_CONTEXT");

        db.update("UPDATE fulfillments SET status='READY', carrier=NULL, tracking_number=NULL, shipped_at=NULL WHERE order_id=1");
        long noDate = createCase("언제 보내 주세요?");
        assertHandoff(routes.route(1, noDate,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")), "MISSING_CONTEXT");

        db.update("UPDATE fulfillments SET expected_ship_date=CURRENT_DATE+2 WHERE order_id=1");
        long withDate = createCase("언제 보내 주세요?");
        assertThat(routes.route(1, withDate,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");

        db.update("UPDATE fulfillments SET status='DELIVERED' WHERE order_id=1");
        long delivered = createCase("아직 못 받았어요.");
        assertHandoff(routes.route(1, delivered,
                request("SHIPPING_STATUS", "ANSWER_WITH_ORDER_STATUS", 0.9, "NEUTRAL")), "HUMAN_JUDGMENT_REQUIRED");
    }

    @Test
    void refundGuidanceSplitsByReturnArrivalAndLegalDeadline() { // 설계서 7절 C4, L-15
        assertThat(routes.route(1, caseId,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");

        db.update("UPDATE order_returns SET received_at=CURRENT_TIMESTAMP WHERE order_id=1");
        long justArrived = createCase("환불 언제 돼요?");
        assertThat(routes.route(1, justArrived,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");

        db.update("UPDATE order_returns SET received_at=CURRENT_TIMESTAMP-INTERVAL '10 days' WHERE order_id=1");
        long overdue = createCase("왜 아직 환불이 안 됐나요?");
        assertHandoff(routes.route(1, overdue,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")), "HUMAN_JUDGMENT_REQUIRED");
        assertThat(value("SELECT priority FROM conversations WHERE id=?", overdue)).isEqualTo("HIGH");

        db.update("UPDATE order_returns SET refunded_at=CURRENT_TIMESTAMP WHERE order_id=1");
        long refunded = createCase("환불 확인 부탁드려요.");
        assertThat(routes.route(1, refunded,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")).route()).isEqualTo("R1_AUTO");

        db.update("DELETE FROM order_returns WHERE order_id=1");
        long noRecord = createCase("환불 언제 돼요?");
        assertHandoff(routes.route(1, noRecord,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")), "MISSING_CONTEXT");
    }

    @Test
    void shippingFeeDisputeGoesToHuman() { // 설계서 7절 B5: 청구액 이의는 주문별 금액 확인이 필요
        ObjectNode dispute = request("POLICY_QUESTION", "ESCALATE", 0.9, "NEUTRAL");
        dispute.withObject("analysis").put("csType", "B5");
        assertHandoff(routes.route(1, caseId, dispute), "HUMAN_JUDGMENT_REQUIRED");

        long general = createCase("배송비는 얼마예요?");
        ObjectNode question = request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL");
        question.withObject("analysis").put("csType", "B5");
        assertThat(routes.route(1, general, question).route()).isEqualTo("R1_AUTO");
    }

    @Test
    void evidenceMustCiteAPolicyLinkedToTheCsType() { // R1-4, 설계서 7절
        db.update("DELETE FROM policy_cs_types WHERE cs_type='C4'");
        assertHandoff(routes.route(1, caseId,
                request("POLICY_QUESTION", "ANSWER_WITH_POLICY", 0.9, "NEUTRAL")), "NO_POLICY_EVIDENCE");
    }

    private long createCase(String body) {
        return conversations.create(1, 1, "Support", body, null).conversation().id();
    }

    private ObjectNode request(String intent, String action, double confidence, String sentiment) {
        ObjectNode root = json.createObjectNode();
        root.put("orderId", 1);
        ObjectNode analysis = root.putObject("analysis");
        analysis.put("runId", UUID.randomUUID().toString());
        analysis.put("summary", "고객이 주문 상태를 문의했다. 아직 처리한 일은 없다.");
        analysis.put("intent", intent).put("confidence", confidence).put("sentiment", sentiment);
        analysis.put("csType", switch (intent) {
            case "SHIPPING_STATUS" -> "B1";
            case "POLICY_QUESTION" -> "C4";
            default -> "UNKNOWN";
        });
        analysis.putArray("sentimentSignals");
        analysis.putArray("signalMessageIds");
        analysis.put("riskLevel", "LOW").put("recommendedAction", action).put("requiresApproval", false);
        analysis.put("draftResponse", action.equals("ASK_CUSTOMER_INFO") ? "주문번호를 알려주세요." : "확인된 정책과 주문 상태를 안내합니다.");
        ArrayNode evidence = analysis.putArray("evidence");
        evidence.addObject().put("policyId", 1).put("policyVersionId", 1).put("version", "v1")
                .put("indexVersion", "policy-index-v1").put("sourceRef", "POL-1#1").put("excerpt", "근거");
        analysis.put("provider", "gemini").put("model", "test-model").put("promptVersion", "v1").put("durationMs", 10);
        return root;
    }

    private void assertHandoff(AxRoutingService.Decision decision, String reason) {
        assertThat(decision.autoSent()).isFalse();
        assertThat(decision.reasonCode()).isEqualTo(reason);
        assertThat(value("SELECT handoff_reason FROM conversations WHERE id=?", caseIdForRun(decision.analysisRunId()))).isEqualTo(reason);
    }

    private long caseIdForRun(long runId) {
        return db.queryForObject("SELECT conversation_id FROM ax_analysis_runs WHERE id=?", Long.class, runId);
    }

    private long latestCustomerMessage(long id) {
        return db.queryForObject("SELECT max(id) FROM messages WHERE conversation_id=? AND sender_type='CUSTOMER'", Long.class, id);
    }

    private long addCustomer(long id, String body) {
        return db.queryForObject("""
                INSERT INTO messages(organization_id,conversation_id,sender_type,sender_id,generated_by,is_internal,body)
                VALUES(1,?,'CUSTOMER',1,'HUMAN',FALSE,?) RETURNING id
                """, Long.class, id, body);
    }

    private void seedRun(String runId, long messageId, String intent) {
        db.update("""
                INSERT INTO ax_analysis_runs(organization_id,conversation_id,trigger_message_id,order_id,
                    provider_run_id,intent,raw_payload) VALUES(1,?,?,1,?,?,'{}')
                """, caseId, messageId, runId, intent);
    }

    private String value(String sql, Object... args) {
        return db.queryForObject(sql, String.class, args);
    }

    private int count(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }
}
