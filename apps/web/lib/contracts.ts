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
  value?: { latestSnapshot: unknown; segments: string[]; vipCriteriaMet: boolean };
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
