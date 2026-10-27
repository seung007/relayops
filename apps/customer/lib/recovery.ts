// 회복 근거 확인(설계서 부록 B-8 "고객 해결 확인·37일 결과 첫 구현"). 신원은 링크 # 뒤의 토큰 하나뿐이고 머리글로만 보낸다.
// 화면 데모 고객 머리글(X-Customer-Id)은 보내지 않는다. 판단은 모두 Java가 한다.

export type RecoveryView = {
  recoveryId: string; basisRevision: number; conversationCount: number; conversationDates: string[];
  firstFullConfirmationAt: string | null; currentFullyConfirmed: boolean;
};

export type RecoveryError = { status: number; code: string; message: string; details?: RecoveryView };

async function call<T>(path: string, token: string, init?: RequestInit): Promise<T> {
  let response: Response;
  try {
    response = await fetch(`/backend/customer/recoveries/${path}`, {
      cache: "no-store", referrerPolicy: "no-referrer", ...init,
      headers: { "Content-Type": "application/json", "X-Customer-Token": token },
    });
  } catch {
    throw { status: 0, code: "SERVER_UNREACHABLE", message: "서버에 연결하지 못했어요. 잠시 뒤 다시 눌러 주세요." } as RecoveryError;
  }
  const body = await response.json().catch(() => (response.status >= 500
    ? { code: "SERVER_UNREACHABLE", message: "서버에 연결하지 못했어요. 잠시 뒤 다시 눌러 주세요." } : { code: "UNREADABLE", message: "응답을 읽지 못했어요." }));
  if (!response.ok) throw { status: response.status, ...body } as RecoveryError;
  return body as T;
}

export const recovery = {
  view: (id: string, token: string) => call<RecoveryView>(encodeURIComponent(id), token),
  confirm: (id: string, token: string, basisRevision: number, answer: "RESOLVED" | "NOT_RESOLVED", idempotencyKey: string) =>
    call<RecoveryView>(`${encodeURIComponent(id)}/confirmation`, token, {
      method: "POST", body: JSON.stringify({ basisRevision, answer, idempotencyKey }),
    }),
};
