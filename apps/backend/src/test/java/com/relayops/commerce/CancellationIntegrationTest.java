package com.relayops.commerce;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.ApiException;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="relayops.commerce.worker-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class CancellationIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired JdbcTemplate db;
    @Autowired CancellationService service;
    @Autowired ConversationService conversations;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    long caseId;

    @BeforeEach
    void prepare() {
        db.execute("TRUNCATE organizations,users,mock_commerce_orders,mock_cancellation_results RESTART IDENTITY CASCADE");
        db.update("INSERT INTO organizations(id,name) VALUES(1,'Demo'),(2,'Other')");
        db.update("INSERT INTO users(id,display_name) VALUES(1,'Manager'),(2,'Agent'),(3,'Other manager')");
        db.update("INSERT INTO organization_members VALUES(1,1,'MANAGER'),(1,2,'AGENT'),(2,3,'MANAGER')");
        db.update("INSERT INTO organization_settings(organization_id) VALUES(1),(2)");
        db.update("INSERT INTO customers(id,organization_id,external_key,name) VALUES(1,1,'one','Demo customer'),(2,1,'two','Other customer')");
        db.update("INSERT INTO policy_documents(id,organization_id,title) VALUES(1,1,'Cancellation')");
        db.update("INSERT INTO policy_versions(id,organization_id,policy_id,version,status,effective_from,allows_cancellation,body) VALUES(1,1,1,1,'APPROVED',CURRENT_TIMESTAMP-INTERVAL '1 day',TRUE,'Full cancellation before shipment')");
        db.update("INSERT INTO orders(id,organization_id,customer_id,order_number,status,amount) VALUES(1,1,1,'O-1','PAID',50000),(2,1,2,'O-2','PAID',50000)");
        db.update("INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,1,'Bag',2,25000),(1,2,'Bag',2,25000)");
        db.update("INSERT INTO payments VALUES(1,1,'PAID',50000,CURRENT_TIMESTAMP),(2,1,'PAID',50000,CURRENT_TIMESTAMP)");
        db.update("INSERT INTO fulfillments(order_id,organization_id,status) VALUES(1,1,'READY'),(2,1,'READY')");
        db.update("INSERT INTO mock_commerce_orders(organization_id,order_id,amount) VALUES(1,1,50000),(1,2,50000)");
        caseId=conversations.create(1,1,"Cancel order","Please cancel my order",null).conversation().id();
        // 기존 시험은 팀장 예외 승인(MANAGER) 경로로 취소 실행 흐름을 검증한다. 상담사 실행 확인은 아래 권한 시험에서 따로 본다.
        db.update("UPDATE organization_settings SET agent_cancellation_limit_krw=0 WHERE organization_id=1");
    }

    @Test void standardCancellationIsConfirmedByAssignedAgentOnly() throws Exception { // ADR-038 R3-A
        db.update("UPDATE organization_settings SET agent_cancellation_limit_krw=100000 WHERE organization_id=1");
        conversations.assign(1,1,caseId,2L,"담당 배정");
        var v=request();
        assertThat(v.requiredAuthority()).isEqualTo("AGENT");
        assertThatThrownBy(() -> service.decide(1,1,v.approvalId(),"APPROVED","팀장이 대신 결정"))
                .isInstanceOf(ApiException.class).hasMessageContaining("권한");
        mvc.perform(get("/api/console/bootstrap").param("queue","EXECUTION_CONFIRMATION")
                .header("X-Organization-Id",1).header("X-Actor-Id",2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversations[0].approvalAuthority").value("AGENT"));
        mvc.perform(post("/api/console/approvals/{id}/decision",v.approvalId())
                .header("X-Organization-Id",1).header("X-Actor-Id",2).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVED\",\"reason\":\"주문과 정책 확인\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requiredAuthority").value("AGENT"))
                .andExpect(jsonPath("$.taskStatus").value("SUCCEEDED"));
        assertThat(db.queryForObject("SELECT decided_by FROM approvals WHERE id=?",Long.class,v.approvalId())).isEqualTo(2L);
        assertThat(db.queryForObject("SELECT authority_reason FROM approvals WHERE id=?",String.class,v.approvalId()))
                .isEqualTo("STANDARD_CANCELLATION");
        assertThat(state()).isEqualTo("CANCELED");
    }

    @Test void unassignedStandardCancellationCannotBeDecidedByAnyone() { // S-1: 담당자가 없으면 팀장이 먼저 배정
        db.update("UPDATE organization_settings SET agent_cancellation_limit_krw=100000 WHERE organization_id=1");
        var v=request();
        assertThat(v.requiredAuthority()).isEqualTo("AGENT");
        assertThatThrownBy(() -> service.decide(1,2,v.approvalId(),"APPROVED","미배정")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.decide(1,1,v.approvalId(),"APPROVED","미배정")).isInstanceOf(ApiException.class);
        assertThat(db.queryForObject("SELECT status FROM approvals WHERE id=?",String.class,v.approvalId())).isEqualTo("PENDING");
    }

    @Test void cancellationAboveAgentLimitNeedsManagerException() { // ADR-038 R3-B, A-2
        db.update("UPDATE organization_settings SET agent_cancellation_limit_krw=40000 WHERE organization_id=1");
        conversations.assign(1,1,caseId,2L,"담당 배정");
        var v=service.request(1,2,caseId,1,1,"limit-key","고객 요청");
        assertThat(v.requiredAuthority()).isEqualTo("MANAGER");
        assertThatThrownBy(() -> service.decide(1,2,v.approvalId(),"APPROVED","한도 초과")).isInstanceOf(ApiException.class);
        assertThat(service.decide(1,1,v.approvalId(),"APPROVED","예외 승인").approvalStatus()).isEqualTo("APPROVED");
        assertThat(db.queryForObject("SELECT authority_reason FROM approvals WHERE id=?",String.class,v.approvalId()))
                .isEqualTo("AGENT_LIMIT_EXCEEDED");
    }

    @Test void approvalApiExecutesOnceAndKeepsCaseOpen() throws Exception {
        String requested=mvc.perform(post("/api/console/conversations/{id}/cancellation-requests",caseId)
                .header("X-Organization-Id",1).header("X-Actor-Id",1).contentType(MediaType.APPLICATION_JSON)
                .content("{\"orderId\":1,\"policyVersionId\":1,\"idempotencyKey\":\"cancel-1\",\"reason\":\"Customer request\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskStatus").value("WAITING_APPROVAL"))
                .andReturn().getResponse().getContentAsString();
        long approval=json.readTree(requested).get("approvalId").asLong();
        assertThat(state()).isEqualTo("PAID");
        assertThat(calls()).isZero();
        for(int i=0;i<2;i++) mvc.perform(post("/api/console/approvals/{id}/decision",approval)
                .header("X-Organization-Id",1).header("X-Actor-Id",1).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVED\",\"reason\":\"Verified\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskStatus").value("SUCCEEDED"));
        assertThat(state()).isEqualTo("CANCELED");
        assertThat(calls()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT status FROM payments WHERE order_id=1",String.class)).isEqualTo("REFUNDED");
        assertThat(db.queryForObject("SELECT status FROM fulfillments WHERE order_id=1",String.class)).isEqualTo("CANCELED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE event_type='CANCELLATION_SUCCEEDED'",Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_type='CANCELLATION_SUCCEEDED'",Integer.class)).isEqualTo(1);
        assertThat(conversations.consoleDetail(1,1,caseId).conversation().status().name()).isEqualTo("IN_PROGRESS");
        mvc.perform(get("/api/console/conversations/{id}",caseId).header("X-Organization-Id",1).header("X-Actor-Id",1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.commerce.orders[0].items[0].quantity").value(2));
        mvc.perform(get("/api/customer/conversations/{id}",caseId).header("X-Organization-Id",1).header("X-Customer-Id",1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.commerce").doesNotExist());
    }

    @Test void ownershipAndApprovalPermissionAreEnforced() throws Exception {
        assertThatThrownBy(() -> service.request(1,1,caseId,2,1,"other","reason")).isInstanceOf(ApiException.class).hasMessageContaining("대상");
        var v=request();
        mvc.perform(post("/api/console/approvals/{id}/decision",v.approvalId()).header("X-Organization-Id",1).header("X-Actor-Id",2)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVED\",\"reason\":\"No permission\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/console/task-runs/{id}/reconcile",v.taskId()).header("X-Organization-Id",2).header("X-Actor-Id",3))
                .andExpect(status().isNotFound());
        assertThat(service.run(1,v.taskId(),1L).approvalStatus()).isEqualTo("PENDING");
        assertThat(calls()).isZero();
    }

    @Test void rejectedAndExpiredRequestsCannotExecute() {
        var v=request();
        service.decide(1,1,v.approvalId(),"REJECTED","DUPLICATE_REQUEST","Do not cancel");
        assertThat(service.run(1,v.taskId(),1L).taskStatus()).isEqualTo("CANCELED");
        assertThatThrownBy(() -> service.decide(1,1,v.approvalId(),"APPROVED","changed mind")).isInstanceOf(ApiException.class);
        assertThat(calls()).isZero();
        assertThat(state()).isEqualTo("PAID");
    }

    @Test void expiryIsFrozenAndCheckedBeforeExecution() {
        var v=request();
        db.update("UPDATE organization_settings SET approval_validity_hours=1 WHERE organization_id=1");
        assertThat(service.request(1,1,caseId,1,1,"key","reason").expiresAt()).isEqualTo(v.expiresAt());
        service.decide(1,1,v.approvalId(),"APPROVED","Verified");
        db.update("UPDATE approvals SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?",v.approvalId());
        var result=service.run(1,v.taskId(),1L);
        assertThat(result.approvalStatus()).isEqualTo("EXPIRED");
        assertThat(result.errorCode()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(calls()).isZero();
    }

    @Test void shipmentAfterRequestBlocksCancellation() {
        var v=approve();
        db.update("UPDATE fulfillments SET status='SHIPPED' WHERE order_id=1");
        assertThat(service.run(1,v.taskId(),1L).errorCode()).isEqualTo("ORDER_CHANGED");
        assertThat(state()).isEqualTo("PAID");
        assertThat(calls()).isZero();
    }

    @Test void policyRetirementBlocksExecution() {
        var v=approve();
        db.update("UPDATE policy_versions SET status='RETIRED' WHERE id=1");
        assertThat(service.run(1,v.taskId(),1L).errorCode()).isEqualTo("NO_POLICY_EVIDENCE");
        assertThat(calls()).isZero();
    }

    @Test void frozenItemChangeAndFuturePolicyAreRejected() {
        db.update("UPDATE policy_versions SET effective_from=CURRENT_TIMESTAMP+INTERVAL '1 day' WHERE id=1");
        assertThatThrownBy(this::request).isInstanceOf(ApiException.class);
        db.update("UPDATE policy_versions SET effective_from=CURRENT_TIMESTAMP-INTERVAL '1 day' WHERE id=1");
        var v=approve();
        db.update("UPDATE order_items SET quantity=1,unit_price=50000 WHERE order_id=1");
        assertThat(service.run(1,v.taskId(),1L).errorCode()).isEqualTo("ORDER_CHANGED");
        assertThat(calls()).isZero();
    }

    @Test void retryBackoffAndLifetimeAttemptLimitArePreserved() {
        fault("RETRY_ALWAYS");
        var v=approve();
        for(int i=1;i<=3;i++) {
            var failed=service.run(1,v.taskId(),1L);
            assertThat(failed.attempts()).isEqualTo(i);
            assertThat(failed.taskStatus()).isEqualTo("FAILED");
            assertThat(failed.errorCode()).isEqualTo("MOCK_TIMEOUT_BEFORE_APPLY");
            // 재시도가 남아 있는 동안은 실패로 넘기지 않는다
            if (i < 3) assertThat(handoff()).isNull();
            service.run(1,v.taskId(),1L);
            assertThat(calls()).isEqualTo(i);
            due(v.taskId());
        }
        service.run(1,v.taskId(),1L);
        assertThat(calls()).isEqualTo(3);
        assertThat(state()).isEqualTo("PAID");
        assertThat(service.dueTasks()).isEmpty();
        assertThat(handoff()).isEqualTo("TOOL_FAILURE"); // AX-ROUTE: 재시도 한도 도달은 Tool 실패 이관
        assertThat(escalations()).isEqualTo(1);
    }

    @Test void transientFailureRecoversFromDurableDueTask() {
        fault("RETRY_ONCE");
        var v=approve();
        assertThat(service.run(1,v.taskId(),1L).taskStatus()).isEqualTo("FAILED");
        due(v.taskId());
        assertThat(service.dueTasks()).hasSize(1);
        new CancellationWorker(service).poll();
        assertThat(service.run(1,v.taskId(),1L).taskStatus()).isEqualTo("SUCCEEDED");
        assertThat(calls()).isEqualTo(2);
        assertThat(handoff()).isNull(); // 회복된 일시 실패는 사람에게 넘기지 않는다
    }

    @Test void permanentFailureIsNotRetried() {
        fault("PERMANENT");
        var v=approve();
        for(int i=0;i<3;i++) service.run(1,v.taskId(),1L);
        assertThat(calls()).isEqualTo(1);
        assertThat(state()).isEqualTo("PAID");
        assertThat(handoff()).isEqualTo("TOOL_FAILURE");
        assertThat(escalations()).isEqualTo(1); // 같은 실패를 다시 조회해도 이관 기록을 겹쳐 남기지 않는다
        assertThat(db.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=? AND sender_type='SYSTEM' AND body LIKE '%TOOL_FAILURE%'",Integer.class,caseId)).isEqualTo(1);
    }

    @Test void responseLossIsReconciledWithoutSecondCancel() {
        fault("RESPONSE_LOST");
        var v=approve();
        assertThat(service.run(1,v.taskId(),1L).taskStatus()).isEqualTo("SUCCEEDED");
        assertThat(calls()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM tool_executions WHERE outcome='OUTCOME_UNKNOWN'",Integer.class)).isEqualTo(1);
    }

    @Test void externalSuccessSurvivesCrmRollbackAndIsRecoveredEvenAfterExpiry() {
        var v=approve();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
            service.run(1,v.taskId(),1L);
            throw new IllegalStateException("Simulated CRM commit failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(state()).isEqualTo("PAID");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM mock_cancellation_results",Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE event_type='CANCELLATION_SUCCEEDED'",Integer.class)).isZero();
        db.update("UPDATE approvals SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?",v.approvalId());
        var recovered=service.run(1,v.taskId(),1L);
        assertThat(recovered.taskStatus()).isEqualTo("SUCCEEDED");
        assertThat(recovered.attempts()).isEqualTo(1);
        assertThat(calls()).isEqualTo(1);
    }

    @Test void concurrentRequestsAndDecisionsHaveOneWinner() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            List<Callable<CancellationService.View>> requests=List.of(this::request,this::request);
            var created=pool.invokeAll(requests,15,TimeUnit.SECONDS);
            var v=created.get(0).get();
            assertThat(created.get(1).get().taskId()).isEqualTo(v.taskId());
            List<Callable<String>> decisions=List.of(() -> decideRace(v,"APPROVED"),() -> decideRace(v,"REJECTED"));
            var results=pool.invokeAll(decisions,15,TimeUnit.SECONDS);
            assertThat(List.of(results.get(0).get(),results.get(1).get())).contains("CONFLICT");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE event_type IN ('APPROVAL_APPROVED','APPROVAL_REJECTED')",Integer.class)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void changedPayloadWithSameKeyAndDifferentKeyForSameOrderConflict() {
        request();
        assertThatThrownBy(() -> service.request(1,1,caseId,1,1,"key","different reason")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.request(1,1,caseId,1,1,"another-key","reason")).isInstanceOf(ApiException.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM cancellation_claims",Integer.class)).isEqualTo(1);
    }

    @Test void concurrentExecutionProducesOneExternalChange() throws Exception {
        var v=approve();
        var pool=Executors.newFixedThreadPool(2);
        try {
            List<Callable<CancellationService.View>> executions=List.of(() -> service.run(1,v.taskId(),1L),() -> service.run(1,v.taskId(),1L));
            var results=pool.invokeAll(executions,15,TimeUnit.SECONDS);
            for(var result:results) assertThat(result.get().taskStatus()).isEqualTo("SUCCEEDED");
            assertThat(calls()).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void workerExpiresPendingApprovalWithoutExecuting() {
        var v=request();
        db.update("UPDATE approvals SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?",v.approvalId());
        assertThat(service.dueTasks()).hasSize(1);
        new CancellationWorker(service).poll();
        assertThat(service.run(1,v.taskId(),1L).approvalStatus()).isEqualTo("EXPIRED");
        assertThat(calls()).isZero();
        assertThat(handoff()).isEqualTo("APPROVAL_EXPIRED"); // 만료 승인은 실행하지 않고 이관한다
        assertThat(db.queryForObject("SELECT automation_mode FROM conversations WHERE id=?",String.class,caseId)).isEqualTo("HUMAN_ONLY");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type='conversation.escalated'",Integer.class)).isEqualTo(1);
    }

    @Test void databaseRejectsMutatingApprovalEvidenceAndSkippingTaskStates() {
        var v=request();
        assertThatThrownBy(() -> db.update("UPDATE cancellation_claims SET amount=1 WHERE id=?",v.claimId()))
                .hasMessageContaining("CANCELLATION_SNAPSHOT_IMMUTABLE");
        assertThatThrownBy(() -> db.update("UPDATE task_runs SET status='SUCCEEDED' WHERE id=?",v.taskId()))
                .hasMessageContaining("INVALID_TASK_TRANSITION");
    }

    @Test void rejectionAllowsANewRequestWithoutOverwritingOldApproval() {
        var original=request();
        service.decide(1,1,original.approvalId(),"REJECTED","ORDER_NOT_MATCHED","Customer reconsidering");
        var next=service.request(1,1,caseId,1,1,"new-key","Customer confirmed again");
        assertThat(next.claimId()).isNotEqualTo(original.claimId());
        assertThat(next.approvalStatus()).isEqualTo("PENDING");
        assertThat(db.queryForObject("SELECT status FROM approvals WHERE id=?",String.class,original.approvalId())).isEqualTo("REJECTED");
    }

    private String decideRace(CancellationService.View v,String decision) {
        try { return service.decide(1,1,v.approvalId(),decision,"REJECTED".equals(decision) ? "DUPLICATE_REQUEST" : null,"race").approvalStatus(); }
        catch(ApiException conflict) { return "CONFLICT"; }
    }
    private CancellationService.View request() { return service.request(1,1,caseId,1,1,"key","reason"); }
    private CancellationService.View approve() {
        var v=request(); return service.decide(1,1,v.approvalId(),"APPROVED","Verified");
    }
    private String handoff() { return db.queryForObject("SELECT handoff_reason FROM conversations WHERE id=?",String.class,caseId); }
    private int escalations() { return db.queryForObject("SELECT count(*) FROM audit_events WHERE event_type='CONVERSATION_ESCALATED'",Integer.class); }
    private void fault(String mode) { db.update("UPDATE mock_commerce_orders SET fault_mode=? WHERE order_id=1",mode); }
    private void due(long task) { db.update("UPDATE task_runs SET next_attempt_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?",task); }
    private String state() { return db.queryForObject("SELECT status FROM orders WHERE id=1",String.class); }
    private int calls() { return db.queryForObject("SELECT calls FROM mock_commerce_orders WHERE order_id=1",Integer.class); }
}
