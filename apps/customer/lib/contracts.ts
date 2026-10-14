// 고객 API는 공개 필드만 준다 (DOMAIN 5-1, CONTRACTS 3.2). 이관 사유·자동화 모드·담당자·상담사 신원이 없다.
export type CaseStatus = "IN_PROGRESS" | "SNOOZED" | "RESOLVED" | "CLOSED";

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
