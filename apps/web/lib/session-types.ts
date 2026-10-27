// 세션 상담 목록 한 줄(서버 ConversationSummary). 화면에 필요한 칸만 적는다.
export type ConversationSummaryView = {
  id: number; customerId: number; customerName: string; subject: string; status: "IN_PROGRESS" | "SNOOZED" | "RESOLVED" | "CLOSED";
  assignedUserId: number | null; assigneeName: string | null; nextActor: string; nextResponseDueAt: string | null; responseOverdue: boolean;
  unread: boolean; responseRequired: boolean; approvalPending: boolean; executionFailed: boolean; createdAt: string; updatedAt: string;
};
