package com.relayops.crm.session;

import com.relayops.api.CancellationController;
import com.relayops.api.ConsoleConversationController;
import com.relayops.ax.AgentAssistService;
import com.relayops.commerce.CancellationService;
import com.relayops.conversation.ConversationRepository;
import com.relayops.conversation.ConversationService;
import com.relayops.conversation.ConversationSummary;
import com.relayops.crm.caution.HandoffService;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateService;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 상담 작업대의 세션 주소(부록 B-8 "세션 업무 주소 첫 연결"). 기존 상담 서비스를 그대로 부르고, 역할·객체 범위는 3부 1장으로 먼저 거른다.
 * 읽기: 대표·운영 관리자·CS 팀장은 회사 전체, CS·고객경험 담당자는 근거 고객의 상담만(목록은 자기 담당 + 미배정 수). 쓰기: CS 팀장, 담당자는 자기 담당 상담만.
 * 마케팅·기획 담당자는 상담 원문을 이 주소로 보지 않는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class SessionConversationController {
    static final Set<String> READ = Set.of("OWNER", "ADMIN", "MANAGER", "AGENT");
    static final Set<String> WRITE = Set.of("MANAGER", "AGENT");
    static final Set<String> ASSIGN = Set.of("MANAGER");

    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute sessionConversationListRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/conversations"), "CONVERSATION_READ", READ);
        }

        @Bean
        OpenedRoute sessionConversationDetailRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/conversations/[^/]+"), "CONVERSATION_READ", READ);
        }

        @Bean
        OpenedRoute sessionConversationMessageRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/conversations/[^/]+/messages"), "CONVERSATION_WRITE", WRITE);
        }

        @Bean
        OpenedRoute sessionConversationStatusRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/conversations/[^/]+/status"), "CONVERSATION_WRITE", WRITE);
        }

        @Bean
        OpenedRoute sessionConversationAssigneeRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/conversations/[^/]+/assignee"), "CONVERSATION_ASSIGN", ASSIGN);
        }

        @Bean
        OpenedRoute sessionCancellationRequestRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/conversations/[^/]+/cancellation-requests"), "CANCELLATION_REQUEST", WRITE);
        }

        @Bean
        OpenedRoute sessionApprovalDecisionRoute() {
            return new OpenedRoute("POST", Pattern.compile("/api/console/crm/approvals/[^/]+/decision"), "TRANSACTION_APPROVAL_DECIDE", WRITE);
        }
    }

    private final SessionGate gate;
    private final ConversationService conversations;
    private final CancellationService cancellations;
    private final AgentAssistService agentAssist;
    private final CustomerStateService states;
    private final JdbcTemplate db;
    private final HandoffService handoffs;

    SessionConversationController(SessionGate gate, ConversationService conversations, CancellationService cancellations,
                                  AgentAssistService agentAssist, CustomerStateService states, JdbcTemplate db, HandoffService handoffs) {
        this.gate = gate;
        this.conversations = conversations;
        this.cancellations = cancellations;
        this.agentAssist = agentAssist;
        this.states = states;
        this.db = db;
        this.handoffs = handoffs;
    }

    static final int DEFAULT_SIZE = 20;
    static final int MAX_SIZE = 100;

    /**
     * 상담 목록 한 쪽(R1). size 기본 20·최대 100, cursor는 앞 쪽 응답의 page.nextCursor. 큐별 수는 첫 쪽에만 담는다.
     * 순서·큐 판정은 옛 전체 목록과 같고, 같은 순서 값끼리는 id로 가른다.
     */
    @GetMapping("/conversations")
    ResponseEntity<?> list(@RequestParam(name = "queue", defaultValue = "ALL") String queue, @RequestParam(name = "type", required = false) String type,
                           @RequestParam(name = "size", required = false) String size, @RequestParam(name = "cursor", required = false) String cursor,
                           HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        ConversationService.QueueKey key;
        ConversationService.InquiryType inquiry;
        try {
            key = ConversationService.QueueKey.valueOf(queue);
            inquiry = type == null || type.isBlank() ? null : ConversationService.InquiryType.valueOf(type);
        } catch (IllegalArgumentException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "queue·type 값이 맞지 않습니다.");
        }
        int pageSize;
        try {
            pageSize = size == null ? DEFAULT_SIZE : Integer.parseInt(size);
        } catch (NumberFormatException e) {
            pageSize = -1;
        }
        if (pageSize < 1 || pageSize > MAX_SIZE) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "size는 1~" + MAX_SIZE + " 사이 숫자여야 합니다.");
        }
        ConversationRepository.PageKey after = null;
        if (cursor != null) {
            try {
                after = ConversationCursor.decode(cursor, key, inquiry);
            } catch (RuntimeException e) {
                return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "cursor 값이 맞지 않습니다. 첫 쪽부터 다시 불러 주세요.");
            }
        }
        boolean agent = staff.is("AGENT");
        // 담당자: 자기 담당 상담만, 미배정 상담은 수만(원문·고객 없이). 큐별 수는 회사 전체 기준이라 담당자에게는 보내지 않는다(이전과 같음)
        ConversationService.ConsolePage page = conversations.consolePage(staff.organizationId(), staff.userId(), key, inquiry,
                agent ? staff.userId() : null, pageSize, after, after == null && !agent);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("role", staff.role());
        view.put("members", page.members());
        view.put("conversations", page.conversations());
        if (agent) {
            view.put("unassignedOpenCount", db.queryForObject("""
                    SELECT count(*) FROM conversations WHERE organization_id = ? AND assigned_user_id IS NULL AND status <> 'CLOSED'""",
                    Long.class, staff.organizationId()));
        } else if (page.queueCounts() != null) {
            view.put("queueCounts", page.queueCounts());
        }
        Map<String, Object> paging = new LinkedHashMap<>();
        paging.put("size", pageSize);
        paging.put("hasNext", page.next() != null);
        paging.put("nextCursor", page.next() == null ? null : ConversationCursor.encode(key, inquiry, page.next()));
        view.put("page", paging);
        return ResponseEntity.ok(view);
    }

    @GetMapping("/conversations/{id}")
    ResponseEntity<?> detail(@PathVariable("id") String id, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, READ);
        if (staff.denied() != null) return staff.denied();
        Long conversation = visible(staff, id);
        if (conversation == null) return notFound(request);
        var detail = conversations.consoleDetail(staff.organizationId(), staff.userId(), conversation);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversation", detail.conversation());
        body.put("messages", detail.messages());
        body.put("commerce", cancellations.context(staff.organizationId(), conversation));
        // 상담 보조는 처리하는 직원에게만(대표·운영 관리자는 읽기만 하므로 싣지 않음)
        if (WRITE.contains(staff.role())) body.put("agentAssist", agentAssist.latest(staff.organizationId(), conversation));
        return ResponseEntity.ok(body);
    }

    @PostMapping("/conversations/{id}/messages")
    ResponseEntity<?> message(@PathVariable("id") String id, @Valid @RequestBody ConsoleConversationController.AgentMessageRequest body,
                              HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, WRITE);
        if (staff.denied() != null) return staff.denied();
        Long conversation = writable(staff, id);
        if (conversation == null) return notFound(request);
        return ResponseEntity.ok(conversations.addAgentMessage(staff.organizationId(), staff.userId(), conversation, body.body(), body.internal()));
    }

    @PostMapping("/conversations/{id}/status")
    ResponseEntity<?> status(@PathVariable("id") String id, @Valid @RequestBody ConsoleConversationController.TransitionRequest body,
                             HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, WRITE);
        if (staff.denied() != null) return staff.denied();
        Long conversation = writable(staff, id);
        if (conversation == null) return notFound(request);
        return ResponseEntity.ok(conversations.transition(staff.organizationId(), staff.userId(), conversation, body.status(), body.reason(),
                body.waitReason(), body.snoozeUntil(), body.resolutionOutcome()));
    }

    @PostMapping("/conversations/{id}/assignee")
    ResponseEntity<?> assign(@PathVariable("id") String id, @Valid @RequestBody ConsoleConversationController.AssignmentRequest body,
                             HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, ASSIGN);
        if (staff.denied() != null) return staff.denied();
        Long conversation = visible(staff, id);
        if (conversation == null) return notFound(request);
        // 활성 주의 표시의 보호 대상 직원에게는 이 고객 상담을 다시 배정하지 않는다(부록 B-3)
        handoffs.requireNotProtected(staff.organizationId(), db.queryForObject("SELECT customer_id FROM conversations WHERE organization_id = ? AND id = ?",
                Long.class, staff.organizationId(), conversation), body.assigneeId());
        return ResponseEntity.ok(conversations.assign(staff.organizationId(), staff.userId(), conversation, body.assigneeId(), body.reason()));
    }

    @PostMapping("/conversations/{id}/cancellation-requests")
    ResponseEntity<?> cancellation(@PathVariable("id") String id, @Valid @RequestBody CancellationController.Request body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, WRITE);
        if (staff.denied() != null) return staff.denied();
        Long conversation = writable(staff, id);
        if (conversation == null) return notFound(request);
        // 취소 요청은 회사 설정(환불 기한·정책)이 있어야 계산할 수 있다. 설정 행이 없는 회사는 500 대신 명시적으로 거절한다.
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM organization_settings WHERE organization_id = ?)", Boolean.class,
                staff.organizationId()))) {
            return SessionGate.error(request, HttpStatus.CONFLICT, "ORGANIZATION_SETTINGS_MISSING", "회사 설정이 없어 취소 요청을 계산할 수 없습니다.");
        }
        return ResponseEntity.ok(cancellations.request(staff.organizationId(), staff.userId(), conversation, body.orderId(), body.policyVersionId(),
                body.idempotencyKey(), body.reason()));
    }

    /** 거래 승인 결정. 승인 권한(담당자 실행 확인·팀장 예외 승인)·자기 승인 금지는 기존 서비스가 판정한다. 실행은 로컬 모의 쇼핑몰만 부른다. */
    @PostMapping("/approvals/{id}/decision")
    ResponseEntity<?> decide(@PathVariable("id") String id, @Valid @RequestBody CancellationController.Decision body, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, WRITE);
        if (staff.denied() != null) return staff.denied();
        Long approval = SessionGate.id(id);
        Long conversation = approval == null ? null : db.queryForList("SELECT conversation_id FROM approvals WHERE organization_id = ? AND id = ?",
                Long.class, staff.organizationId(), approval).stream().findFirst().orElse(null);
        if (conversation == null || writable(staff, Long.toString(conversation)) == null) {
            return SessionGate.error(request, HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND", "볼 수 있는 승인 요청이 없습니다.");
        }
        var decided = cancellations.decide(staff.organizationId(), staff.userId(), approval, body.decision(), body.reasonCode(), body.reason());
        return ResponseEntity.ok("APPROVED".equals(decided.approvalStatus()) ? cancellations.run(staff.organizationId(), decided.taskId(), staff.userId()) : decided);
    }

    /** 읽기 범위: 같은 회사의 상담, 담당자는 그 고객 근거(담당 상담·진행 중 작업)가 있을 때만. */
    private Long visible(SessionGate.Staff staff, String id) {
        Long conversation = SessionGate.id(id);
        if (conversation == null) return null;
        Map<String, Object> row = db.queryForList("SELECT customer_id FROM conversations WHERE organization_id = ? AND id = ?",
                staff.organizationId(), conversation).stream().findFirst().orElse(null);
        if (row == null) return null;
        if (staff.is("AGENT") && !states.agentHasBasis(staff.organizationId(), ((Number) row.get("customer_id")).longValue(), staff.userId())) return null;
        return conversation;
    }

    /** 쓰기 범위: 팀장은 회사 상담, 담당자는 자기 담당 상담만. 담당이 아닌 상담은 있는지도 알리지 않는다. */
    private Long writable(SessionGate.Staff staff, String id) {
        Long conversation = SessionGate.id(id);
        if (conversation == null) return null;
        Map<String, Object> row = db.queryForList("SELECT assigned_user_id FROM conversations WHERE organization_id = ? AND id = ?",
                staff.organizationId(), conversation).stream().findFirst().orElse(null);
        if (row == null) return null;
        if (staff.is("AGENT") && (row.get("assigned_user_id") == null || ((Number) row.get("assigned_user_id")).longValue() != staff.userId())) return null;
        return conversation;
    }

    private static ResponseEntity<?> notFound(HttpServletRequest request) {
        return SessionGate.error(request, HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "볼 수 있는 상담이 없습니다.");
    }
}
