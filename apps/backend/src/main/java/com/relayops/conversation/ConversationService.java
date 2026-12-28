package com.relayops.conversation;

import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.audit.AuditOutboxRepository;
import com.relayops.ax.AiOrchestrationService;
import com.relayops.ax.queue.CsAiJobs;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ConversationService {
    private final ConversationRepository conversations;
    private final AuditOutboxRepository events;
    private final BusinessTimeService businessTime;
    private final AiOrchestrationService aiOrchestration;
    private final CsAiJobs aiJobs;
    private final boolean aiQueue;

    public ConversationService(ConversationRepository conversations, AuditOutboxRepository events,
                               BusinessTimeService businessTime, AiOrchestrationService aiOrchestration,
                               CsAiJobs aiJobs, @Value("${relayops.cs.ai-queue.enabled:false}") boolean aiQueue) {
        this.conversations = conversations;
        this.events = events;
        this.businessTime = businessTime;
        this.aiOrchestration = aiOrchestration;
        this.aiJobs = aiJobs;
        this.aiQueue = aiQueue;
    }

    /**
     * 대기열을 켜면 분석할 일만 같은 트랜잭션에 남기고 바로 응답한다(대기열 워커가 처리). 끄면 예전처럼 커밋 뒤 같은 요청 안에서 분석한다.
     */
    private void requestAnalysis(long organizationId, long conversationId) {
        if (aiQueue) {
            aiJobs.enqueue(organizationId, conversationId);
        } else {
            aiOrchestration.analyzeLatest(organizationId, conversationId);
        }
    }

    @Transactional
    public ConversationDetail create(long organizationId, long customerId, String subject, String body, Long relatedConversationId) {
        requireCustomer(organizationId, customerId);
        if (relatedConversationId != null
                && !conversations.relatedClosedCaseExists(organizationId, customerId, relatedConversationId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RELATED_CASE", "종료된 본인 Case만 연결할 수 있습니다.");
        }

        boolean vip = "VIP".equals(conversations.customerTier(organizationId, customerId));
        long id = conversations.create(
                organizationId,
                customerId,
                relatedConversationId,
                subject.strip(),
                vip ? "HIGH" : "NORMAL",
                vip ? "VIP" : null,
                businessTime.firstHumanResponseDueAt(organizationId, Instant.now())
        );
        conversations.addMessage(organizationId, id, "CUSTOMER", customerId, "HUMAN", false, body.strip());
        conversations.addStatusHistory(organizationId, id, null, ConversationStatus.IN_PROGRESS,
                "고객 문의 제출", "CUSTOMER", customerId);
        Actor actor = new Actor(organizationId, customerId, Actor.ActorType.CUSTOMER, Actor.Role.CUSTOMER);
        events.record(organizationId, id, "CASE_CREATED", actor, "고객 문의 제출",
                Map.of("status", ConversationStatus.IN_PROGRESS.name(), "relatedConversationId", relatedConversationId == null ? 0 : relatedConversationId));
        requestAnalysis(organizationId, id);
        return customerDetail(organizationId, customerId, id);
    }

    @Transactional
    public ConversationDetail consoleDetail(long organizationId, long actorId, long conversationId) {
        requireCaseReader(requireUser(organizationId, actorId));
        find(organizationId, conversationId);
        conversations.markRead(organizationId, conversationId, actorId);
        return buildConsoleDetail(organizationId, conversationId);
    }

    @Transactional(readOnly = true)
    public ConsoleBootstrap consoleBootstrap(long organizationId, long actorId, QueueKey queue, InquiryType type) {
        Actor actor = requireUser(organizationId, actorId);
        // 기획자는 작업자 목록만 받고 상담 목록은 빈 배열이다(CONTRACTS 10.4)
        List<ConversationSummary> all = actor.role() == Actor.Role.PLANNER
                ? List.of() : filterType(conversations.summaries(organizationId, actorId), type);
        return new ConsoleBootstrap(
                conversations.member(organizationId, actorId),
                conversations.members(organizationId),
                filter(all, queue),
                queueCounts(all),
                actor.role().name()
        );
    }

    /**
     * 상담 목록 한 쪽(R1, 세션 주소). 큐·문의 유형·담당 범위를 SQL에서 걸고 size+1건을 읽어 다음 쪽이 있는지 안다.
     * 큐별 수는 첫 쪽(after == null)에서만 센다. 순서는 {@link #consoleBootstrap}과 같고 마지막 자리는 id로 가른다.
     * @param assignee 상담사는 자기 담당만(그 밖의 역할은 null)
     */
    @Transactional(readOnly = true)
    public ConsolePage consolePage(long organizationId, long actorId, QueueKey queue, InquiryType type, Long assignee,
                                   int size, ConversationRepository.PageKey after, boolean withCounts) {
        Actor actor = requireUser(organizationId, actorId);
        List<Map<String, Object>> members = conversations.members(organizationId);
        if (actor.role() == Actor.Role.PLANNER) {
            return new ConsolePage(members, List.of(), withCounts ? emptyCounts() : null, null);
        }
        String intent = type == null ? null : intentOf(type);
        List<ConversationRepository.PageKey> keys = conversations.pageKeys(organizationId, actorId, assignee, queue, intent, after, size + 1);
        boolean hasNext = keys.size() > size;
        List<ConversationRepository.PageKey> page = hasNext ? keys.subList(0, size) : keys;
        Map<Long, ConversationSummary> byId = new java.util.HashMap<>();
        for (ConversationSummary item : conversations.summariesOf(organizationId, actorId,
                page.stream().map(ConversationRepository.PageKey::id).toList())) {
            byId.put(item.id(), item);
        }
        List<ConversationSummary> items = page.stream().map(k -> byId.get(k.id())).filter(java.util.Objects::nonNull).toList();
        return new ConsolePage(members, items, withCounts ? conversations.queueCounts(organizationId, actorId, intent) : null,
                hasNext ? page.get(page.size() - 1) : null);
    }

    private static Map<String, Long> emptyCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (QueueKey queue : QueueKey.values()) counts.put(queue.name(), 0L);
        return counts;
    }

    private static String intentOf(InquiryType type) {
        return switch (type) {
            case SHIPPING -> "SHIPPING_STATUS";
            case POLICY -> "POLICY_QUESTION";
            case CANCELLATION -> "ORDER_CANCELLATION";
            case UNCLASSIFIED -> "OTHER";
        };
    }

    @Transactional(readOnly = true)
    public Map<String, Long> queues(long organizationId, long actorId) {
        requireCaseReader(requireUser(organizationId, actorId));
        return queueCounts(conversations.summaries(organizationId, actorId));
    }

    @Transactional(readOnly = true)
    public CustomerBootstrap customerBootstrap(long organizationId, long customerId) {
        requireCustomer(organizationId, customerId);
        return new CustomerBootstrap(
                conversations.customer(organizationId, customerId),
                conversations.customerConversations(organizationId, customerId)
        );
    }

    private ConversationDetail buildConsoleDetail(long organizationId, long conversationId) {
        Conversation conversation = find(organizationId, conversationId);
        return new ConversationDetail(conversation, conversations.messages(organizationId, conversationId, false));
    }

    @Transactional(readOnly = true)
    public ConversationDetail customerDetail(long organizationId, long customerId, long conversationId) {
        Conversation conversation = conversations.findForCustomer(organizationId, customerId, conversationId)
                .orElseThrow(() -> notFound());
        return new ConversationDetail(conversation, conversations.messages(organizationId, conversationId, true));
    }

    @Transactional
    public ConversationDetail addAgentMessage(long organizationId, long actorId, long conversationId, String body, boolean internal) {
        Conversation current = lock(organizationId, conversationId);
        Actor actor = requireUser(organizationId, actorId);
        requireWritableBy(actor, current);
        requireOpen(current);

        long messageId = conversations.addMessage(organizationId, conversationId, "AGENT", actorId, "HUMAN", internal, body.strip());
        events.record(organizationId, conversationId, internal ? "INTERNAL_NOTE_CREATED" : "AGENT_MESSAGE_SENT",
                actor, internal ? "내부 메모 작성" : "상담 답변 전송", Map.of("messageId", messageId));
        if (!internal) {
            conversations.updateResponsibility(organizationId, conversationId,
                    current.assignedUserId() == null ? "TEAM_LEAD" : "AGENT",
                    businessTime.firstHumanResponseDueAt(organizationId, Instant.now()));
        }
        return buildConsoleDetail(organizationId, conversationId);
    }

    @Transactional
    public ConversationDetail addCustomerMessage(long organizationId, long customerId, long conversationId, String body) {
        Conversation current = lockForCustomer(organizationId, customerId, conversationId);
        requireOpen(current);
        Actor actor = new Actor(organizationId, customerId, Actor.ActorType.CUSTOMER, Actor.Role.CUSTOMER);
        long messageId = conversations.addMessage(organizationId, conversationId, "CUSTOMER", customerId, "HUMAN", false, body.strip());
        events.record(organizationId, conversationId, "CUSTOMER_MESSAGE_RECEIVED", actor, "고객 추가 회신", Map.of("messageId", messageId));

        if (current.status() == ConversationStatus.SNOOZED) {
            transitionLocked(current, ConversationStatus.IN_PROGRESS, "고객 정보 도착", null, null, null,
                    current.autoReplyBlocked(), actor);
        } else {
            String nextActor = current.autoReplyBlocked() || current.handoffReason() != null
                    ? (current.assignedUserId() == null ? "TEAM_LEAD" : "AGENT")
                    : "AI";
            conversations.updateResponsibility(organizationId, conversationId, nextActor,
                    businessTime.firstHumanResponseDueAt(organizationId, Instant.now()));
        }
        requestAnalysis(organizationId, conversationId);
        return customerDetail(organizationId, customerId, conversationId);
    }

    @Transactional
    public ConversationDetail assign(long organizationId, long actorId, long conversationId,
                                     Long assigneeId, String reason) {
        Conversation current = lock(organizationId, conversationId);
        Actor actor = requireUser(organizationId, actorId);
        if (!actor.isManager()) {
            throw forbidden("담당 배정은 운영 관리자 권한이 필요합니다.");
        }
        requireOpen(current);
        if (assigneeId != null && !conversations.assignableAgent(organizationId, assigneeId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ASSIGNEE_NOT_AVAILABLE",
                    "같은 조직의 근무 가능한 상담사만 배정할 수 있습니다.");
        }
        if (reason == null || reason.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ASSIGNMENT_REASON_REQUIRED", "담당 변경 사유가 필요합니다.");
        }
        Instant now = Instant.now();
        Instant dueAt = businessTime.firstHumanResponseDueAt(organizationId, now);
        if (conversations.assign(current, assigneeId, actorId, reason.strip(), now, dueAt) != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "CASE_CONCURRENTLY_CHANGED", "다른 작업자가 Case를 먼저 변경했습니다.");
        }
        events.record(organizationId, conversationId, "CASE_ASSIGNED", actor, reason.strip(),
                Map.of("fromUserId", current.assignedUserId() == null ? 0 : current.assignedUserId(),
                        "toUserId", assigneeId == null ? 0 : assigneeId,
                        "nextActor", assigneeId == null ? "TEAM_LEAD" : "AGENT",
                        "nextResponseDueAt", dueAt.toString()));
        return buildConsoleDetail(organizationId, conversationId);
    }

    @Transactional
    public ConversationDetail editMessage(long organizationId, long actorId, long messageId, String body) {
        Actor actor = requireUser(organizationId, actorId);
        ConversationRepository.MessageTarget target = requireEditableMessage(organizationId, messageId);
        Conversation current = lock(organizationId, target.conversationId());
        requireOpen(current);
        if (target.senderId() == null || target.senderId() != actorId) {
            throw forbidden("본인이 작성한 메시지만 수정할 수 있습니다.");
        }
        conversations.editMessage(organizationId, messageId, body.strip());
        events.record(organizationId, target.conversationId(), "MESSAGE_EDITED", actor, "상담사 메시지 수정",
                Map.of("messageId", messageId));
        return buildConsoleDetail(organizationId, target.conversationId());
    }

    @Transactional
    public ConversationDetail deleteMessage(long organizationId, long actorId, long messageId) {
        Actor actor = requireUser(organizationId, actorId);
        ConversationRepository.MessageTarget target = requireEditableMessage(organizationId, messageId);
        Conversation current = lock(organizationId, target.conversationId());
        requireOpen(current);
        boolean author = target.senderId() != null && target.senderId() == actorId;
        if (!author && !actor.isManager()) {
            throw forbidden("작성자 또는 운영 관리자 권한이 있어야 삭제할 수 있습니다.");
        }
        conversations.deleteMessage(organizationId, messageId);
        events.record(organizationId, target.conversationId(), "MESSAGE_DELETED", actor, "CRM 표시 제거",
                Map.of("messageId", messageId));
        return buildConsoleDetail(organizationId, target.conversationId());
    }

    @Transactional
    public ConversationDetail transition(long organizationId, long actorId, long conversationId,
                                         ConversationStatus target, String reason, String waitReason,
                                         Instant snoozeUntil, ResolutionOutcome outcome) {
        Conversation current = lock(organizationId, conversationId);
        Actor actor = requireUser(organizationId, actorId);
        requireWritableBy(actor, current);
        transitionLocked(current, target, reason, waitReason, snoozeUntil, outcome, current.autoReplyBlocked(), actor);
        return buildConsoleDetail(organizationId, conversationId);
    }

    @Transactional
    public ConversationDetail confirmResolution(long organizationId, long customerId, long conversationId, boolean resolved, String reason) {
        Conversation current = lockForCustomer(organizationId, customerId, conversationId);
        if (current.status() != ConversationStatus.RESOLVED) {
            throw new ApiException(HttpStatus.CONFLICT, "RESOLUTION_NOT_PENDING", "해결 확인을 기다리는 Case가 아닙니다.");
        }
        Actor actor = new Actor(organizationId, customerId, Actor.ActorType.CUSTOMER, Actor.Role.CUSTOMER);
        if (resolved) {
            transitionLocked(current, ConversationStatus.CLOSED, "고객 해결 확인", null, null,
                    ResolutionOutcome.CONFIRMED_RESOLVED, current.autoReplyBlocked(), actor);
        } else {
            String reopenReason = reason == null || reason.isBlank() ? "고객이 해결되지 않음을 선택" : reason.strip();
            transitionLocked(current, ConversationStatus.IN_PROGRESS, reopenReason, null, null,
                    null, true, actor);
        }
        return customerDetail(organizationId, customerId, conversationId);
    }

    @Transactional
    public SatisfactionResponse submitSatisfaction(long organizationId, long customerId, long conversationId,
                                                   int score, String comment) {
        Conversation current = lockForCustomer(organizationId, customerId, conversationId);
        if (current.status() != ConversationStatus.CLOSED) {
            throw new ApiException(HttpStatus.CONFLICT, "CASE_NOT_CLOSED", "종료된 Case에만 만족도를 남길 수 있습니다.");
        }
        if (conversations.satisfactionExists(organizationId, conversationId)) {
            throw new ApiException(HttpStatus.CONFLICT, "SATISFACTION_ALREADY_SUBMITTED", "만족도는 한 번만 제출할 수 있습니다.");
        }
        String normalizedComment = comment == null || comment.isBlank() ? null : comment.strip();
        conversations.addSatisfaction(organizationId, conversationId, customerId, score, normalizedComment);
        Actor actor = new Actor(organizationId, customerId, Actor.ActorType.CUSTOMER, Actor.Role.CUSTOMER);
        events.record(organizationId, conversationId, "SATISFACTION_SUBMITTED", actor, "고객 만족도 제출",
                Map.of("score", score, "hasComment", normalizedComment != null));
        return new SatisfactionResponse(conversationId, score, normalizedComment);
    }

    /** FR-121: 유예시간이 지난 Case 후보. 실제 종결 여부는 {@link #closeIfExpired}가 잠금 안에서 다시 판정한다. */
    @Transactional(readOnly = true)
    public List<long[]> graceClosureCandidates() {
        return conversations.graceClosureCandidates();
    }

    /**
     * FR-121 유예 종결. 해결 확인 대기가 유예시간(기본 72시간) 동안 이의 없이 지나면 ASSUMED_RESOLVED,
     * 고객 정보 대기가 기한(기본 48시간)을 넘기면 ABANDONED_NO_RESPONSE로 종결한다.
     * 고객 정보 대기는 만료 전에 한 번 안내하고, 안내 없이 만료됐다면 안내부터 하고 하루 더 기다린다.
     *
     * @return 수행한 일: CLOSED_ASSUMED, CLOSED_ABANDONED, REMINDED, NONE
     */
    @Transactional
    public String closeIfExpired(long organizationId, long conversationId, Instant now) {
        // 사람 전용 고객사(설계서 2부 10장)에는 시스템 안내 글도 자동 종결도 없다. 후보 SQL에서도 빼지만 여기서 한 번 더 막는다
        if (conversations.humanOnlyTenant(organizationId)) return "NONE";
        Conversation current = lock(organizationId, conversationId);
        Actor system = new Actor(organizationId, null, Actor.ActorType.SYSTEM, Actor.Role.SYSTEM);
        if (current.status() == ConversationStatus.RESOLVED) {
            Instant resolvedAt = conversations.lastEnteredAt(organizationId, conversationId, ConversationStatus.RESOLVED);
            int graceHours = conversations.resolutionGraceHours(organizationId);
            if (resolvedAt == null || resolvedAt.plus(Duration.ofHours(graceHours)).isAfter(now)) return "NONE";
            transitionLocked(current, ConversationStatus.CLOSED, "해결 확인 유예 " + graceHours + "시간 경과, 고객 이의 없음",
                    null, null, ResolutionOutcome.ASSUMED_RESOLVED, current.autoReplyBlocked(), system);
            return "CLOSED_ASSUMED";
        }
        if (current.status() == ConversationStatus.SNOOZED && current.snoozeUntil() != null) {
            boolean reminded = conversations.snoozeReminded(organizationId, conversationId);
            Instant reminderAt = current.snoozeUntil().minus(Duration.ofHours(SNOOZE_REMINDER_LEAD_HOURS));
            if (!reminded && !now.isBefore(reminderAt)) {
                Instant deadline = current.snoozeUntil().isAfter(now) ? current.snoozeUntil()
                        : now.plus(Duration.ofHours(SNOOZE_REMINDER_LEAD_HOURS));
                conversations.addMessage(organizationId, conversationId, "SYSTEM", null, "HUMAN", false,
                        "요청드린 정보를 보내 주시면 이어서 확인해 드리겠습니다. 기한까지 회신이 없으면 이 문의는 종료되며, "
                                + "필요하시면 언제든 새 문의로 다시 접수하실 수 있습니다.");
                conversations.markSnoozeReminded(current, deadline);
                events.record(organizationId, conversationId, "CUSTOMER_WAIT_REMINDED", system, "고객 정보 대기 만료 전 안내",
                        Map.of("snoozeUntil", deadline.toString()));
                return "REMINDED";
            }
            if (reminded && !current.snoozeUntil().isAfter(now)) {
                conversations.addMessage(organizationId, conversationId, "SYSTEM", null, "HUMAN", false,
                        "요청드린 정보가 기한까지 도착하지 않아 이 문의를 종료합니다. 필요하시면 언제든 새 문의로 접수해 주세요.");
                transitionLocked(current, ConversationStatus.CLOSED, "고객 정보 대기 기한 경과, 고객 응답 없음",
                        null, null, ResolutionOutcome.ABANDONED_NO_RESPONSE, current.autoReplyBlocked(), system);
                return "CLOSED_ABANDONED";
            }
        }
        return "NONE";
    }

    static final int SNOOZE_REMINDER_LEAD_HOURS = 24;

    private void transitionLocked(Conversation current, ConversationStatus target, String reason,
                                  String waitReason, Instant snoozeUntil, ResolutionOutcome outcome,
                                  boolean autoReplyBlocked, Actor actor) {
        if (!ConversationStateMachine.canTransition(current.status(), target)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_CASE_TRANSITION",
                    current.status() + " 상태에서 " + target + " 상태로 변경할 수 없습니다.");
        }
        if (reason == null || reason.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "STATUS_REASON_REQUIRED", "상태 변경 사유가 필요합니다.");
        }
        if (target == ConversationStatus.SNOOZED && (waitReason == null || waitReason.isBlank() || snoozeUntil == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WAIT_CONTEXT_REQUIRED", "고객 대기에는 대기 이유와 재개 시각이 필요합니다.");
        }
        if (target == ConversationStatus.SNOOZED && !snoozeUntil.isAfter(Instant.now())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SNOOZE_UNTIL", "재개 시각은 현재보다 이후여야 합니다.");
        }
        if (target == ConversationStatus.RESOLVED) {
            if (conversations.hasOpenRequiredTask(current.organizationId(), current.id())) {
                throw new ApiException(HttpStatus.CONFLICT, "REQUIRED_TASK_OPEN", "필수 업무가 끝나지 않았습니다.");
            }
            if (conversations.hasPendingApproval(current.organizationId(), current.id())) {
                throw new ApiException(HttpStatus.CONFLICT, "APPROVAL_PENDING", "대기 중인 승인이 있습니다.");
            }
            if (!conversations.hasPublicFinalResponse(current.organizationId(), current.id())) {
                throw new ApiException(HttpStatus.CONFLICT, "FINAL_RESPONSE_REQUIRED", "고객에게 보낸 최종 답변이 필요합니다.");
            }
        }
        if (target == ConversationStatus.CLOSED && outcome == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "RESOLUTION_OUTCOME_REQUIRED", "종료 결과가 필요합니다.");
        }
        if (target == ConversationStatus.CLOSED && current.status() == ConversationStatus.SNOOZED
                && outcome != ResolutionOutcome.ABANDONED_NO_RESPONSE) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_CASE_TRANSITION",
                    "고객 대기 중인 Case는 정보 대기 만료로만 종료할 수 있습니다.");
        }
        if (outcome == ResolutionOutcome.ESCALATED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RESOLUTION_OUTCOME", "이관은 종료 결과가 아닙니다.");
        }

        String normalizedWaitReason = target == ConversationStatus.SNOOZED ? waitReason.strip() : null;
        Instant normalizedSnoozeUntil = target == ConversationStatus.SNOOZED ? snoozeUntil : null;
        String nextActor = switch (target) {
            case SNOOZED, RESOLVED -> "CUSTOMER";
            case CLOSED -> "SYSTEM";
            case IN_PROGRESS -> current.assignedUserId() == null ? "TEAM_LEAD" : "AGENT";
        };
        Instant nextDueAt = target == ConversationStatus.IN_PROGRESS
                ? businessTime.firstHumanResponseDueAt(current.organizationId(), Instant.now())
                : null;
        if (target == ConversationStatus.CLOSED) {
            // 종료된 Case는 DB Trigger(CLOSED_CASE_IMMUTABLE)가 모든 변경을 막으므로 담당 정보를 종료 전에 기록한다.
            conversations.updateResponsibility(current.organizationId(), current.id(), nextActor, nextDueAt);
        }
        if (conversations.transition(current, target, normalizedWaitReason, normalizedSnoozeUntil, outcome, autoReplyBlocked) != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "CASE_CONCURRENTLY_CHANGED", "다른 작업자가 Case를 먼저 변경했습니다.");
        }
        conversations.addStatusHistory(current.organizationId(), current.id(), current.status(), target,
                reason.strip(), actor.type().name(), actor.actorId());
        events.record(current.organizationId(), current.id(), "CASE_STATUS_CHANGED", actor, reason.strip(),
                Map.of("from", current.status().name(), "to", target.name(), "autoReplyBlocked", autoReplyBlocked));
        if (target != ConversationStatus.CLOSED) {
            conversations.updateResponsibility(current.organizationId(), current.id(), nextActor, nextDueAt);
        }
    }

    private Actor requireUser(long organizationId, long userId) {
        String role = conversations.memberRole(organizationId, userId);
        if (role == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        }
        return new Actor(organizationId, userId, Actor.ActorType.USER, Actor.Role.valueOf(role));
    }

    /** 상담 목록·상세·Queue는 기획자에게 열지 않는다(CONTRACTS 10.4, 설계 v6 D3). */
    private static void requireCaseReader(Actor actor) {
        if (actor.role() == Actor.Role.PLANNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "기획자는 상담 목록·상세를 볼 수 없습니다.");
        }
    }

    private void requireWritableBy(Actor actor, Conversation conversation) {
        if (actor.isManager()) {
            return;
        }
        if (actor.role() != Actor.Role.AGENT || conversation.assignedUserId() == null
                || conversation.assignedUserId() != actor.actorId()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "담당 Case만 변경할 수 있습니다.");
        }
    }

    private void requireCustomer(long organizationId, long customerId) {
        if (!conversations.customerExists(organizationId, customerId)) {
            throw notFound();
        }
    }

    private Conversation find(long organizationId, long conversationId) {
        return conversations.find(organizationId, conversationId).orElseThrow(() -> notFound());
    }

    private Conversation lock(long organizationId, long conversationId) {
        try {
            return conversations.findForUpdate(organizationId, conversationId);
        } catch (java.util.NoSuchElementException exception) {
            throw notFound();
        }
    }

    private Conversation lockForCustomer(long organizationId, long customerId, long conversationId) {
        Conversation current = lock(organizationId, conversationId);
        if (current.customerId() != customerId) {
            throw notFound();
        }
        return current;
    }

    private void requireOpen(Conversation conversation) {
        if (conversation.status() == ConversationStatus.CLOSED) {
            throw new ApiException(HttpStatus.CONFLICT, "CLOSED_CASE_IMMUTABLE", "종료된 Case는 변경할 수 없습니다.");
        }
    }

    private ConversationRepository.MessageTarget requireEditableMessage(long organizationId, long messageId) {
        ConversationRepository.MessageTarget target = conversations.messageTarget(organizationId, messageId);
        if (target == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "메시지를 찾을 수 없습니다.");
        }
        if (!"AGENT".equals(target.senderType()) || !"HUMAN".equals(target.generatedBy())) {
            throw forbidden("상담사가 작성한 메시지만 수정하거나 삭제할 수 있습니다.");
        }
        if (target.deleted()) {
            throw new ApiException(HttpStatus.CONFLICT, "MESSAGE_ALREADY_DELETED", "이미 삭제된 메시지입니다.");
        }
        return target;
    }

    private List<ConversationSummary> filter(List<ConversationSummary> all, QueueKey queue) {
        List<ConversationSummary> matched = all.stream().filter(item -> switch (queue) {
            case ALL -> true;
            case UNREAD -> item.unread();
            case AI_PROCESSING -> item.aiProcessing();
            case HUMAN_RESPONSE_REQUIRED -> item.responseRequired();
            case EXECUTION_CONFIRMATION -> item.approvalPending() && "AGENT".equals(item.approvalAuthority());
            case EXCEPTION_APPROVAL -> item.approvalPending() && "MANAGER".equals(item.approvalAuthority());
            case EXECUTION_FAILED -> item.executionFailed();
            case RESOLUTION_CONFIRMATION -> item.status() == ConversationStatus.RESOLVED;
            case CLOSED -> item.status() == ConversationStatus.CLOSED;
        }).toList();
        // FR-008: 거래 결정은 오래 기다린 순으로 처리한다
        if (queue == QueueKey.EXECUTION_CONFIRMATION || queue == QueueKey.EXCEPTION_APPROVAL) {
            matched = matched.stream().sorted(Comparator.comparing(ConversationSummary::approvalRequestedAt,
                    Comparator.nullsLast(Comparator.naturalOrder()))).toList();
        }
        // FR-103·ADR-049: 응답 기한이나 환급 기한(L-17)을 넘긴 Case를 행동 Queue 상단에 둔다. 나머지 순서는 유지한다
        if (queue != QueueKey.ALL && queue != QueueKey.UNREAD && queue != QueueKey.CLOSED) {
            matched = matched.stream().sorted(Comparator.comparing(item -> !overdue(item))).toList();
        }
        return matched;
    }

    private static boolean overdue(ConversationSummary item) {
        return item.responseOverdue() || item.refundOverdue();
    }

    /** FR-119 문의 유형 보조 필터. 최신 분석 의도로 나누며 Queue 필터와 함께 쓴다. */
    private List<ConversationSummary> filterType(List<ConversationSummary> all, InquiryType type) {
        if (type == null) return all;
        return all.stream().filter(item -> switch (type) {
            case SHIPPING -> "SHIPPING_STATUS".equals(item.intent());
            case POLICY -> "POLICY_QUESTION".equals(item.intent());
            case CANCELLATION -> "ORDER_CANCELLATION".equals(item.intent());
            case UNCLASSIFIED -> "OTHER".equals(item.intent());
        }).toList();
    }

    private Map<String, Long> queueCounts(List<ConversationSummary> all) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (QueueKey queue : QueueKey.values()) {
            counts.put(queue.name(), (long) filter(all, queue).size());
        }
        return counts;
    }

    private ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", message);
    }

    private ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CASE_NOT_FOUND", "Case를 찾을 수 없습니다.");
    }

    public record ConversationDetail(Conversation conversation, List<Message> messages) {
    }

    public record ConsoleBootstrap(Map<String, Object> currentUser, List<Map<String, Object>> members,
                                   List<ConversationSummary> conversations, Map<String, Long> queueCounts,
                                   String role) {
    }

    /** @param next 다음 쪽 열쇠(없으면 null) */
    public record ConsolePage(List<Map<String, Object>> members, List<ConversationSummary> conversations,
                              Map<String, Long> queueCounts, ConversationRepository.PageKey next) {
    }

    public record CustomerBootstrap(Map<String, Object> customer, List<Map<String, Object>> conversations) {
    }

    public record SatisfactionResponse(long conversationId, int score, String comment) {
    }

    /**
     * REQUIREMENTS 3.4 행동 Queue 6종과 FR-002 목록 필터. ALL·UNREAD·CLOSED는 다음 행동이 없는 보조 필터라
     * 행동 Queue가 아니다. 실행 확인(상담사 권한)과 예외 승인(팀장 권한)은 결정하는 사람이 달라 나눈다.
     */
    public enum QueueKey {
        ALL,
        UNREAD,
        AI_PROCESSING,
        HUMAN_RESPONSE_REQUIRED,
        EXECUTION_CONFIRMATION,
        EXCEPTION_APPROVAL,
        EXECUTION_FAILED,
        RESOLUTION_CONFIRMATION,
        CLOSED
    }

    /** REQUIREMENTS 3.4 문의 유형 보조 필터: 배송·정책·주문 취소·분류 불가 */
    public enum InquiryType { SHIPPING, POLICY, CANCELLATION, UNCLASSIFIED }
}
