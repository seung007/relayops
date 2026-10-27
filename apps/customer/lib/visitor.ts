// 비회원 방문자 문의·주문 확인(설계서 2부 7장, 결정 D34). 신원은 서버가 준 방문자 토큰 하나뿐이고 머리글로만 보낸다.
// 주문번호·연락처 끝 4자리는 후보를 찾는 보조값일 뿐이고, 주문 정보는 코드 확인 뒤 그 주문 하나만 온다. 판단은 모두 Java가 한다.

export type VisitorMessage = { id: string; from: "VISITOR" | "STAFF"; body: string; createdAt: string };
export type VerifiedOrder = {
  orderNumber: string; status: string; amount: number; orderedAt: string | null; proof: string; visibleUntil: string;
  items: { name: string; quantity: number }[];
};
export type VisitorConversation = {
  id: string; subject: string; status: string; createdAt: string; messages: VisitorMessage[]; verifiedOrders: VerifiedOrder[];
};
export type Challenge = { challengeId: string; expiresAt: string; delivery: { channel: string; note: string; fakeInboxCode?: string } };
export type VisitorError = { status: number; code: string; message: string; remainingAttempts?: number; retryAt?: string };

async function call<T>(path: string, token: string | null, init?: RequestInit): Promise<T> {
  let response: Response;
  try {
    response = await fetch(`/backend/customer/visitor-conversations${path}`, {
      cache: "no-store", referrerPolicy: "no-referrer", ...init,
      headers: { "Content-Type": "application/json", ...(token ? { "X-Visitor-Token": token } : {}) },
    });
  } catch {
    throw { status: 0, code: "SERVER_UNREACHABLE", message: "서버에 연결하지 못했어요. 잠시 뒤 다시 눌러 주세요." } as VisitorError;
  }
  const body = await response.json().catch(() => (response.status >= 500
    ? { code: "SERVER_UNREACHABLE", message: "서버에 연결하지 못했어요. 잠시 뒤 다시 눌러 주세요." } : { code: "UNREADABLE", message: "응답을 읽지 못했어요." }));
  if (!response.ok) throw { status: response.status, ...body } as VisitorError;
  return body as T;
}

export const visitor = {
  start: (organizationId: string, subject: string, message: string, token: string | null) =>
    call<{ conversationId: string; visitorToken: string | null }>("", token, { method: "POST", body: JSON.stringify({ organizationId, subject, message }) }),
  view: (id: string, token: string) => call<VisitorConversation>(`/${encodeURIComponent(id)}`, token),
  reply: (id: string, token: string, body: string) => call<{ conversationId: string }>(`/${encodeURIComponent(id)}/messages`, token, {
    method: "POST", body: JSON.stringify({ body }),
  }),
  challenge: (id: string, token: string, orderNumber: string, phoneLast4: string) =>
    call<Challenge>(`/${encodeURIComponent(id)}/order-check/challenges`, token, { method: "POST", body: JSON.stringify({ orderNumber, phoneLast4 }) }),
  verify: (id: string, token: string, challengeId: string, code: string) =>
    call<{ verified: true; visitorToken: string; order: VerifiedOrder }>(`/${encodeURIComponent(id)}/order-check/verify`, token, {
      method: "POST", body: JSON.stringify({ challengeId, code }),
    }),
};

const KEY = "relayops.visitor";
export function savedVisit(): { token: string; conversationId: string } | null {
  try {
    const raw = sessionStorage.getItem(KEY);
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}
export function saveVisit(value: { token: string; conversationId: string } | null) {
  try {
    if (value) sessionStorage.setItem(KEY, JSON.stringify(value));
    else sessionStorage.removeItem(KEY);
  } catch {
    // 저장소를 못 쓰면 이 화면에서만 이어 간다
  }
}
