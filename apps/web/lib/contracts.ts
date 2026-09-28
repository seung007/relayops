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
