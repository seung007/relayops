package com.relayops.commerce;

import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.audit.AuditOutboxRepository;
import com.relayops.conversation.BusinessTimeService;
import com.relayops.conversation.ConversationRepository;
import com.relayops.conversation.ConversationStatus;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class CancellationService {
    private final JdbcTemplate db;
    private final ConversationRepository conversations;
    private final AuditOutboxRepository events;
    private final CommerceAdapter commerce;
    private final BusinessTimeService businessTime;

    public CancellationService(JdbcTemplate db, ConversationRepository conversations, AuditOutboxRepository events,
                               CommerceAdapter commerce, BusinessTimeService businessTime) {
        this.db = db; this.conversations = conversations; this.events = events; this.commerce = commerce;
        this.businessTime = businessTime;
    }

    /**
     * @param refundDueOn   출고 전 취소의 환급 기한(L-17). 취소 의사를 보낸 날 다음 날부터 세어 3번째 영업일
     * @param refundOverdue 취소 Tool 성공일이 기한보다 늦거나, 아직 성공하지 않았는데 오늘이 기한을 넘김. 거절된 요청은 false
     */
    public record View(long taskId, long claimId, long approvalId, String requiredAuthority, String taskStatus,
                       String approvalStatus, int attempts, String errorCode, Instant expiresAt,
                       String rejectionReasonCode, LocalDate withdrawalDeclaredOn, LocalDate refundDueOn,
                       boolean refundOverdue) {}

    /** ADR-049: 거절은 법정 문서 기준 사유로만 한다. 위임 한도 초과는 결정자를 정할 뿐 거절 사유가 아니다. */
    public static final Set<String> REJECTION_REASONS =
            Set.of("ALREADY_SHIPPED", "ORDER_NOT_MATCHED", "DUPLICATE_REQUEST", "EXCLUSION_APPLIES");

    /**
     * 환급 기한 초과 여부. 모의 커머스는 취소와 환급을 함께 처리한다고 보고 취소 Tool 성공 시각을 환급 완료로 본다(ADR-049).
     * 날짜는 조직 시간대로 비교한다.
     */
    public static String refundOverdueSql(String claim, String task, String approval, String settings) {
        return """
            CASE WHEN %1$s.refund_due_on IS NULL OR %3$s.status = 'REJECTED' THEN FALSE
                 WHEN %2$s.status = 'SUCCEEDED' THEN (%2$s.updated_at AT TIME ZONE %4$s.organization_timezone)::date > %1$s.refund_due_on
                 ELSE (CURRENT_TIMESTAMP AT TIME ZONE %4$s.organization_timezone)::date > %1$s.refund_due_on END
            """.formatted(claim, task, approval, settings);
    }

    private static final String VIEW_SQL = """
        SELECT t.id AS task_id,c.id AS claim_id,a.id AS approval_id,a.required_authority,t.status AS task_status,
               a.status AS approval_status,t.attempts,t.error_code,a.expires_at,a.rejection_reason_code,
               c.withdrawal_declared_on,c.refund_due_on,%s AS refund_overdue
        FROM cancellation_claims c JOIN task_runs t ON t.id=c.task_id JOIN approvals a ON a.claim_id=c.id
        JOIN organization_settings s ON s.organization_id=c.organization_id
        WHERE c.organization_id=? AND t.id=?
        """.formatted(refundOverdueSql("c", "t", "a", "s"));

    @Transactional
    public View request(long org, long user, long caseId, long orderId, long policyId, String key, String reason) {
        Actor actor = user(org, user);
        return request(org, actor, caseId, orderId, policyId, key, reason, null);
    }

    /** @param triggerMessageId 고객이 취소 의사를 보낸 메시지. 환급 기산일(L-07·L-17)이 된다 */
    @Transactional
    public View requestBySystem(long org, long caseId, long orderId, long policyId, String key, String reason,
                                Long triggerMessageId) {
        return request(org, system(org), caseId, orderId, policyId, key, reason, triggerMessageId);
    }

    private View request(long org, Actor actor, long caseId, long orderId, long policyId, String key, String reason,
                         Long triggerMessageId) {
        lockOrganization(org);
        var conversation = lockCase(org, caseId);
        if (actor.type() != Actor.ActorType.SYSTEM && !actor.isManager()
                && !actor.actorId().equals(conversation.assignedUserId())) throw forbidden();
        var existing = db.queryForList("SELECT c.*,t.conversation_id FROM cancellation_claims c JOIN task_runs t ON t.id=c.task_id WHERE c.organization_id=? AND c.idempotency_key=?", org,key);
        if (!existing.isEmpty()) {
            var c = existing.get(0);
            if (number(c,"order_id") != orderId || number(c,"policy_version_id") != policyId || number(c,"conversation_id") != caseId || !reason.strip().equals(c.get("reason")))
                throw conflict("IDEMPOTENCY_CONFLICT");
            return view(org, number(c,"task_id"));
        }
        if (conversation.status() != ConversationStatus.IN_PROGRESS && conversation.status() != ConversationStatus.SNOOZED)
            throw conflict("CASE_NOT_ACTIVE");
        var order = lockOrder(org,orderId);
        if (number(order,"customer_id") != conversation.customerId()) throw missing("ORDER_NOT_FOUND");
        if (!db.queryForList("SELECT id FROM cancellation_claims WHERE organization_id=? AND order_id=? AND released_at IS NULL",org,orderId).isEmpty())
            throw conflict("CANCELLATION_ALREADY_EXISTS");
        if (!eligible(order)) throw conflict("ORDER_NOT_CANCELLABLE");
        if (!policyValid(org,policyId)) throw conflict("NO_POLICY_EVIDENCE");
        var items = items(org,orderId);
        long amount = number(order,"amount");
        if (items.isEmpty() || items.stream().anyMatch(i -> !"ACTIVE".equals(i.get("status"))) ||
                items.stream().mapToLong(i -> number(i,"quantity") * number(i,"unit_price")).sum() != amount)
            throw conflict("ORDER_AMOUNT_MISMATCH");
        var settings = db.queryForMap("SELECT * FROM organization_settings WHERE organization_id=?",org);
        long task = db.queryForObject("INSERT INTO task_runs(organization_id,conversation_id,status,max_attempts) VALUES(?,?,'CREATED',?) RETURNING id", Long.class,org,caseId,Math.min(3,number(settings,"max_tool_attempts")));
        // L-17: 재화를 공급하지 않은 상태의 철회는 철회한 날부터 3영업일 안에 환급한다. 철회일은 고객이 보낸 날(L-07)
        LocalDate declaredOn = withdrawalDeclaredOn(org, caseId, triggerMessageId);
        LocalDate refundDue = declaredOn == null ? null : businessTime.addBusinessDays(org, declaredOn, 3);
        long claim = db.queryForObject("INSERT INTO cancellation_claims(organization_id,task_id,order_id,policy_version_id,idempotency_key,reason,amount,withdrawal_declared_on,refund_due_on) VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",Long.class,org,task,orderId,policyId,key,reason.strip(),amount,declaredOn,refundDue);
        for (var item : items) db.update("INSERT INTO cancellation_items(claim_id,organization_id,order_item_id,quantity,unit_price) VALUES(?,?,?,?,?)",claim,org,number(item,"id"),number(item,"quantity"),number(item,"unit_price"));
        Instant expires = Instant.now().plusSeconds(Math.multiplyExact(number(settings,"approval_validity_hours"),3600));
        // ADR-038: 표준 전체 취소(S-1~S-6)는 담당 상담사, 위임 한도 초과(A-2)는 팀장. 요청 시점에 고정한다.
        boolean withinLimit = amount <= number(settings,"agent_cancellation_limit_krw");
        String authority = withinLimit ? "AGENT" : "MANAGER";
        String authorityReason = withinLimit ? "STANDARD_CANCELLATION" : "AGENT_LIMIT_EXCEEDED";
        db.update("INSERT INTO approvals(organization_id,conversation_id,status,claim_id,requested_by,expires_at,required_authority,authority_reason) VALUES(?,?,'PENDING',?,?,?,?,?)",org,caseId,claim,actor.actorId(),Timestamp.from(expires),authority,authorityReason);
        db.update("UPDATE task_runs SET status='WAITING_APPROVAL' WHERE id=?",task);
        events.record(org,caseId,"APPROVAL_REQUESTED",actor,reason.strip(),Map.of("taskId",task,"claimId",claim,"policyVersionId",policyId,"amount",amount,"requiredAuthority",authority,"authorityReason",authorityReason));
        return view(org,task);
    }

    /** 승인 결정. 거절에는 사유 코드가 필요하므로 거절은 {@link #decide(long, long, long, String, String, String)}를 쓴다 */
    @Transactional
    public View decide(long org,long user,long approvalId,String decision,String reason) {
        return decide(org,user,approvalId,decision,null,reason);
    }

    @Transactional
    public View decide(long org,long user,long approvalId,String decision,String reasonCode,String reason) {
        Actor actor = user(org,user);
        if (!List.of("APPROVED","REJECTED").contains(decision)) throw conflict("INVALID_APPROVAL_DECISION");
        if ("REJECTED".equals(decision)) {
            if (reasonCode == null || reasonCode.isBlank()) throw badRequest("REJECTION_REASON_REQUIRED","거절 사유 코드를 선택해야 합니다.");
            if (!REJECTION_REASONS.contains(reasonCode)) throw badRequest("INVALID_REJECTION_REASON","허용되지 않은 거절 사유 코드입니다.");
            if ("EXCLUSION_APPLIES".equals(reasonCode) && (reason == null || reason.isBlank()))
                throw badRequest("EXCLUSION_EVIDENCE_REQUIRED","배제 사유 거절에는 근거 메모가 필요합니다.");
        } else {
            reasonCode = null; // 승인은 기존과 같다. 사유 코드는 거절에만 남긴다
        }
        lockOrganization(org);
        var ids = db.queryForList("SELECT c.task_id,a.conversation_id,a.required_authority FROM approvals a JOIN cancellation_claims c ON c.id=a.claim_id WHERE a.organization_id=? AND a.id=?",org,approvalId);
        if (ids.isEmpty()) throw missing("APPROVAL_NOT_FOUND");
        long caseId=number(ids.get(0),"conversation_id"), task=number(ids.get(0),"task_id");
        var conversation = lockCase(org,caseId);
        requireDecisionAuthority(actor,(String)ids.get(0).get("required_authority"),conversation);
        var c = lockTask(org,task);
        String status=(String)c.get("approval_status");
        if (decision.equals(status)) return view(org,task);
        if (!"PENDING".equals(status)) throw conflict("APPROVAL_ALREADY_DECIDED");
        if (expired(c)) { expire(c,actor); return view(org,task); }
        db.update("UPDATE approvals SET status=?,decided_by=?,decided_at=CURRENT_TIMESTAMP,reason=?,rejection_reason_code=? WHERE id=?",decision,user,reason.strip(),reasonCode,approvalId);
        if ("REJECTED".equals(decision)) {
            db.update("UPDATE task_runs SET status='CANCELED' WHERE id=?",task);
            db.update("UPDATE cancellation_claims SET released_at=CURRENT_TIMESTAMP WHERE id=?",number(c,"id"));
        }
        var payload=new java.util.HashMap<String,Object>(Map.of("taskId",task,"approvalId",approvalId,"policyVersionId",number(c,"policy_version_id")));
        if (reasonCode != null) payload.put("rejectionReasonCode",reasonCode);
        events.record(org,caseId,"APPROVAL_"+decision,actor,reason.strip(),payload);
        return view(org,task);
    }

    @Transactional
    public View run(long org,long taskId,Long requestingUser) {
        Actor actor=requestingUser == null ? system(org) : user(org,requestingUser);
        lockOrganization(org);
        var found=db.queryForList("SELECT conversation_id FROM task_runs WHERE organization_id=? AND id=?",org,taskId);
        if (found.isEmpty()) throw missing("TASK_NOT_FOUND");
        long caseId=number(found.get(0),"conversation_id");
        var conversation=lockCase(org,caseId);
        // 결과 확인·재시도는 팀장 또는 이 Case의 담당자만 한다. 거래 결정 권한과 별개로 실행 이력을 따라갈 책임이다.
        if (requestingUser != null && !actor.isManager() && !actor.actorId().equals(conversation.assignedUserId())) throw forbidden();
        var c=lockTask(org,taskId);
        String status=(String)c.get("task_status");
        if (List.of("SUCCEEDED","CANCELED").contains(status)) return view(org,taskId);
        if (!"APPROVED".equals(c.get("approval_status"))) {
            if (expired(c) && "PENDING".equals(c.get("approval_status"))) expire(c,actor);
            return view(org,taskId);
        }
        int attempts=(int)number(c,"attempts");
        // Query the independently committed Mock result before any retry, including recovery after CRM rollback.
        long started=System.nanoTime();
        var result=commerce.result(org,number(c,"order_id"),number(c,"amount"),(String)c.get("idempotency_key"));
        if(result.attempts()>attempts) {
            attempts=result.attempts();
            db.update("UPDATE task_runs SET attempts=? WHERE id=?",attempts,taskId);
        }
        log(c,"getCancellationResult",attempts,result,started);
        if (result.outcome() == CommerceAdapter.Outcome.SUCCEEDED) { succeed(c,actor); return view(org,taskId); }
        if (result.outcome() != CommerceAdapter.Outcome.NOT_FOUND) { fail(c,result.errorCode(),false,actor); return view(org,taskId); }
        if ("FAILED".equals(status) && !Boolean.TRUE.equals(c.get("retryable")) && !"OUTCOME_UNKNOWN".equals(c.get("error_code"))) return view(org,taskId);
        if (attempts == 0 && expired(c)) { expire(c,actor); return view(org,taskId); }
        if (attempts >= number(c,"max_attempts")) { fail(c,"ATTEMPT_LIMIT_REACHED",false,actor); return view(org,taskId); }
        Object next=c.get("next_attempt_at");
        if (next != null && ((Timestamp)next).toInstant().isAfter(Instant.now())) return view(org,taskId);
        var order=lockOrder(org,number(c,"order_id"));
        if (!eligible(order) || number(order,"amount") != number(c,"amount") || !itemsMatch(c)) {
            fail(c,"ORDER_CHANGED",false,actor); return view(org,taskId);
        }
        if (!policyValid(org,number(c,"policy_version_id"))) { fail(c,"NO_POLICY_EVIDENCE",false,actor); return view(org,taskId); }
        db.update("UPDATE task_runs SET status='EXECUTING',attempts=attempts+1,next_attempt_at=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=?",taskId);
        started=System.nanoTime();
        result=commerce.cancel(org,number(c,"order_id"),number(c,"amount"),(String)c.get("idempotency_key"));
        log(c,"cancelOrder",attempts+1,result,started);
        events.record(org,caseId,"TOOL_ATTEMPTED",actor,result.outcome().name(),Map.of("taskId",taskId,"attempt",attempts+1,"outcome",result.outcome().name()));
        if (result.outcome() == CommerceAdapter.Outcome.SUCCEEDED) succeed(c,actor);
        else if (result.outcome() == CommerceAdapter.Outcome.OUTCOME_UNKNOWN) {
            started=System.nanoTime();
            var recovered=commerce.result(org,number(c,"order_id"),number(c,"amount"),(String)c.get("idempotency_key"));
            log(c,"getCancellationResult",attempts+1,recovered,started);
            if (recovered.outcome() == CommerceAdapter.Outcome.SUCCEEDED) succeed(c,actor);
            else fail(c,"OUTCOME_UNKNOWN",false,actor);
        } else fail(c,result.errorCode(),result.outcome() == CommerceAdapter.Outcome.RETRYABLE_ERROR,actor);
        return view(org,taskId);
    }

    @Transactional(readOnly=true)
    public Map<String,Object> context(long org,long caseId) {
        var customer=conversations.find(org,caseId).orElseThrow(() -> missing("CASE_NOT_FOUND")).customerId();
        var orders=db.queryForList("SELECT o.*,p.status AS payment_status,f.status AS fulfillment_status,f.tracking_number FROM orders o JOIN payments p ON p.order_id=o.id JOIN fulfillments f ON f.order_id=o.id WHERE o.organization_id=? AND o.customer_id=? ORDER BY o.id",org,customer);
        for (var order:orders) order.put("items",db.queryForList("SELECT id,product_name,quantity,unit_price,status FROM order_items WHERE organization_id=? AND order_id=? ORDER BY id",org,number(order,"id")));
        var tasks=db.queryForList("SELECT t.id FROM task_runs t JOIN cancellation_claims c ON c.task_id=t.id WHERE t.organization_id=? AND t.conversation_id=? ORDER BY t.id",org,caseId);
        return Map.of("orders",orders,"cancellations",tasks.stream().map(t -> view(org,number(t,"id"))).toList(),
                "policies",db.queryForList("SELECT v.id AS policy_version_id,d.title,v.version,v.body FROM policy_versions v JOIN policy_documents d ON d.id=v.policy_id WHERE v.organization_id=? AND v.status='APPROVED' AND v.effective_from<=CURRENT_TIMESTAMP AND (v.effective_until IS NULL OR v.effective_until>CURRENT_TIMESTAMP)",org));
    }

    public List<Map<String,Object>> dueTasks() {
        return db.queryForList("""
            SELECT t.organization_id,t.id FROM task_runs t JOIN cancellation_claims c ON c.task_id=t.id JOIN approvals a ON a.claim_id=c.id
            WHERE (a.status='PENDING' AND a.expires_at<=CURRENT_TIMESTAMP)
               OR (a.status='APPROVED' AND (t.status='WAITING_APPROVAL' OR
                   (t.status='FAILED' AND t.retryable AND t.attempts<t.max_attempts AND t.next_attempt_at<=CURRENT_TIMESTAMP)))
            ORDER BY t.id LIMIT 50
            """);
    }

    /**
     * CONTRACTS 7.1: AGENT 결정은 이 Case의 담당자만, MANAGER 결정은 운영 관리자 권한만 한다.
     * 권한이 다른 결정은 막는다. 담당자가 없으면 팀장이 먼저 배정한다.
     */
    private void requireDecisionAuthority(Actor actor,String required,com.relayops.conversation.Conversation conversation) {
        if ("MANAGER".equals(required)) {
            if (!actor.isManager()) throw forbidden();
            return;
        }
        if (conversation.assignedUserId() == null || !actor.actorId().equals(conversation.assignedUserId())) throw forbidden();
    }

    private View view(long org,long task) {
        return db.queryForObject(VIEW_SQL,(rs,n) -> new View(rs.getLong("task_id"),rs.getLong("claim_id"),rs.getLong("approval_id"),
                rs.getString("required_authority"),rs.getString("task_status"),rs.getString("approval_status"),rs.getInt("attempts"),
                rs.getString("error_code"),rs.getTimestamp("expires_at").toInstant(),rs.getString("rejection_reason_code"),
                rs.getObject("withdrawal_declared_on",LocalDate.class),rs.getObject("refund_due_on",LocalDate.class),
                rs.getBoolean("refund_overdue")),org,task);
    }
    private Map<String,Object> lockTask(long org,long task) {
        var rows=db.queryForList("""
            SELECT c.*,t.conversation_id,t.status AS task_status,t.attempts,t.max_attempts,t.error_code,t.retryable,t.next_attempt_at,
                   a.id AS approval_id,a.status AS approval_status,a.expires_at
            FROM cancellation_claims c JOIN task_runs t ON t.id=c.task_id JOIN approvals a ON a.claim_id=c.id
            WHERE c.organization_id=? AND t.id=? FOR UPDATE OF c,t,a
            """,org,task);
        if(rows.isEmpty()) throw missing("TASK_NOT_FOUND");
        return rows.get(0);
    }
    private com.relayops.conversation.Conversation lockCase(long org,long id) {
        if(conversations.find(org,id).isEmpty()) throw missing("CASE_NOT_FOUND");
        return conversations.findForUpdate(org,id);
    }
    private void lockOrganization(long org) {
        db.queryForObject("SELECT id FROM organizations WHERE id=? FOR UPDATE",Long.class,org);
    }
    private Map<String,Object> lockOrder(long org,long order) {
        var rows=db.queryForList("SELECT o.*,p.status AS payment_status,p.amount AS payment_amount,f.status AS fulfillment_status FROM orders o JOIN payments p ON p.order_id=o.id JOIN fulfillments f ON f.order_id=o.id WHERE o.organization_id=? AND o.id=? FOR UPDATE OF o,p,f",org,order);
        if(rows.isEmpty()) throw missing("ORDER_NOT_FOUND");
        return rows.get(0);
    }
    private List<Map<String,Object>> items(long org,long order) {
        return db.queryForList("SELECT * FROM order_items WHERE organization_id=? AND order_id=? ORDER BY id FOR UPDATE",org,order);
    }
    private boolean itemsMatch(Map<String,Object> c) {
        var current=items(number(c,"organization_id"),number(c,"order_id"));
        var frozen=db.queryForList("SELECT * FROM cancellation_items WHERE claim_id=? ORDER BY order_item_id",number(c,"id"));
        if(current.size()!=frozen.size()) return false;
        for(int i=0;i<current.size();i++) {
            var a=current.get(i); var b=frozen.get(i);
            if(!"ACTIVE".equals(a.get("status")) || number(a,"id")!=number(b,"order_item_id") || number(a,"quantity")!=number(b,"quantity") || number(a,"unit_price")!=number(b,"unit_price")) return false;
        }
        return true;
    }
    private boolean eligible(Map<String,Object> o) {
        return "PAID".equals(o.get("status")) && "PAID".equals(o.get("payment_status")) && "READY".equals(o.get("fulfillment_status")) && number(o,"amount")==number(o,"payment_amount");
    }
    private boolean policyValid(long org,long policy) {
        return !db.queryForList("SELECT id FROM policy_versions WHERE organization_id=? AND id=? AND status='APPROVED' AND allows_cancellation AND effective_from<=CURRENT_TIMESTAMP AND (effective_until IS NULL OR effective_until>CURRENT_TIMESTAMP) FOR SHARE",org,policy).isEmpty();
    }
    private boolean expired(Map<String,Object> c) { return !((Timestamp)c.get("expires_at")).toInstant().isAfter(Instant.now()); }
    private void expire(Map<String,Object> c,Actor actor) {
        db.update("UPDATE approvals SET status='EXPIRED',decided_at=CURRENT_TIMESTAMP,reason='APPROVAL_EXPIRED' WHERE id=?",number(c,"approval_id"));
        db.update("UPDATE task_runs SET status='CANCELED',error_code='APPROVAL_EXPIRED',retryable=FALSE,next_attempt_at=NULL WHERE id=?",number(c,"task_id"));
        db.update("UPDATE cancellation_claims SET released_at=CURRENT_TIMESTAMP WHERE id=?",number(c,"id"));
        events.record(actor.organizationId(),number(c,"conversation_id"),"APPROVAL_EXPIRED",actor,"APPROVAL_EXPIRED",Map.of("taskId",number(c,"task_id")));
        escalate(c,"APPROVAL_EXPIRED",actor); // REQUIREMENTS 거래 결정: 만료 승인은 실행하지 않고 이관한다
    }
    private void fail(Map<String,Object> c,String code,boolean retry,Actor actor) {
        int attempts=db.queryForObject("SELECT attempts FROM task_runs WHERE id=?",Integer.class,number(c,"task_id"));
        Timestamp next=retry && attempts<number(c,"max_attempts") ? Timestamp.from(Instant.now().plusSeconds(1L << Math.min(attempts-1,8))) : null;
        db.update("UPDATE task_runs SET status='FAILED',error_code=?,retryable=?,next_attempt_at=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",code,retry,next,number(c,"task_id"));
        events.record(actor.organizationId(),number(c,"conversation_id"),"TASK_FAILED",actor,code,Map.of("taskId",number(c,"task_id"),"attempts",attempts,"retryScheduled",next!=null));
        // 재시도가 남아 있으면 아직 실패가 아니다. 영구 실패와 결과 미확인만 사람에게 넘긴다 (AX-ROUTE TOOL_FAILURE)
        if (next == null) escalate(c,"TOOL_FAILURE",actor);
    }
    /**
     * AX-ROUTE R2·R4 이관: 자동 행동을 막고 다음 책임자·응답 기한을 정한 뒤 SYSTEM 기록과 CONVERSATION_ESCALATED를 남긴다.
     * 같은 사유로 이미 넘어간 Case에는 기록을 겹쳐 남기지 않는다. 종료된 Case는 바꾸지 않는다.
     */
    private void escalate(Map<String,Object> c,String reasonCode,Actor actor) {
        long org=actor.organizationId(), caseId=number(c,"conversation_id");
        int changed=db.update("""
            UPDATE conversations SET automation_mode='HUMAN_ONLY', auto_reply_blocked=TRUE, handoff_reason=?,
                next_actor=CASE WHEN assigned_user_id IS NULL THEN 'TEAM_LEAD' ELSE 'AGENT' END,
                next_response_due_at=?, version=version+1, updated_at=CURRENT_TIMESTAMP
            WHERE organization_id=? AND id=? AND status<>'CLOSED' AND handoff_reason IS DISTINCT FROM ?
            """,reasonCode,Timestamp.from(businessTime.firstHumanResponseDueAt(org,Instant.now())),org,caseId,reasonCode);
        if (changed != 1) return;
        db.update("INSERT INTO messages(organization_id,conversation_id,sender_type,sender_id,generated_by,is_internal,body) VALUES(?,?,'SYSTEM',NULL,'HUMAN',TRUE,?)",
                org,caseId,"사람 응답 필요: "+reasonCode+" (취소 Task #"+number(c,"task_id")+")");
        events.record(org,caseId,"CONVERSATION_ESCALATED","conversation.escalated",actor,reasonCode,
                Map.of("reasonCode",reasonCode,"taskId",number(c,"task_id")));
    }
    private void succeed(Map<String,Object> c,Actor actor) {
        long org=actor.organizationId(),order=number(c,"order_id"),task=number(c,"task_id");
        lockOrder(org,order);
        db.update("UPDATE task_runs SET status='EXECUTING' WHERE id=? AND status<>'EXECUTING'",task);
        db.update("UPDATE orders SET status='CANCELED',canceled_at=COALESCE(canceled_at,CURRENT_TIMESTAMP),updated_at=CURRENT_TIMESTAMP WHERE id=? AND organization_id=?",order,org);
        db.update("UPDATE order_items SET status='CANCELED' WHERE order_id=? AND organization_id=?",order,org);
        db.update("UPDATE payments SET status='REFUNDED',updated_at=CURRENT_TIMESTAMP WHERE order_id=? AND organization_id=?",order,org);
        db.update("UPDATE fulfillments SET status='CANCELED',updated_at=CURRENT_TIMESTAMP WHERE order_id=? AND organization_id=?",order,org);
        db.update("UPDATE task_runs SET status='SUCCEEDED',error_code=NULL,retryable=FALSE,next_attempt_at=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=?",task);
        events.record(org,number(c,"conversation_id"),"CANCELLATION_SUCCEEDED",actor,"Mock cancellation confirmed",Map.of("taskId",task,"orderId",order,"amount",number(c,"amount"),"policyVersionId",number(c,"policy_version_id")));
    }
    private void log(Map<String,Object> c,String operation,int attempt,CommerceAdapter.Result result,long start) {
        db.update("INSERT INTO tool_executions(organization_id,task_id,operation,attempt,outcome,error_code,duration_ms,idempotency_key) VALUES(?,?,?,?,?,?,?,?)",number(c,"organization_id"),number(c,"task_id"),operation,attempt,result.outcome().name(),result.errorCode(),(System.nanoTime()-start)/1_000_000,c.get("idempotency_key"));
    }
    private Actor user(long org,long user) {
        var roles=db.queryForList("SELECT role FROM organization_members WHERE organization_id=? AND user_id=?",String.class,org,user);
        if(roles.isEmpty()) throw forbidden();
        return new Actor(org,user,Actor.ActorType.USER,Actor.Role.valueOf(roles.get(0)));
    }
    private Actor system(long org) { return new Actor(org,null,Actor.ActorType.SYSTEM,Actor.Role.SYSTEM); }
    static long number(Map<String,Object> row,String key) { return ((Number)row.get(key)).longValue(); }
    /**
     * 철회일(L-07 발송 기준): 취소 의사를 보낸 고객 메시지의 조직 현지 날짜. AX 경로는 분석한 메시지,
     * 상담사 요청은 요청 시점까지의 마지막 고객 메시지를 쓴다. 고객 메시지가 없으면 기한을 추정하지 않는다.
     */
    private LocalDate withdrawalDeclaredOn(long org,long caseId,Long triggerMessageId) {
        var sent=db.queryForList("""
            SELECT created_at FROM messages
            WHERE organization_id=? AND conversation_id=? AND sender_type='CUSTOMER' AND deleted_at IS NULL
              AND (?::bigint IS NULL OR id=?)
            ORDER BY id DESC LIMIT 1
            """,Timestamp.class,org,caseId,triggerMessageId,triggerMessageId);
        return sent.isEmpty() ? null : businessTime.localDate(org,sent.get(0).toInstant());
    }
    private ApiException badRequest(String code,String message) { return new ApiException(HttpStatus.BAD_REQUEST,code,message); }
    private ApiException forbidden() { return new ApiException(HttpStatus.FORBIDDEN,"PERMISSION_DENIED","이 작업의 권한이 없습니다."); }
    private ApiException missing(String code) { return new ApiException(HttpStatus.NOT_FOUND,code,"대상을 찾을 수 없습니다."); }
    private ApiException conflict(String code) { return new ApiException(HttpStatus.CONFLICT,code,"현재 상태에서는 요청을 처리할 수 없습니다."); }
}
