import type { CustomerBootstrap, CustomerDetail } from "./contracts";

// 고객 화면 앱은 /api/customer/…만 부른다(ADR-055). 작업자 신원(X-Actor-Id)을 보내지 않는다.
// 시험 고객은 앱 설정 DEMO_CUSTOMER_IDS 중에서 고른다. 본인 문의인지는 Java가 고객 소유권으로 확인한다.
let customerId = 1;
export function setCustomer(id: number) { customerId = id; }
const headers = () => ({ "Content-Type": "application/json", "X-Organization-Id": "1", "X-Customer-Id": String(customerId) });

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  let response: Response;
  try {
    response = await fetch(`/backend/customer${url}`, { cache: "no-store", ...init, headers: headers() });
  } catch {
    throw new Error("서버에 연결하지 못했어요. 적어 주신 내용은 그대로 있어요. 잠시 뒤 다시 시도해 주세요.");
  }
  if (!response.ok) {
    const error = await response.json().catch(() => (response.status >= 500 ? { code: "SERVER_UNREACHABLE" } : { message: "요청을 처리하지 못했습니다." }));
    // 서버가 이 기능을 열지 않은 설정이면(로그인 검증 설정) 내부 문구 대신 연결 전이라고 알린다
    if (error.code === "FEATURE_NOT_ENABLED") throw new Error("문의 화면은 아직 새 확인 방식에 연결 전이에요. 받은 메시지의 확인 링크는 그대로 쓸 수 있어요.");
    if (error.code === "SERVER_UNREACHABLE" || (response.status >= 502 && response.status <= 504)) throw new Error("서버에 연결하지 못했어요. 적어 주신 내용은 그대로 있어요. 잠시 뒤 다시 시도해 주세요.");
    throw new Error(error.message ?? error.code ?? "요청을 처리하지 못했습니다.");
  }
  return response.json() as Promise<T>;
}

export const api = {
  bootstrap: () => request<CustomerBootstrap>("/conversations/bootstrap"),
  detail: (id: number) => request<CustomerDetail>(`/conversations/${id}`),
  // 종료된 Case를 보다가 새로 문의하면 그 Case를 관련 Case로 넘긴다(FR-109). 연결 가능 여부는 Java가 판단한다.
  createCase: (subject: string, message: string, relatedConversationId?: number) => request<CustomerDetail>("/conversations", {
    method: "POST", body: JSON.stringify({ subject, message, relatedConversationId }),
  }),
  message: (id: number, body: string) => request<CustomerDetail>(`/conversations/${id}/messages`, {
    method: "POST", body: JSON.stringify({ body }),
  }),
  resolve: (id: number, resolved: boolean, reason?: string) => request<CustomerDetail>(`/conversations/${id}/resolution`, {
    method: "POST", body: JSON.stringify({ resolved, reason }),
  }),
  satisfaction: (id: number, score: number, comment: string) => request(`/conversations/${id}/satisfaction`, {
    method: "POST", body: JSON.stringify({ score, comment }),
  }),
};
