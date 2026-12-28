package com.relayops.ax;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.ddaiga.HumanOnlyTenants;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import com.relayops.audit.AuditOutboxRepository;
import com.relayops.commerce.CancellationService;
import com.relayops.conversation.Conversation;
import com.relayops.conversation.ConversationRepository;
import com.relayops.conversation.ConversationStatus;
import com.relayops.conversation.BusinessTimeService;
import com.relayops.crm.caution.CustomerCaution;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class AxRoutingService {
    private static final Set<String> VALID_INTENTS = Set.of(
            "ORDER_CANCELLATION", "SHIPPING_STATUS", "POLICY_QUESTION", "RETURN_WITHDRAWAL", "OTHER");
    private static final Set<String> VALID_SENTIMENTS = Set.of("POSITIVE", "NEUTRAL", "NEGATIVE");
    private static final Set<String> VALID_SIGNALS = Set.of(
            "HONORIFIC_BREAK", "SARCASM", "CONVERSATION_SHUTDOWN", "PROFANITY", "THREAT", "REPEATED_PUNCTUATION");
    private static final Set<String> VALID_ACTIONS = Set.of(
            "ANSWER_WITH_ORDER_STATUS", "ANSWER_WITH_POLICY", "ASK_CUSTOMER_INFO",
            "REQUEST_CANCELLATION_APPROVAL", "ESCALATE");
    private static final Set<String> VALID_RISKS = Set.of("LOW", "MEDIUM", "HIGH");

    private static final Pattern HUMAN_NOUN = Pattern.compile("(상담사|상담원|직원|담당자|사람|AI|에이아이|봇|기계)");
    private static final Pattern HUMAN_REQUEST = Pattern.compile(
            "(연결|바꿔|바꿔주|돌려|넘겨|사람\\s*좀).{0,12}(줘|주세요|해줘|부탁|원해|싶어)|" +
            "((AI|에이아이|봇|기계)\\s*말고).{0,12}(상담사|상담원|직원|담당자|사람)|" +
            "(상담사|상담원|직원|담당자|사람).{0,8}(연결|바꿔|불러).{0,8}(줘|주세요|해줘|부탁)");
    private static final Pattern PAST_HUMAN_REFERENCE = Pattern.compile(
            "(상담사|상담원|직원|담당자)(님)?(이|가)?\\s*(전에|아까)?\\s*(알려|말해|안내해).{0,12}(대로|줬|주셨)");
    private static final Pattern LEGAL_BODY = Pattern.compile(
            "(공정위|공정거래위원회|소비자원|한국소비자원|법원|경찰|금감원|금융감독원)");
    private static final Pattern LEGAL_ACTION = Pattern.compile(
            "(신고|접수|소송|고소|고발|제소|민원).{0,14}(하겠|할\\s*겁|하려|할게|합니다|넣겠|제기|신청)");
    private static final Pattern ABUSE_OR_THREAT = Pattern.compile(
            "(ㅅㅂ|시발|씨발|병신|개새|꺼져|죽여|가만\\s*안\\s*(둬|둔다|둘)|찾아가|장난하냐|이딴)");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ConversationRepository conversations;
    private final AuditOutboxRepository events;
    private final CancellationService cancellations;
    private final BusinessTimeService businessTime;
    private static final Set<String> FAILURE_STAGES = Set.of("SCHEMA", "CONTENT", "CALL_CONTRACT", "PROVIDER");

    private final CsRouteMap routeMap;
    private final ContextSnapshotService snapshots;
    private final CsGuidanceBranch guidance;

    private final HumanOnlyTenants humanOnly;

    public AxRoutingService(JdbcTemplate db, ObjectMapper json, ConversationRepository conversations,
                            AuditOutboxRepository events, CancellationService cancellations,
                            BusinessTimeService businessTime, CsRouteMap routeMap,
                            ContextSnapshotService snapshots, CsGuidanceBranch guidance, HumanOnlyTenants humanOnly) {
        this.db = db;
        this.humanOnly = humanOnly;
        this.json = json;
        this.conversations = conversations;
        this.events = events;
        this.cancellations = cancellations;
        this.businessTime = businessTime;
        this.routeMap = routeMap;
        this.snapshots = snapshots;
        this.guidance = guidance;
    }

    public record Evidence(Long policyId, Long policyVersionId, String version, String indexVersion,
                           String sourceRef, String excerpt) {}

    public record Analysis(String runId, String summary, String intent, String csType, Double confidence, String sentiment,
                           List<String> sentimentSignals, List<Long> signalMessageIds,
                           String riskLevel, String recommendedAction, Boolean requiresApproval,
                           String draftResponse, List<Evidence> evidence, String provider, String model,
                           String promptVersion, Long durationMs) {}

    public record Decision(long analysisRunId, String providerRunId, String route, String disposition,
                           String reasonCode, boolean autoSent, Long messageId, Long taskId, Long approvalId,
                           String requiredAuthority) {}

    private record Context(Conversation conversation, long triggerMessageId, String latestCustomerMessage,
                           Long orderId, String requestedOperation, String idempotencyKey, Long snapshotId) {}

    private record Settings(double minConfidence, int maxAutoReplies, int maxAssistReplies,
                            int repeatLimit, int postAutoReplyLimit, int resolutionGraceHours,
                            int customerInformationWaitHours) {}

    @Transactional
    public Decision route(long organizationId, long conversationId, JsonNode request) {
        // 사람 전용 고객사(설계서 2부 10장)는 경로 판정을 하지 않는다. 자동 답변·재질문·안내 글이 이 길로 생기지 않게 입구에서 막는다
        if (humanOnly.isHumanOnly(organizationId)) {
            throw new ApiException(HttpStatus.CONFLICT, "HUMAN_ONLY_TENANT", "이 고객사의 상담은 사람만 응대합니다. 경로 판정을 하지 않습니다.");
        }
        Conversation conversation = lockConversation(organizationId, conversationId);
        String suppliedRunId = text(request.path("analysis"), "runId");
        if (blank(suppliedRunId)) suppliedRunId = text(request, "runId"); // 실패 전달은 분석 본문 없이 실행 ID만 온다
        if (!blank(suppliedRunId)) {
            Decision existing = existingDecision(organizationId, suppliedRunId);
            if (existing != null) return existing;
        }

        Context context = context(organizationId, conversation, request);

        // CONTRACTS 4.2.2: 분석하는 동안 맥락이 바뀌었으면 옛 분석을 쓰지 않는다. 실패 응답도 최신 처리를 덮어쓰지 않는다.
        if (context.snapshotId() != null) {
            ContextSnapshotService.Change change =
                    snapshots.changedSince(organizationId, conversationId, context.snapshotId());
            if (change != null) {
                String providerRunId = blank(suppliedRunId) ? generatedRunId() : suppliedRunId;
                long runId = insertRun(organizationId, conversationId, context, providerRunId, null, request);
                events.record(organizationId, conversationId, "AX_ANALYSIS_DISCARDED", system(organizationId),
                        "분석 이후 맥락 변경: " + change.name(), Map.of("analysisRunId", runId, "change", change.name()));
                if (change.needsHuman() && conversation.status() != ConversationStatus.CLOSED) {
                    return handoff(organizationId, context, runId, providerRunId,
                            "R2_INSUFFICIENT", "HANDOFF", "CONTEXT_CHANGED");
                }
                updateDecision(runId, "R2_INSUFFICIENT", "STALE_DISCARDED", change.name(), false, null, null, null);
                return new Decision(runId, providerRunId, "R2_INSUFFICIENT", "STALE_DISCARDED", change.name(),
                        false, null, null, null, null);
            }
        }

        String failureCode = text(request, "failureCode");
        if (!blank(failureCode)) {
            String providerRunId = blank(suppliedRunId) ? generatedRunId() : suppliedRunId;
            long runId = insertRun(organizationId, conversationId, context, providerRunId, null, request);
            String reason = "PROVIDER_FAILURE".equals(failureCode) ? failureCode : "INVALID_AI_OUTPUT";
            recordFailureStage(runId, failureStage(text(request, "failureStage"), reason));
            return handoff(organizationId, context, runId, providerRunId, "R4_FAILURE", "FAILURE", reason);
        }

        Analysis analysis;
        try {
            JsonNode analysisNode = request.get("analysis");
            if (analysisNode == null || !analysisNode.isObject()) throw new IllegalArgumentException();
            analysis = json.treeToValue(analysisNode, Analysis.class);
        } catch (Exception exception) {
            String providerRunId = blank(suppliedRunId) ? generatedRunId() : suppliedRunId;
            long runId = insertRun(organizationId, conversationId, context, providerRunId, null, request);
            recordFailureStage(runId, "SCHEMA");
            return handoff(organizationId, context, runId, providerRunId,
                    "R4_FAILURE", "FAILURE", "INVALID_AI_OUTPUT");
        }

        String providerRunId = blank(analysis.runId()) ? generatedRunId() : analysis.runId();
        String schemaError = schemaError(organizationId, conversationId, context, analysis);
        long runId = insertRun(organizationId, conversationId, context, providerRunId, analysis, request);
        if (schemaError != null) {
            recordFailureStage(runId, "SCHEMA");
            return handoff(organizationId, context, runId, providerRunId,
                    "R4_FAILURE", "FAILURE", "INVALID_AI_OUTPUT");
        }
        storeEvidence(organizationId, runId, analysis.evidence());
        return decide(organizationId, context, runId, providerRunId, analysis);
    }

    private Decision decide(long organizationId, Context context, long runId,
                            String providerRunId, Analysis analysis) {
        Settings settings = settings(organizationId);

        String overrideReason = automationOverrideReason(context.conversation());
        if (overrideReason != null) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", overrideReason);
        }
        if (humanRequested(context.latestCustomerMessage())) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "HUMAN_REQUESTED");
        }
        if (legalReviewRequired(context.latestCustomerMessage())) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "LEGAL_REVIEW_REQUIRED");
        }
        if (unrecoverableSentiment(organizationId, context, analysis)) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "NEGATIVE_SENTIMENT");
        }
        if (repeatWithoutProgress(organizationId, context, analysis.intent(), settings.repeatLimit())) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "REPEATED_WITHOUT_PROGRESS");
        }
        if (postAutoReplyMessages(organizationId, context.conversation().id()) >= settings.postAutoReplyLimit()) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "AUTO_REPLY_NOT_LANDING");
        }

        if (Boolean.TRUE.equals(analysis.requiresApproval())
                || "REQUEST_CANCELLATION_APPROVAL".equals(analysis.recommendedAction())) {
            return approval(organizationId, context, runId, providerRunId, analysis);
        }

        // CC-03: 거래 변경(R3)을 거른 뒤에 경로 표를 본다. 표는 자동화를 좁힐 수만 있다.
        CsRouteMap.Resolution csRoute = routeMap.resolve(analysis.csType());
        if (csRoute.route() == CsRouteMap.Route.ASK_ONCE_THEN_HUMAN) {
            if ("ASK_CUSTOMER_INFO".equals(analysis.recommendedAction())
                    && assistReplyCount(organizationId, context.conversation().id()) < settings.maxAssistReplies()) {
                return clarify(organizationId, context, runId, providerRunId, analysis, settings);
            }
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "UNCLASSIFIED");
        }
        if (csRoute.route() == CsRouteMap.Route.HUMAN_HANDOFF) {
            if (!csRoute.listed()) {
                return handoff(organizationId, context, runId, providerRunId,
                        "R2_INSUFFICIENT", "HANDOFF", "UNCLASSIFIED");
            }
            if (csRoute.priority() == CsRouteMap.Priority.URGENT) {
                raisePriority(organizationId, context.conversation().id(), csRoute.csType() + " 최우선 사람 연결");
            }
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "HUMAN_JUDGMENT_REQUIRED");
        }
        boolean escalatedOnGuideType = csRoute.automatable() && "ESCALATE".equals(analysis.recommendedAction());
        if (!isAllowedIntent(organizationId, analysis.intent()) || "OTHER".equals(analysis.intent())
                || ("ESCALATE".equals(analysis.recommendedAction()) && !escalatedOnGuideType)) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "UNCLASSIFIED");
        }
        if (analysis.confidence() < settings.minConfidence()) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "LOW_CONFIDENCE");
        }
        if (!orderContextExists(organizationId, context)) {
            if ("ASK_CUSTOMER_INFO".equals(analysis.recommendedAction())
                    && assistReplyCount(organizationId, context.conversation().id()) < settings.maxAssistReplies()) {
                return clarify(organizationId, context, runId, providerRunId, analysis, settings);
            }
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "MISSING_CONTEXT");
        }
        // 설계서 7절: 같은 유형 안에서도 안내에 필요한 값이 원장에 확인돼 있을 때만 자동으로 보낸다.
        if (csRoute.listed()) {
            CsGuidanceBranch.Handoff branch = guidance.check(organizationId, csRoute.csType(), context.orderId());
            if (branch != null) {
                events.record(organizationId, context.conversation().id(), "AX_GUIDANCE_BRANCH", system(organizationId),
                        branch.detail(), Map.of("analysisRunId", runId, "csType", csRoute.csType(),
                                "reasonCode", branch.reasonCode()));
                if (branch.urgent()) {
                    raisePriority(organizationId, context.conversation().id(), csRoute.csType() + " " + branch.detail());
                }
                return handoff(organizationId, context, runId, providerRunId,
                        "R2_INSUFFICIENT", "HANDOFF", branch.reasonCode());
            }
        }
        // 원장 값이 갖춰졌는데도 AI가 이 건은 사람 판단이 필요하다고 보면(예: 배송비 청구액 이의) 사람에게 넘긴다.
        if (escalatedOnGuideType) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "HUMAN_JUDGMENT_REQUIRED");
        }
        if (!actionMatchesIntent(analysis) || !actionMatchesCsRoute(csRoute, analysis)) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "UNCLASSIFIED");
        }
        if (!policyEvidenceValid(organizationId, analysis.evidence())
                || (csRoute.listed() && !evidenceCoversCsType(organizationId, analysis.evidence(), csRoute.csType()))) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "NO_POLICY_EVIDENCE");
        }
        if ("NEGATIVE".equals(analysis.sentiment())
                && assistReplyCount(organizationId, context.conversation().id()) >= settings.maxAssistReplies()) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "AUTO_REPLY_LIMIT_REACHED");
        }
        if (autoReplyCount(organizationId, context.conversation().id()) >= settings.maxAutoReplies()) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "AUTO_REPLY_LIMIT_REACHED");
        }
        return autoReply(organizationId, context, runId, providerRunId, analysis);
    }

    private Context context(long organizationId, Conversation conversation, JsonNode request) {
        Long requestedMessageId = nullableLong(request, "triggerMessageId");
        Map<String, Object> message;
        if (requestedMessageId == null) {
            List<Map<String, Object>> latest = db.queryForList("""
                    SELECT id, body FROM messages
                    WHERE organization_id=? AND conversation_id=? AND sender_type='CUSTOMER' AND deleted_at IS NULL
                    ORDER BY id DESC LIMIT 1
                    """, organizationId, conversation.id());
            if (latest.isEmpty()) throw badRequest("TRIGGER_MESSAGE_REQUIRED", "분석할 고객 메시지가 없습니다.");
            message = latest.get(0);
        } else {
            List<Map<String, Object>> found = db.queryForList("""
                    SELECT id, body FROM messages
                    WHERE organization_id=? AND conversation_id=? AND id=? AND sender_type='CUSTOMER' AND deleted_at IS NULL
                    """, organizationId, conversation.id(), requestedMessageId);
            if (found.isEmpty()) throw badRequest("INVALID_TRIGGER_MESSAGE", "이 Case의 고객 메시지만 분석할 수 있습니다.");
            message = found.get(0);
        }
        long triggerMessageId = number(message, "id");
        Long orderId = nullableLong(request, "orderId");
        return new Context(conversation, triggerMessageId, String.valueOf(message.get("body")), orderId,
                text(request, "requestedOperation"), text(request, "idempotencyKey"),
                nullableLong(request, "contextSnapshotId"));
    }

    private String schemaError(long organizationId, long conversationId, Context context, Analysis analysis) {
        if (analysis == null || blank(analysis.runId()) || blank(analysis.summary())
                || !VALID_INTENTS.contains(analysis.intent())
                || analysis.confidence() == null || analysis.confidence() < 0 || analysis.confidence() > 1
                || !VALID_SENTIMENTS.contains(analysis.sentiment()) || analysis.sentimentSignals() == null
                || analysis.signalMessageIds() == null || !VALID_RISKS.contains(analysis.riskLevel())
                || !VALID_ACTIONS.contains(analysis.recommendedAction()) || analysis.requiresApproval() == null
                || analysis.evidence() == null || blank(analysis.provider()) || blank(analysis.model())
                || blank(analysis.promptVersion()) || analysis.durationMs() == null || analysis.durationMs() < 0
                || !VALID_SIGNALS.containsAll(analysis.sentimentSignals())
                || (analysis.csType() != null && analysis.csType().length() > 20)) {
            return "INVALID_AI_OUTPUT";
        }
        if (Set.copyOf(analysis.sentimentSignals()).size() != analysis.sentimentSignals().size()
                || Set.copyOf(analysis.signalMessageIds()).size() != analysis.signalMessageIds().size()) {
            return "INVALID_AI_OUTPUT";
        }
        for (Long messageId : analysis.signalMessageIds()) {
            if (messageId == null || db.queryForObject("""
                    SELECT count(*) FROM messages WHERE organization_id=? AND conversation_id=?
                    AND id=? AND sender_type='CUSTOMER' AND deleted_at IS NULL
                    """, Integer.class, organizationId, conversationId, messageId) != 1) {
                return "INVALID_AI_OUTPUT";
            }
        }
        if (("ANSWER_WITH_ORDER_STATUS".equals(analysis.recommendedAction())
                || "ANSWER_WITH_POLICY".equals(analysis.recommendedAction())
                || "ASK_CUSTOMER_INFO".equals(analysis.recommendedAction()))
                && blank(analysis.draftResponse())) {
            return "INVALID_AI_OUTPUT";
        }
        for (Evidence evidence : analysis.evidence()) {
            if (evidence == null || evidence.policyId() == null || evidence.policyVersionId() == null
                    || evidence.policyId() <= 0 || evidence.policyVersionId() <= 0 || parseVersion(evidence.version()) == null
                    || blank(evidence.indexVersion()) || blank(evidence.sourceRef()) || blank(evidence.excerpt())) {
                return "INVALID_AI_OUTPUT";
            }
        }
        return null;
    }

    private long insertRun(long organizationId, long conversationId, Context context, String providerRunId,
                           Analysis analysis, JsonNode rawRequest) {
        return db.queryForObject("""
                INSERT INTO ax_analysis_runs(
                    organization_id,conversation_id,trigger_message_id,order_id,provider_run_id,
                    provider,model,prompt_version,duration_ms,intent,cs_type,confidence,sentiment,risk_level,
                    recommended_action,requires_approval,summary,context_snapshot_id,raw_payload
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CAST(? AS jsonb)) RETURNING id
                """, Long.class,
                organizationId, conversationId, context.triggerMessageId(), context.orderId(), providerRunId,
                analysis == null ? null : analysis.provider(), analysis == null ? null : analysis.model(),
                analysis == null ? null : analysis.promptVersion(), analysis == null ? null : analysis.durationMs(),
                analysis == null ? null : analysis.intent(), analysis == null ? null : csTypeOrUnknown(analysis),
                analysis == null ? null : analysis.confidence(),
                analysis == null ? null : analysis.sentiment(), analysis == null ? null : analysis.riskLevel(),
                analysis == null ? null : analysis.recommendedAction(), analysis == null ? null : analysis.requiresApproval(),
                analysis == null || blank(analysis.summary()) ? null : shorten(analysis.summary().strip(), 2000),
                context.snapshotId(), raw(rawRequest));
    }

    private void storeEvidence(long organizationId, long runId, List<Evidence> evidenceList) {
        for (Evidence evidence : evidenceList) {
            Integer exists = db.queryForObject("""
                    SELECT count(*) FROM policy_versions
                    WHERE organization_id=? AND id=? AND policy_id=?
                    """, Integer.class, organizationId, evidence.policyVersionId(), evidence.policyId());
            if (exists == null || exists == 0) continue;
            db.update("""
                    INSERT INTO ax_analysis_evidence(
                        analysis_run_id,organization_id,policy_id,policy_version_id,policy_version,
                        index_version,source_ref,excerpt
                    ) VALUES(?,?,?,?,?,?,?,?)
                    """, runId, organizationId, evidence.policyId(), evidence.policyVersionId(),
                    parseVersion(evidence.version()), evidence.indexVersion(), evidence.sourceRef(), evidence.excerpt());
        }
    }

    private Settings settings(long organizationId) {
        Map<String, Object> row = db.queryForMap("SELECT * FROM organization_settings WHERE organization_id=?", organizationId);
        return new Settings(((Number) row.get("min_automation_confidence")).doubleValue(),
                (int) number(row, "max_auto_replies_per_case"),
                (int) number(row, "max_assist_replies_per_case"),
                (int) number(row, "repeat_without_progress_limit"),
                (int) number(row, "post_auto_reply_message_limit"),
                (int) number(row, "resolution_grace_hours"),
                (int) number(row, "customer_information_wait_hours"));
    }

    private Decision autoReply(long organizationId, Context context, long runId,
                               String providerRunId, Analysis analysis) {
        requireActive(context.conversation());
        String purpose = "NEGATIVE".equals(analysis.sentiment()) ? "RECOVERY" : "AUTO_ANSWER";
        long messageId = addAiMessage(organizationId, context.conversation().id(), runId,
                purpose, analysis.draftResponse(), analysis.evidence());
        transitionToResolved(organizationId, context.conversation(), purpose.equals("RECOVERY")
                ? "AI 회복 응답 후 해결 확인 대기" : "AI 자동 답변 후 해결 확인 대기");
        updateDecision(runId, "R1_AUTO", "AUTO_REPLY", null, true, messageId, null, null);
        events.record(organizationId, context.conversation().id(), "AI_AUTO_REPLY_SENT",
                system(organizationId), "R1 자동 답변 게이트 통과",
                Map.of("analysisRunId", runId, "messageId", messageId, "purpose", purpose));
        return new Decision(runId, providerRunId, "R1_AUTO", "AUTO_REPLY", null,
                true, messageId, null, null, null);
    }

    private Decision clarify(long organizationId, Context context, long runId, String providerRunId,
                             Analysis analysis, Settings settings) {
        requireActive(context.conversation());
        long messageId = addAiMessage(organizationId, context.conversation().id(), runId,
                "CLARIFICATION", analysis.draftResponse(), List.of());
        Instant snoozeUntil = Instant.now().plusSeconds(Math.multiplyExact(settings.customerInformationWaitHours(), 3600L));
        int changed = db.update("""
                UPDATE conversations SET status='SNOOZED', wait_reason='고객 식별 정보 대기', snooze_reminded_at=NULL,
                    snooze_until=?, next_actor='CUSTOMER', next_response_due_at=NULL,
                    version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE organization_id=? AND id=? AND version=? AND status='IN_PROGRESS'
                """, Timestamp.from(snoozeUntil), organizationId, context.conversation().id(), context.conversation().version());
        if (changed != 1) throw conflict("CASE_CONCURRENTLY_CHANGED", "Case가 다른 작업으로 변경됐습니다.");
        addStatusHistory(organizationId, context.conversation().id(), context.conversation().status(),
                ConversationStatus.SNOOZED, "AI 추가 질문 후 고객 정보 대기");
        updateDecision(runId, "R2_INSUFFICIENT", "CLARIFY", "MISSING_CONTEXT",
                true, messageId, null, null);
        events.record(organizationId, context.conversation().id(), "AI_CLARIFICATION_SENT",
                system(organizationId), "고객이 제공할 수 있는 식별 정보 부족",
                Map.of("analysisRunId", runId, "messageId", messageId));
        return new Decision(runId, providerRunId, "R2_INSUFFICIENT", "CLARIFY", "MISSING_CONTEXT",
                true, messageId, null, null, null);
    }

    private Decision approval(long organizationId, Context context, long runId,
                              String providerRunId, Analysis analysis) {
        if (!orderContextExists(organizationId, context)) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "MISSING_CONTEXT");
        }
        if (!policyEvidenceValid(organizationId, analysis.evidence())) {
            return handoff(organizationId, context, runId, providerRunId,
                    "R2_INSUFFICIENT", "HANDOFF", "NO_POLICY_EVIDENCE");
        }

        Long taskId = null;
        Long approvalId = null;
        String requiredAuthority = null;
        if ("FULL_ORDER_CANCELLATION".equals(context.requestedOperation())
                && "ORDER_CANCELLATION".equals(analysis.intent())
                && "REQUEST_CANCELLATION_APPROVAL".equals(analysis.recommendedAction())) {
            Evidence evidence = analysis.evidence().get(0);
            String key = blank(context.idempotencyKey())
                    ? shorten("ax-cancel-" + providerRunId, 120) : context.idempotencyKey();
            CancellationService.View view = cancellations.requestBySystem(
                    organizationId, context.conversation().id(), context.orderId(),
                    evidence.policyVersionId(), key, "AX 고위험 주문 취소 승인 요청", context.triggerMessageId());
            taskId = view.taskId();
            approvalId = view.approvalId();
            requiredAuthority = view.requiredAuthority();
        }
        updateDecision(runId, "R3_APPROVAL", "APPROVAL", null, false, null, taskId, approvalId);
        // ADR-038: 표준 거래는 담당 상담사가 실행 확인한다. 담당자가 없거나 예외 승인이면 팀장 차례다.
        String nextActor = "AGENT".equals(requiredAuthority) && context.conversation().assignedUserId() != null
                ? "AGENT" : "TEAM_LEAD";
        db.update("UPDATE conversations SET next_actor=? WHERE organization_id=? AND id=?",
                nextActor, organizationId, context.conversation().id());
        events.record(organizationId, context.conversation().id(), "AX_ROUTE_DECIDED",
                system(organizationId), "고위험 업무는 사람 승인 필요",
                nullablePayload(runId, "R3_APPROVAL", null, taskId, approvalId));
        return new Decision(runId, providerRunId, "R3_APPROVAL", "APPROVAL", null,
                false, null, taskId, approvalId, requiredAuthority);
    }

    private Decision handoff(long organizationId, Context context, long runId, String providerRunId,
                             String route, String disposition, String reasonCode) {
        requireNotClosed(context.conversation());
        db.update("""
                UPDATE conversations SET automation_mode='HUMAN_ONLY', auto_reply_blocked=TRUE,
                    handoff_reason=?, next_actor=CASE WHEN assigned_user_id IS NULL THEN 'TEAM_LEAD' ELSE 'AGENT' END,
                    next_response_due_at=?, version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE organization_id=? AND id=?
                """, reasonCode, Timestamp.from(businessTime.firstHumanResponseDueAt(organizationId, Instant.now())),
                organizationId, context.conversation().id());
        long messageId = db.queryForObject("""
                INSERT INTO messages(organization_id,conversation_id,sender_type,sender_id,generated_by,is_internal,body)
                VALUES(?,?,'SYSTEM',NULL,'HUMAN',TRUE,?) RETURNING id
                """, Long.class, organizationId, context.conversation().id(), handoffNote(runId, reasonCode));
        updateDecision(runId, route, disposition, reasonCode, false, messageId, null, null);
        events.record(organizationId, context.conversation().id(), "CONVERSATION_ESCALATED",
                "conversation.escalated", system(organizationId), reasonCode,
                Map.of("analysisRunId", runId, "reasonCode", reasonCode));
        return new Decision(runId, providerRunId, route, disposition, reasonCode,
                false, messageId, null, null, null);
    }

    private long addAiMessage(long organizationId, long conversationId, long runId, String purpose,
                              String body, List<Evidence> evidence) {
        long messageId = db.queryForObject("""
                INSERT INTO messages(
                    organization_id,conversation_id,sender_type,sender_id,generated_by,is_internal,
                    automation_purpose,analysis_run_id,body
                ) VALUES(?,?,'AGENT',NULL,'AI',FALSE,?,?,?) RETURNING id
                """, Long.class, organizationId, conversationId, purpose, runId, body.strip());
        for (Evidence item : evidence) {
            if (db.queryForObject("SELECT count(*) FROM ax_analysis_evidence WHERE analysis_run_id=? AND policy_version_id=? AND source_ref=?",
                    Integer.class, runId, item.policyVersionId(), item.sourceRef()) == 1) {
                db.update("""
                        INSERT INTO message_policy_evidence(message_id,policy_version_id,organization_id,source_ref)
                        VALUES(?,?,?,?)
                        """, messageId, item.policyVersionId(), organizationId, item.sourceRef());
            }
        }
        return messageId;
    }

    private void transitionToResolved(long organizationId, Conversation conversation, String reason) {
        if (conversation.status() != ConversationStatus.IN_PROGRESS && conversation.status() != ConversationStatus.SNOOZED) {
            throw conflict("CASE_NOT_ACTIVE", "진행 중인 Case만 자동 답변할 수 있습니다.");
        }
        int changed = db.update("""
                UPDATE conversations SET status='RESOLVED', wait_reason=NULL, snooze_until=NULL,
                    resolution_outcome=NULL, handoff_reason=NULL, next_actor='CUSTOMER',
                    next_response_due_at=NULL, version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE organization_id=? AND id=? AND version=?
                """, organizationId, conversation.id(), conversation.version());
        if (changed != 1) throw conflict("CASE_CONCURRENTLY_CHANGED", "Case가 다른 작업으로 변경됐습니다.");
        addStatusHistory(organizationId, conversation.id(), conversation.status(), ConversationStatus.RESOLVED, reason);
        events.record(organizationId, conversation.id(), "CASE_STATUS_CHANGED", system(organizationId), reason,
                Map.of("from", conversation.status().name(), "to", ConversationStatus.RESOLVED.name(),
                        "autoReplyBlocked", false));
    }

    private String automationOverrideReason(Conversation conversation) {
        if ("HUMAN_REQUESTED".equals(conversation.automationMode())
                || "HUMAN_ONLY".equals(conversation.automationMode())) return "HUMAN_REQUESTED";
        if ("AI_BLOCKED".equals(conversation.automationMode()) || conversation.autoReplyBlocked()) {
            return "AUTO_REPLY_LIMIT_REACHED";
        }
        Boolean excluded = db.queryForObject(CustomerCaution.AUTOMATION_EXCLUDED_SQL,
                Boolean.class, conversation.organizationId(), conversation.customerId());
        return Boolean.TRUE.equals(excluded) ? "AUTOMATION_EXCLUDED_CUSTOMER" : null;
    }

    private boolean humanRequested(String message) {
        if (message == null || PAST_HUMAN_REFERENCE.matcher(message).find()) return false;
        return HUMAN_NOUN.matcher(message).find() && HUMAN_REQUEST.matcher(message).find();
    }

    private boolean legalReviewRequired(String message) {
        return message != null && LEGAL_BODY.matcher(message).find() && LEGAL_ACTION.matcher(message).find();
    }

    private boolean unrecoverableSentiment(long organizationId, Context context, Analysis analysis) {
        if (!"NEGATIVE".equals(analysis.sentiment())) return false;
        boolean severeSignal = analysis.sentimentSignals().contains("PROFANITY")
                || analysis.sentimentSignals().contains("THREAT");
        if (severeSignal && ABUSE_OR_THREAT.matcher(context.latestCustomerMessage()).find()) return true;
        return assistPurposeCount(organizationId, context.conversation().id(), "RECOVERY") > 0;
    }

    private boolean repeatWithoutProgress(long organizationId, Context context, String intent, int limit) {
        Integer count = db.queryForObject("""
                SELECT count(DISTINCT trigger_message_id) FROM ax_analysis_runs
                WHERE organization_id=? AND conversation_id=? AND intent=?
                  AND order_id IS NOT DISTINCT FROM ? AND trigger_message_id IS NOT NULL
                """, Integer.class, organizationId, context.conversation().id(), intent, context.orderId());
        return count != null && count >= limit;
    }

    private int postAutoReplyMessages(long organizationId, long conversationId) {
        Integer count = db.queryForObject("""
                SELECT count(*) FROM messages
                WHERE organization_id=? AND conversation_id=? AND sender_type='CUSTOMER' AND deleted_at IS NULL
                  AND id > COALESCE((SELECT max(id) FROM messages WHERE organization_id=? AND conversation_id=?
                    AND generated_by='AI' AND automation_purpose IN ('AUTO_ANSWER','RECOVERY')), 9223372036854775807)
                """, Integer.class, organizationId, conversationId, organizationId, conversationId);
        return count == null ? 0 : count;
    }

    private int autoReplyCount(long organizationId, long conversationId) {
        return messagePurposeCount(organizationId, conversationId, "automation_purpose='AUTO_ANSWER'");
    }

    private int assistReplyCount(long organizationId, long conversationId) {
        return messagePurposeCount(organizationId, conversationId,
                "automation_purpose IN ('CLARIFICATION','RECOVERY')");
    }

    private int assistPurposeCount(long organizationId, long conversationId, String purpose) {
        Integer count = db.queryForObject("""
                SELECT count(*) FROM messages WHERE organization_id=? AND conversation_id=?
                AND generated_by='AI' AND automation_purpose=? AND deleted_at IS NULL
                """, Integer.class, organizationId, conversationId, purpose);
        return count == null ? 0 : count;
    }

    private int messagePurposeCount(long organizationId, long conversationId, String condition) {
        Integer count = db.queryForObject("SELECT count(*) FROM messages WHERE organization_id=? AND conversation_id=? " +
                        "AND generated_by='AI' AND deleted_at IS NULL AND " + condition,
                Integer.class, organizationId, conversationId);
        return count == null ? 0 : count;
    }

    private boolean isAllowedIntent(long organizationId, String intent) {
        Integer count = db.queryForObject("""
                SELECT count(*) FROM organization_auto_reply_intents WHERE organization_id=? AND intent=?
                """, Integer.class, organizationId, intent);
        return count != null && count == 1;
    }

    private boolean actionMatchesIntent(Analysis analysis) {
        return ("SHIPPING_STATUS".equals(analysis.intent())
                && "ANSWER_WITH_ORDER_STATUS".equals(analysis.recommendedAction()))
                || ("POLICY_QUESTION".equals(analysis.intent())
                && "ANSWER_WITH_POLICY".equals(analysis.recommendedAction()));
    }

    private boolean actionMatchesCsRoute(CsRouteMap.Resolution csRoute, Analysis analysis) {
        // GUIDE_ONLY는 정책 문구 안내만 허용한다. 주문 상태 답변은 AUTO_ANSWER 유형에서만 나간다.
        return csRoute.route() != CsRouteMap.Route.GUIDE_ONLY
                || "ANSWER_WITH_POLICY".equals(analysis.recommendedAction());
    }

    private String handoffNote(long runId, String reasonCode) {
        String summary = db.queryForObject("SELECT summary FROM ax_analysis_runs WHERE id=?", String.class, runId);
        return blank(summary) ? "사람 응답 필요: " + reasonCode : "사람 응답 필요: " + reasonCode + "\nAI 요약: " + summary;
    }

    private String failureStage(String supplied, String reasonCode) {
        if ("PROVIDER_FAILURE".equals(reasonCode)) return "PROVIDER";
        if (supplied != null && FAILURE_STAGES.contains(supplied) && !"PROVIDER".equals(supplied)) return supplied;
        return "CALL_CONTRACT"; // 알 수 없는 오류 본문은 내용 오류로 추측하지 않는다
    }

    private void recordFailureStage(long runId, String stage) {
        db.update("UPDATE ax_analysis_runs SET failure_stage=? WHERE id=?", stage, runId);
    }

    private String csTypeOrUnknown(Analysis analysis) {
        if (blank(analysis.csType())) return CsRouteMap.UNKNOWN;
        return analysis.csType().length() > 20 ? null : analysis.csType(); // 형식 오류는 R4로 가고 원장에는 남기지 않는다
    }

    private void raisePriority(long organizationId, long conversationId, String reason) {
        db.update("""
                UPDATE conversations SET priority='HIGH', priority_source='CS_TYPE', priority_reason=?
                WHERE organization_id=? AND id=?
                """, shorten("CS 유형 " + reason, 300), organizationId, conversationId);
    }

    private boolean orderContextExists(long organizationId, Context context) {
        if (context.orderId() == null) return false;
        Integer count = db.queryForObject("""
                SELECT count(*) FROM orders o JOIN fulfillments f
                  ON f.organization_id=o.organization_id AND f.order_id=o.id
                WHERE o.organization_id=? AND o.id=? AND o.customer_id=?
                """, Integer.class, organizationId, context.orderId(), context.conversation().customerId());
        return count != null && count == 1;
    }

    private boolean policyEvidenceValid(long organizationId, List<Evidence> evidenceList) {
        if (evidenceList == null || evidenceList.isEmpty()) return false;
        for (Evidence evidence : evidenceList) {
            Integer version = parseVersion(evidence.version());
            if (version == null) return false;
            Integer count = db.queryForObject("""
                    SELECT count(*) FROM policy_versions p
                    JOIN policy_index_entries i ON i.organization_id=p.organization_id AND i.policy_version_id=p.id
                    WHERE p.organization_id=? AND p.policy_id=? AND p.id=? AND p.version=?
                      AND p.status='APPROVED' AND p.effective_from<=CURRENT_TIMESTAMP
                      AND (p.effective_until IS NULL OR p.effective_until>CURRENT_TIMESTAMP)
                      AND i.index_version=? AND i.status='ACTIVE'
                    """, Integer.class, organizationId, evidence.policyId(), evidence.policyVersionId(), version,
                    evidence.indexVersion());
            if (count == null || count != 1) return false;
        }
        return true;
    }

    /** R1-4: 이 CS 유형에 연결된 정책을 하나 이상 인용해야 자동으로 보낸다 (설계서 7절). */
    private boolean evidenceCoversCsType(long organizationId, List<Evidence> evidenceList, String csType) {
        for (Evidence evidence : evidenceList) {
            Integer count = db.queryForObject("""
                    SELECT count(*) FROM policy_cs_types WHERE organization_id=? AND policy_id=? AND cs_type=?
                    """, Integer.class, organizationId, evidence.policyId(), csType);
            if (count != null && count > 0) return true;
        }
        return false;
    }

    private void updateDecision(long runId, String route, String disposition, String reasonCode,
                                boolean autoSent, Long messageId, Long taskId, Long approvalId) {
        db.update("""
                UPDATE ax_analysis_runs SET route=?,disposition=?,reason_code=?,auto_sent=?,message_id=?,
                    task_id=?,approval_id=?,decided_at=CURRENT_TIMESTAMP WHERE id=?
                """, route, disposition, reasonCode, autoSent, messageId, taskId, approvalId, runId);
    }

    private Decision existingDecision(long organizationId, String providerRunId) {
        List<Map<String, Object>> found = db.queryForList("""
                SELECT * FROM ax_analysis_runs WHERE organization_id=? AND provider_run_id=? AND route IS NOT NULL
                """, organizationId, providerRunId);
        if (found.isEmpty()) return null;
        Map<String, Object> row = found.get(0);
        return new Decision(number(row, "id"), providerRunId, String.valueOf(row.get("route")),
                String.valueOf(row.get("disposition")), (String) row.get("reason_code"),
                Boolean.TRUE.equals(row.get("auto_sent")), nullableNumber(row, "message_id"),
                nullableNumber(row, "task_id"), nullableNumber(row, "approval_id"),
                requiredAuthority(nullableNumber(row, "approval_id")));
    }

    private String requiredAuthority(Long approvalId) {
        if (approvalId == null) return null;
        List<String> found = db.queryForList("SELECT required_authority FROM approvals WHERE id=?", String.class, approvalId);
        return found.isEmpty() ? null : found.get(0);
    }

    private void addStatusHistory(long organizationId, long conversationId, ConversationStatus from,
                                  ConversationStatus to, String reason) {
        db.update("""
                INSERT INTO conversation_status_history(
                    organization_id,conversation_id,from_status,to_status,reason,actor_type,actor_id
                ) VALUES(?,?,?,?,?,'SYSTEM',NULL)
                """, organizationId, conversationId, from.name(), to.name(), reason);
    }

    private Conversation lockConversation(long organizationId, long conversationId) {
        try {
            return conversations.findForUpdate(organizationId, conversationId);
        } catch (java.util.NoSuchElementException exception) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CASE_NOT_FOUND", "Case를 찾을 수 없습니다.");
        }
    }

    private void requireActive(Conversation conversation) {
        if (conversation.status() != ConversationStatus.IN_PROGRESS && conversation.status() != ConversationStatus.SNOOZED) {
            throw conflict("CASE_NOT_ACTIVE", "진행 중인 Case만 자동 처리할 수 있습니다.");
        }
    }

    private void requireNotClosed(Conversation conversation) {
        if (conversation.status() == ConversationStatus.CLOSED) {
            throw conflict("CLOSED_CASE_IMMUTABLE", "종료된 Case는 변경할 수 없습니다.");
        }
    }

    private Map<String, Object> nullablePayload(long runId, String route, String reason,
                                                Long taskId, Long approvalId) {
        java.util.HashMap<String, Object> payload = new java.util.HashMap<>();
        payload.put("analysisRunId", runId);
        payload.put("route", route);
        if (reason != null) payload.put("reasonCode", reason);
        if (taskId != null) payload.put("taskId", taskId);
        if (approvalId != null) payload.put("approvalId", approvalId);
        return payload;
    }

    private Integer parseVersion(String value) {
        if (blank(value)) return null;
        try {
            return Integer.valueOf(value.startsWith("v") || value.startsWith("V") ? value.substring(1) : value);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private Long nullableLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.canConvertToLong() ? null : value.longValue();
    }

    private String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.isTextual() ? null : value.textValue();
    }

    private String raw(JsonNode request) {
        try {
            return json.writeValueAsString(request);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("AX 요청을 기록할 수 없습니다.", exception);
        }
    }

    private String generatedRunId() {
        return "java-" + UUID.randomUUID();
    }

    private String shorten(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private Long nullableNumber(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : ((Number) value).longValue();
    }

    private Actor system(long organizationId) {
        return new Actor(organizationId, null, Actor.ActorType.SYSTEM, Actor.Role.SYSTEM);
    }

    private ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    private ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }
}
