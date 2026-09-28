export type CaseStatus = "IN_PROGRESS" | "SNOOZED" | "RESOLVED" | "CLOSED";
export type QueueKey =
  | "ALL"
  | "AI_PROCESSING"
  | "HUMAN_RESPONSE_REQUIRED"
  | "APPROVAL_PENDING"
  | "EXECUTION_FAILED"
  | "RESOLUTION_CONFIRMATION"
  | "CLOSED";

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
  handoffReason?: string;
  intent?: string;
  unread: boolean;
  responseRequired: boolean;
  aiProcessing: boolean;
  approvalPending: boolean;
  approvalAuthority?: "AGENT" | "MANAGER";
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
};
export type Commerce = {
  orders: Array<Record<string, unknown>>;
  cancellations: Cancellation[];
  policies: Array<Record<string, unknown>>;
};
export type ConversationDetail = { conversation: Conversation; messages: Message[]; commerce?: Commerce };
export type CustomerBootstrap = {
  customer: Record<string, unknown>;
  conversations: Array<Record<string, unknown>>;
};
