export type CaseStatus = "IN_PROGRESS" | "SNOOZED" | "RESOLVED" | "CLOSED";
export type QueueKey =
  | "ALL"
  | "UNREAD"
  | "AI_PROCESSING"
  | "HUMAN_RESPONSE_REQUIRED"
  | "EXECUTION_CONFIRMATION"
  | "EXCEPTION_APPROVAL"
  | "EXECUTION_FAILED"
  | "RESOLUTION_CONFIRMATION"
  | "CLOSED";
export type InquiryType = "SHIPPING" | "POLICY" | "CANCELLATION" | "UNCLASSIFIED";

export type Conversation = {
  id: number;
  organizationId: number;
  customerId: number;
  relatedConversationId?: number;
  assignedUserId?: number;
  subject: string;
  status: CaseStatus;
  priority: string;
  automationMode: string;
  autoReplyBlocked: boolean;
  handoffReason?: string;
  waitReason?: string;
  snoozeUntil?: string;
  nextActor: string;
  nextResponseDueAt?: string;
  resolutionOutcome?: string;
  createdAt: string;
  updatedAt: string;
};

export type Message = {
  id: number;
  senderType: "CUSTOMER" | "AGENT" | "SYSTEM";
  senderId?: number;
  generatedBy: "AI" | "HUMAN";
  internal: boolean;
  automationPurpose?: string;
  body: string;
  editedAt?: string;
  deletedAt?: string;
  createdAt: string;
};

export type Summary = {
  id: number;
  customerId: number;
  customerName: string;
  subject: string;
  status: CaseStatus;
  priority: string;
  assignedUserId?: number;
  assigneeName?: string;
  nextActor: string;
  nextResponseDueAt?: string;
  responseOverdue: boolean;
  handoffReason?: string;
  intent?: string;
  unread: boolean;
  responseRequired: boolean;
  aiProcessing: boolean;
  approvalPending: boolean;
  approvalAuthority?: "AGENT" | "MANAGER";
  refundDueOn?: string;
  refundOverdue: boolean;
  executionFailed: boolean;
  updatedAt: string;
};

export type Member = { id: number; display_name: string; role: string; available_for_assignment: boolean };
// 역할 라벨 표 (CONTRACTS 10.4, 설계 v6 D3). 권한 검사는 Java가 한다
export const roleLabel: Record<string, string> = {
  ADMIN: "운영 관리자", MANAGER: "팀장", AGENT: "상담사", CX_MANAGER: "CS/CX 관리자", PLANNER: "기획자",
};
// 고객 의견 원천 유형(CONTRACTS VocSourceType). 2-1은 종료 상담만 있었고, 2-2부터 수집 원천 4종이 섞인다.
export const sourceTypeLabel: Record<string, string> = {
  SUPPORT_REQUEST: "상담 고객 글", PRODUCT_REVIEW: "상품 후기", CANCELLATION_REASON: "취소 사유", RETURN_REASON: "반품 사유",
};
// 작업자 표시 이름. 시연 계정처럼 이름이 직책과 같으면 직책만 보여 "팀장 · 팀장"으로 겹치지 않게 한다.
export function memberLabel(displayName: string, role: string): string {
  const label = roleLabel[role] ?? role;
  return displayName === label ? label : `${displayName} · ${label}`;
}
export type ConsoleBootstrap = {
  currentUser: Member;
  members: Member[];
  conversations: Summary[];
  queueCounts: Record<QueueKey, number>;
  role: string;
};
export type Cancellation = {
  taskId: number;
  approvalId: number;
  requiredAuthority: "AGENT" | "MANAGER";
  taskStatus: string;
  approvalStatus: string;
  attempts: number;
  errorCode?: string;
  expiresAt: string;
  rejectionReasonCode?: RejectionReasonCode;
  withdrawalDeclaredOn?: string;
  refundDueOn?: string;
  refundOverdue: boolean;
};
// ADR-049: 출고 전 전체 취소의 거절은 법정 문서 기준 사유로만 한다
export type RejectionReasonCode = "ALREADY_SHIPPED" | "ORDER_NOT_MATCHED" | "DUPLICATE_REQUEST" | "EXCLUSION_APPLIES";
export type Commerce = {
  orders: Array<Record<string, unknown>>;
  cancellations: Cancellation[];
  policies: Array<Record<string, unknown>>;
};
// 상담 보조(ADR-047). 콘솔 상세에만 오고 고객 API에는 없다.
export type AssistEvidence = {
  policyId: number; policyCode?: string; title: string; policyVersionId: number; version: number;
  sourceRef: string; excerpt: string; currentlyValid: boolean;
};
export type AssistOrderFacts = {
  orderId: number; orderNumber: string; orderStatus: string; amount: number; paymentStatus?: string;
  fulfillmentStatus?: string; expectedShipDate?: string; carrier?: string; trackingNumber?: string; shippedAt?: string;
};
export type AssistStateChange = { target: "ORDER" | "PAYMENT" | "FULFILLMENT"; from?: string; to: string };
export type AssistPendingTransaction = {
  operation: "FULL_ORDER_CANCELLATION"; approvalId: number; orderNumber: string; amount: number;
  requiredAuthority: "AGENT" | "MANAGER"; approvalStatus: string; taskStatus: string; expiresAt: string;
  changes: AssistStateChange[];
};
export type AssistReferenceKnowledge = {
  id: string; name: string; csTypes: string[]; evidence: string; standard: string; nextSteps: string;
};
export type AgentAssist = {
  analysisRunId: number;
  analyzedAt?: string;
  route: "R2_INSUFFICIENT" | "R3_APPROVAL" | "R4_FAILURE";
  disposition: "HANDOFF" | "APPROVAL" | "FAILURE";
  reasonCode?: string;
  failureStage?: string;
  csType?: string;
  csTypeName?: string;
  evidence: AssistEvidence[];
  orderFacts?: AssistOrderFacts;
  pendingTransactions: AssistPendingTransaction[];
  uncertainties: Array<{ code: string; detail: string }>;
  summary?: string;
  recommendedAction?: string;
  referenceKnowledge: AssistReferenceKnowledge[];
  draftResponse?: string;
  draftUnavailableReason?: string;
};
export type ConversationDetail = { conversation: Conversation; messages: Message[]; commerce?: Commerce; agentAssist?: AgentAssist };

// 고객 API는 공개 필드만 준다 (DOMAIN 5-1). 이관 사유·자동화 모드·담당자·상담사 신원이 없다.
export type CustomerConversation = {
  id: number; relatedConversationId?: number; subject: string; status: CaseStatus;
  resolutionOutcome?: string; createdAt: string; updatedAt: string;
};
export type CustomerMessage = {
  id: number; senderType: "CUSTOMER" | "AGENT"; generatedBy: "AI" | "HUMAN"; body: string;
  editedAt?: string; deletedAt?: string; createdAt: string;
};
export type CustomerDetail = { conversation: CustomerConversation; messages: CustomerMessage[] };
export type CustomerBootstrap = {
  customer: Record<string, unknown>;
  conversations: Array<Record<string, unknown>>;
};

// MVP 2 첫 조각 고객 의견 (CONTRACTS 9.1). 원문 구간은 유니코드 코드 포인트 기준 [spanStart, spanEnd)
export type VocPolarity = "POSITIVE" | "NEGATIVE" | "NEUTRAL";
export type VocLabels = { subjectType: string; attribute: string; polarity: VocPolarity };
export type VocCorrection = {
  id: number; type: "RELABEL" | "DISMISS" | "REGRADE"; previous: VocLabels; next?: VocLabels;
  reason: string; actorId: number; createdAt: string;
};
export type VocObservation = {
  id: number; sourceId: number; conversationId?: number; messageId?: number; sourceType: string;
  origin: "AI" | "HUMAN"; spanStart: number; spanEnd: number; quote: string;
  current: VocLabels; original: VocLabels; dismissed: boolean; corrected: boolean;
  confidence?: number; reason?: string; occurredAt: string; createdAt: string; corrections?: VocCorrection[];
  // 단계 2 파생 축(10.6). 사전 일치 표현은 심각도 하한의 근거
  journeyStage?: string; severity?: string; dictionaryMatches?: string[]; aiSeverity?: string; productId?: number;
  contactReason?: { kind: string; code: string } | null;
};
export type VocObservationPage = { items: VocObservation[]; total: number; page: number; size: number };
export type VocRun = {
  id: number; status: "SUCCEEDED" | "PARTIAL" | "FAILED"; provider?: string; model?: string; promptVersion?: string;
  taxonomyVersion: string; proposedCount: number; savedCount: number;
  rejectedItems: Array<{ index: number; reason: string; proposal: Record<string, unknown> }>;
  failureCode?: string; latencyMs?: number; createdAt: string;
};
export type VocSource = {
  id: number; sourceType: string; sourceRecordId: string; originalText: string;
  messageSegments: Array<{ messageId: number; start: number; end: number }>;
  occurredAt: string; collectedAt: string; conversationId?: number; customerId?: number; orderId?: number;
  observations: VocObservation[]; runs: VocRun[];
};
export type VocTaxonomyView = {
  version: string;
  subjects: Array<{ code: string; name: string; attributes: Array<{ code: string; name: string }> }>;
  polarities: Array<{ code: VocPolarity; name: string }>;
};
export type VocFilter = { subjectType?: string; polarity?: VocPolarity; origin?: "AI" | "HUMAN"; includeDismissed: boolean };

// MVP 2~3 단계 1·2 (CONTRACTS 10.8.1·10.8.3·10.7)
export type Page<T> = { items: T[]; total: number; page: number; size: number };
export type LastRun = { id: number; status: "SUCCEEDED" | "FAILED"; asOf?: string; cutoff?: string; finishedAt?: string; failureReason?: string } | null;
export type ResultState = { state: "HAS_RESULT" | "EMPTY" | "NONE"; runId?: number; asOf?: string };
export type CustomerSearchItem = {
  customerId: number; maskedName: string; lastOrderedAt?: string; redirectedFrom?: number;
  sourceRefs: Array<{ sourceSystem: string; sourceCustomerId: string; recordKind: string }>;
};
export type SourceRecord = {
  recordId: number; sourceSystem: string; sourceCustomerId: string; recordKind: string;
  linkRule: string; linkStatus: "LINKED" | "REVIEW_REQUIRED"; linkEvidence?: string;
};
export type SummaryLine = { text: string; citations: string[] };
export type CustomerSummary = Record<"situation" | "needs" | "problems" | "actions" | "outcomes", SummaryLine[]>;
export type CustomerProfile = {
  customer: { id: number; maskedName?: string; maskedEmail?: string; maskedPhone?: string };
  redirectedFrom: number | null;
  sourceRecords: SourceRecord[];
  orders: Array<{ orderId: number; orderedAt: string; status: string; items: Array<{ productName: string; quantity: number }>; canceledAt?: string; return?: { requestedAt: string; reasonCode?: string; refundedAt?: string } | null }>;
  cases: Array<{ caseId: number | null; sourceId?: number; openedAt?: string; closedAt?: string; csType?: string; resolution?: string; origin: "RELAYOPS" | "IMPORTED" }>;
  vocSources: { count: number; byType: Record<string, number> };
  value?: { latestSnapshot: { runId: number; asOf: string; revenue: number; cost: number; contribution: number; contribution12m: number; completedOrders: number; rfm: Array<number | null> } | null; segments: string[]; vipCriteriaMet: boolean };
  issues: Array<{ issueId: number; title: string; status: string }>;
  summary: { lastRun: LastRun; result: ResultState; inputChanged?: boolean };
  syntheticData: boolean;
};
export type SummaryView = { customerId: number; lastRun: LastRun; result: ResultState; summary: CustomerSummary | null; inputChanged: boolean; inputCount: number; syntheticData: boolean };
export type ReviewRecord = {
  recordId: number; sourceSystem: string; sourceCustomerId: string; recordKind: string;
  maskedName?: string; maskedEmail?: string; maskedPhone?: string; candidateCustomerIds: number[]; conflictReasons: string[];
};
export type ReviewGroup = { reviewGroupId: number; createdAt: string; status: "PENDING" | "DECIDED"; records: ReviewRecord[] };
export type ReviewPage = Page<ReviewGroup> & { inputCount: number; lastRun: LastRun };
export type IngestionRun = {
  runId: number; sourceSystem: string; batchKey: string; receivedAt: string; requestedBy: number; status: string;
  created: Record<string, number>; duplicates: Record<string, number>; rejectedCount?: number;
  identity: { matched: number; newProfiles: number; reviewRequired: number };
};
export type SafetyFlag = { id: number; sourceId: number; sourceType: string; expression: string; spanStart: number; spanEnd: number; context: string; createdAt: string };
export type MemberView = { id: number; displayName: string; role: string; availableForAssignment: boolean };

// MVP 2~3 단계 3~5b (CONTRACTS 10.2 "단계 3~5b 응답 형식")
export type IssueView = {
  issueId: number; title: string; status: "CANDIDATE" | "CONFIRMED" | "REJECTED" | "CLOSED";
  subjectType: string; attribute: string; productId: number | null; rules: string[];
  sourceCount: number; customerCount: number; sourceBreakdown: Record<string, number>;
  validEvidenceCount: number; hasNoEvidence: boolean; maxSeverity: string | null;
  lastHit?: { runId: number; asOf: string; sourceCount: number; customerCount: number };
  resolution?: IssueResolution;
};
export type IssueResolution = {
  relayopsCases: number; confirmedResolved: number; resolvedRate: number | null;
  closedCases: number; recontacts: number; recontactRate: number | null; note: string;
};
export type IssuePage = Page<IssueView> & { lastRun: LastRun; inputCount: number; canDecide: boolean };
export type DetectionResult = {
  asOf: string; preview: boolean; previewReason?: string; runId: number | null;
  items: Array<{ subjectType: string; attribute: string; productId: number | null; rules: string[]; sourceCount: number; customerCount: number; issueId?: number; created?: boolean }>;
};
export type IssueEvidence = { observationId: number; sourceId: number; sourceType: string; quote: string; masked: boolean; occurredAt: string; severity: string | null; valid: boolean };
export type GroupSummary = { count: number; valueRunId: number | null; segmentShares: Record<string, number>; observedValueSum: number | null; observedValueMedian: number | null };
export type ImpactView = {
  impactAnalysisId: number; issueId: number; asOf: string; drivers: string[]; expectedEffect: string; verificationMetricCode: string;
  businessImpact: "HYPOTHESIS";
  comparison: { complainants: GroupSummary; exposed: GroupSummary; window: { from: string; to: string } | null; fixedNote: string };
};
export type ProposalContent = {
  problem: string; scope: string; rootCauseHypothesis: string; proposedAction: string; ltvDrivers: string[];
  businessImpactHypothesis: string; metricCode: string; evidenceIds?: number[];
};
export type ProposalRevision = ProposalContent & { revisionId: number; number: number; origin: "HUMAN" | "AI"; impactAnalysisId: number | null; createdAt: string };
export type ProposalView = {
  proposalId: number; issueId: number; status: "DRAFT" | "APPROVED" | "REJECTED"; supersedesProposalId: number | null;
  approvalRequested: boolean; approvalRequestedBy?: string | null; revisionId: number; revisionCount: number; problem: string; ltvDrivers: string[];
  businessImpactHypothesis: string; metricCode: string; impactAnalysisId: number | null; actionId: number | null;
  revisions?: ProposalRevision[]; decidedAt?: string | null; decisionReason?: string | null;
};
export type ActionView = {
  actionId: number; proposalId: number; status: string; ownerId: number; primaryTarget: string; secondaryTargets: string[];
  metricCode: string; periodDays: number; measureFrom: string; problem?: string; issueTitle?: string;
  evidenceCorrectedAfterApproval?: { count: number; latestAt: string };
  policyReviewNeeded?: boolean; supportAnalysisEvaluationTarget?: boolean; hasOutcome?: boolean;
};
export type ReportView = {
  title: string; proposalId: number; revisionNumber: number; approvedAt: string; approvedBy: string;
  recipients: Array<{ target: string; role: "PRIMARY" | "SECONDARY"; recipient: { department?: string; owner?: string } }>;
  syntheticData: boolean;
  decision: { owner: string; measureFrom: string; periodDays: number; primaryTarget: string; secondaryTargets: string[] };
  observed: { sourceCount: number; from: string | null; to: string | null };
  excerpts: Array<{ observationId: number; sourceType: string; quote: string; masked: boolean; correctedAfterApproval: boolean }>;
  impactAnalysis: { id: number; asOf: string; newerExists: boolean } | null;
  comparison: Partial<ImpactView["comparison"]> & { fixedNote: string };
  hypothesis: string; proposedAction: string; businessImpactHypothesis: string; ltvDrivers: string[];
  evidence: EvidenceItem[];
  metric: { code: string; baseline: { from: string; to: string }; measurement: { from: string; to: string }; maturationDays: number };
};
export type InboxItem = { deliveryId: number; proposalId: number; revisionId: number; format: string; deliveredAt: string; problem: string };
export type ValueLatest = { lastRun: { runId: number; asOf: string; createdAt: string } | null; result: { state: "NONE" | "HAS_RESULT"; customerCount?: number; costMissingOrders?: number; valueVersion?: string; segmentVersion?: string; segments?: Record<string, number> } };
export type ValueSnapshot = { customerId: number; revenue: number; cost: number; contribution: number; contribution12m: number; completedOrders: number; costMissingOrders: number; rfm: Record<string, string>; segments: string[] };
export type FourCell = { text: string; status: "UNVERIFIED" | "VERIFIED" };
export type EvidenceItem = {
  evidenceId: number; type: string; title: string; url: string | null; collectedAt: string | null; publishedAt: string | null; publishedAtUnknown: boolean;
  claim: string; applicability: string | null; similarities: FourCell | null; differences: FourCell | null; sideEffects: FourCell | null; limitations: FourCell | null;
  internalConversationId?: number | null; internalMetricCode?: string | null; policyVersionId?: number | null;
};
export type EvaluationObservation = { quote: string; subjectType: string; attribute: string; polarity: string };
export type EvaluationCandidate = {
  candidateId: number; sourceId: number; reason: "CORRECTION" | "HUMAN_ADDITION" | "AI_EVALUATION_ACTION"; actionId: number | null; createdAt: string;
  maskedText: string; observations: EvaluationObservation[]; decision: { decision: string; reason: string | null } | null;
};
export type EvaluationSet = { label: string; itemCount: number; createdAt: string };
export const ltvDriverLabel: Record<string, string> = {
  RETENTION: "재구매 유지", PURCHASE_FREQUENCY: "구매 빈도", AOV: "객단가", CONTRIBUTION_MARGIN: "공헌이익률", SERVICE_COST: "상담 비용",
};
export const metricLabel: Record<string, string> = {
  ISSUE_SOURCES_PER_1000_ORDERS: "주문 1000건당 문제 원천 수", PRODUCT_RETURN_RATE: "상품 반품률", ISSUE_SUPPORT_CASE_RATE: "문제 관련 상담 비율",
};
export const targetLabel: Record<string, string> = {
  PRODUCT: "상품", LOGISTICS: "물류", SERVICE_PROCESS: "서비스 절차", SUPPORT_POLICY: "상담 정책", AI_EVALUATION: "AI 평가",
};
export const segmentLabel: Record<string, string> = { HIGH_VALUE: "고가치", AT_RISK: "이탈 위험", NEW: "신규", REGULAR: "일반" };
/** 의견 조각의 심각도·여정 단계 표시 이름(VocAxes). 모르는 코드는 코드 그대로 */
export const severityLabel: Record<string, string> = { NONE: "없음", LOW: "낮음", MEDIUM: "보통", HIGH: "높음", CRITICAL: "위급" };
export const journeyLabel: Record<string, string> = {
  DISCOVERY: "탐색", ORDER: "주문", PAYMENT: "결제", FULFILLMENT: "출고", DELIVERY: "배송", USE: "사용", RETURN: "반품", SUPPORT: "상담", UNKNOWN: "미상",
};
export type CommentView = { commentId: number; targetType: "ISSUE" | "PROPOSAL" | "ACTION"; body: string; author: string; authorRole: string; onBehalfOfTarget: string | null; createdAt: string };
export type Recalculation = { runId: number; asOf: string; cutoff: string; same: boolean; items: Array<{ subjectType: string; attribute: string; productId: number | null; rules: string[]; same: boolean }> };
export type OutcomeView = {
  outcomeId: number; actionId: number; asOf: string; metricCode: string; maturationDays: number;
  baseline: { from: string; to: string; numerator: number; denominator: number; value: number; unlinkedRatio: number | string };
  result: { from: string; to: string; numerator: number; denominator: number; value: number; unlinkedRatio: number | string };
  externalFactors: string; limitations: string; interpretation: string; fixedNote: string; syntheticData: boolean;
};
export type LineageView = {
  from: string; id: number; masked: boolean;
  outcomes: Array<{ outcomeId: number; actionId: number; asOf: string }>; actions: Array<{ actionId: number; proposalId: number; status: string }>;
  proposals: Array<{ proposalId: number; issueId: number; status: string }>; issues: Array<{ issueId: number; title: string; status: string }>;
  observations: Array<{ observationId: number; sourceId: number; issueId: number; quote: string }>;
  sources: Array<{ sourceId: number; sourceType: string; occurredAt: string; orderId: number | null; sourceRecordId: number | null }>;
  sourceRecords: Array<{ recordId: number; sourceSystem: string; sourceCustomerId: string }>; orders: Array<{ orderId: number; orderNumber: string }>;
};
export type DraftRun = { runId: number; status: "SUCCEEDED" | "FAILED"; failureReason: string | null; provider: string | null; promptVersion: string | null; proposalId: number | null; createdAt: string };
