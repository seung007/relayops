import type { ConsoleBootstrap, ConversationDetail, CustomerBootstrap, CustomerDetail, InquiryType, QueueKey, RejectionReasonCode } from "./contracts";

// 데모 콘솔의 작업자. 역할별 결정(ADR-038)을 화면에서 시연하려고 바꿀 수 있게 한다. 권한 검사는 Java가 한다.
let consoleActorId = 1;
export function setConsoleActor(id: number) { consoleActorId = id; }
const consoleHeaders = () => ({ "Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": String(consoleActorId) });
const customerHeaders = { "Content-Type": "application/json", "X-Organization-Id": "1", "X-Customer-Id": "1" };

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`/backend${url}`, { cache: "no-store", ...init });
  if (!response.ok) {
    const error = await response.json().catch(() => ({ message: "요청을 처리하지 못했습니다." }));
    throw new Error(error.message ?? error.code ?? "요청을 처리하지 못했습니다.");
  }
  return response.json() as Promise<T>;
}

export const api = {
  consoleBootstrap: (queue: QueueKey, type?: InquiryType) =>
    request<ConsoleBootstrap>(`/console/bootstrap?queue=${queue}${type ? `&type=${type}` : ""}`, { headers: consoleHeaders() }),
  consoleDetail: (id: number) => request<ConversationDetail>(`/console/conversations/${id}`, { headers: consoleHeaders() }),
  assign: (id: number, assigneeId: number | null) => request<ConversationDetail>(`/console/conversations/${id}/assignee`, {
    method: "PATCH", headers: consoleHeaders(), body: JSON.stringify({ assigneeId, reason: "콘솔에서 담당자 배정" }),
  }),
  reply: (id: number, body: string, internal: boolean) => request<ConversationDetail>(`/console/conversations/${id}/messages`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ body, internal }),
  }),
  editMessage: (id: number, body: string) => request<ConversationDetail>(`/console/messages/${id}`, {
    method: "PATCH", headers: consoleHeaders(), body: JSON.stringify({ body }),
  }),
  deleteMessage: (id: number) => request<ConversationDetail>(`/console/messages/${id}`, { method: "DELETE", headers: consoleHeaders() }),
  status: (id: number, status: string, reason: string, extra: Record<string, unknown> = {}) =>
    request<ConversationDetail>(`/console/conversations/${id}/status`, {
      method: "PATCH", headers: consoleHeaders(), body: JSON.stringify({ status, reason, ...extra }),
    }),
  decide: (approvalId: number, decision: "APPROVED" | "REJECTED", rejection?: { reasonCode: RejectionReasonCode; memo: string }) =>
    request(`/console/approvals/${approvalId}/decision`, {
      method: "POST", headers: consoleHeaders(),
      body: JSON.stringify(decision === "APPROVED"
        ? { decision, reason: "정책과 주문 상태 확인" }
        : { decision, reasonCode: rejection?.reasonCode, reason: rejection?.memo }),
    }),
  customerBootstrap: () => request<CustomerBootstrap>("/customer/conversations/bootstrap", { headers: customerHeaders }),
  customerDetail: (id: number) => request<CustomerDetail>(`/customer/conversations/${id}`, { headers: customerHeaders }),
  // 종료된 Case를 보다가 새로 문의하면 그 Case를 관련 Case로 넘긴다(FR-109). 연결 가능 여부는 Java가 판단한다.
  createCase: (subject: string, message: string, relatedConversationId?: number) => request<CustomerDetail>("/customer/conversations", {
    method: "POST", headers: customerHeaders, body: JSON.stringify({ subject, message, relatedConversationId }),
  }),
  customerMessage: (id: number, body: string) => request<CustomerDetail>(`/customer/conversations/${id}/messages`, {
    method: "POST", headers: customerHeaders, body: JSON.stringify({ body }),
  }),
  resolve: (id: number, resolved: boolean, reason?: string) => request<CustomerDetail>(`/customer/conversations/${id}/resolution`, {
    method: "POST", headers: customerHeaders, body: JSON.stringify({ resolved, reason }),
  }),
  satisfaction: (id: number, score: number, comment: string) => request(`/customer/conversations/${id}/satisfaction`, {
    method: "POST", headers: customerHeaders, body: JSON.stringify({ score, comment }),
  }),
};
