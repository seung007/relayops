// 세션 신원으로 여는 업무 주소(설계서 부록 B-8 "고객 상태 조회 첫 구현"부터 "회복 진입·확인 작업 첫 구현"까지)의 클라이언트.
// 기존 콘솔(lib/api.ts)은 머리글 방식이라 섞지 않는다. 서버가 f0 + crm 설정일 때만 동작하고, 권한 판단은 모두 Java가 한다.

export type ApiError = { code: string; message: string; requestId?: string };

export type Organization = { id: string; name: string; role: string };
export type Me = { user: { id: string; displayName: string; email: string }; organization: Organization | null; role: string | null; capabilities: string[] };
export type LoginResult = { user: Me["user"]; organizations: Organization[]; selectedOrganization: Organization | null; capabilities: string[] };

// 발행된 활성 결과만 담는다(부록 B-8 "고객 상태 조회의 발행 결과 읽기"). 발행 전·실행 뒤 고객이면 값 칸이 null이다.
export type CustomerState = {
  customerId: string; requestedBasisDate: string; basisDate: string | null; stage: string | null; reasonCode: string | null;
  cycleSource: string | null; calculatedAt: string | null;
  allowedFacts: {
    orderCount: number; lastPurchaseDate: string | null; daysSinceLastPurchase: number | null; personalCycleDays: number | null;
    personalCycleFromStore: boolean; storeCycleDays: number; churnBoundaryDays: number; newDays: number;
    personalCycleOverChurnBoundary: boolean; returnStartDate: string | null; returnUntil: string | null; returnCycleDays: number | null;
  } | null;
  sourceOrders: Array<{ orderId: string; purchaseDate: string; estimated: boolean }>;
  versions: {
    calcVersion: string | null; settingsVersion: string; storeCycleRevision: number | null; inputWatermark: string;
    stateRunId: string; purpose: "SCHEDULED" | "CORRECTION"; revision: number;
  } | null;
  quarantinedFutureOrderCount: number | null;
  publication: {
    status: "CURRENT" | "PREVIOUS" | "NOT_IN_RUN" | "NOT_PUBLISHED";
    requestedRunStatus: "NOT_STARTED" | "READY" | "RUNNING" | "FAILED" | "SUCCEEDED";
    publishedAt: string | null; resultHash: string | null;
    // STORED: 근거 있음, NOT_RETAINED: V42 이전 결과라 근거를 저장하지 않음(추정해 채우지 않음), null: 결과 행 없음
    evidenceStatus: "STORED" | "NOT_RETAINED" | null;
  };
};

export const stateRunStatusLabel: Record<string, string> = {
  NOT_STARTED: "시작 전", READY: "시작 전", RUNNING: "계산 중", FAILED: "실패(다시 실행하면 이어서 계산)", SUCCEEDED: "끝남",
};

export type CustomerRisk = {
  customerId: string; basisDate: string; score: number; threshold: number; episodeStart: string | null; conditions: string[];
  evidence: Array<{ conversationId: string; condition: string; experiencedAt: string }> | null;
  severeReview: Array<{ conversationId: string; condition: string; experiencedAt: string }> | null;
  coverage: Record<string, string>;
};

export type TimelineItem = {
  type: string; occurredAt: string; orderId?: string; conversationId?: string; status?: string; validOrder?: boolean; score?: number;
  messagePurpose?: string; messageStep?: number;
};
export type Timeline = { items: TimelineItem[]; nextCursor: string | null; asOfAt: string };

export type Task = {
  id: string; kind: string; reasonCode: string; dueAt: string; status: string; rowVersion: number;
  customerId?: string; assigneeUserId?: string | null; note?: string | null;
};

export type TypeSuggestion = {
  conversationId: string; sourceRevision: number;
  suggestion: { predictionId: string; suggestedType: string; rejected: boolean; reason: string | null; modelVersion: string;
    scores: Array<{ type: string; score: number }> | null } | null;
  lastDecision: { type: string; decision: string; predictionId: string | null; sourceRevision: number; decidedBy: string; decidedAt: string } | null;
  types: Array<{ code: string; name: string }>;
};

export type Compensation = {
  id: string; taskId: string; customerId: string; kind: string; amountKrw: number; reason: string; requestedBy: string; status: string;
  decidedBy: string | null; decisionReason: string | null; executionKey: string | null; fakeExecution: boolean; rowVersion: number; createdAt: string;
};

export type RunResult = {
  runId: string; basisDate: string; status: string; attemptNo: number; processedCount: number; lastCustomerId: string | null; skipped: boolean;
  errorCode: string | null;
};

export type Lineage = {
  inquiries: Array<{ issueId: number; conversationId?: number | null; flowStep: number; basis: string }>;
  issues: Array<{ issueId: number; title: string; status: string }>;
  proposals: Array<{ proposalId: number; issueId: number; status: string }>;
  actions: Array<{ actionId: number; proposalId: number; status: string }>;
  outcomes: Array<{ outcomeId: number; actionId: number; asOf: string }>;
  masked: boolean;
};

let csrfToken: string | null = null;

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  if (method !== "GET") {
    if (!csrfToken) await refreshCsrf();
    headers["X-CSRF-TOKEN"] = csrfToken ?? "";
  }
  const response = await fetch(`/backend/console${path}`, {
    method, headers, credentials: "same-origin", cache: "no-store", body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.status === 204) return undefined as T;
  const json = await response.json().catch(() => ({ code: "UNREADABLE", message: "응답을 읽지 못했습니다." }));
  if (!response.ok) throw json as ApiError;
  return json as T;
}

export async function refreshCsrf(): Promise<void> {
  const response = await fetch("/backend/console/auth/csrf", { credentials: "same-origin", cache: "no-store" });
  csrfToken = (await response.json()).token;
}

export const crm = {
  async login(email: string, password: string): Promise<LoginResult> {
    await refreshCsrf();
    const result = await call<LoginResult>("POST", "/auth/login", { email, password });
    await refreshCsrf(); // 로그인하면 토큰이 바뀐다(설계서 부록 B-4)
    return result;
  },
  async selectOrganization(organizationId: string): Promise<Me> {
    const me = await call<Me>("POST", "/auth/organization", { organizationId });
    await refreshCsrf();
    return me;
  },
  me: () => call<Me>("GET", "/me"),
  async logout(): Promise<void> {
    await call<void>("POST", "/auth/logout");
    csrfToken = null;
  },
  state: (customerId: string, basisDate?: string) =>
    call<CustomerState>("GET", `/customers/${encodeURIComponent(customerId)}/state${basisDate ? `?basisDate=${basisDate}` : ""}`),
  risk: (customerId: string) => call<CustomerRisk>("GET", `/customers/${encodeURIComponent(customerId)}/risk`),
  timeline: (customerId: string, cursor?: string | null) =>
    call<Timeline>("GET", `/customers/${encodeURIComponent(customerId)}/timeline?limit=20${cursor ? `&cursor=${cursor}` : ""}`),
  tasks: (scope: "queue" | "mine" | "all") => call<{ items: Task[] }>("GET", `/tasks?scope=${scope}`),
  claim: (task: Task) => call<Task>("POST", `/tasks/${task.id}/claim`, { expectedVersion: task.rowVersion }),
  complete: (task: Task, resolutionCode: string, note: string) =>
    call<Task>("POST", `/tasks/${task.id}/complete`, { expectedVersion: task.rowVersion, resolutionCode, note }),
  typeSuggestion: (conversationId: string) => call<TypeSuggestion>("GET", `/conversations/${encodeURIComponent(conversationId)}/type-suggestion`),
  decideType: (conversationId: string, body: { type: string; sourceRevision: number; predictionId?: string; reason?: string }) =>
    call<TypeSuggestion["lastDecision"]>("POST", `/conversations/${encodeURIComponent(conversationId)}/type-decisions`, body),
  compensations: (status?: string) => call<{ items: Compensation[]; limit: { version: number; managerLimitKrw: number } | null }>("GET", `/compensation-requests${status ? `?status=${status}` : ""}`),
  requestCompensation: (task: Task, kind: string, amountKrw: number, reason: string) =>
    call<Compensation>("POST", `/tasks/${task.id}/compensation-requests`, { kind, amountKrw, reason, idempotencyKey: crypto.randomUUID() }),
  decideCompensation: (item: Compensation, decision: "APPROVED" | "REJECTED", reason: string) =>
    call<Compensation>("POST", `/compensation-requests/${item.id}/decision`, { decision, reason, expectedVersion: item.rowVersion }),
  setCompensationLimit: (managerLimitKrw: number, reason: string, expectedVersion: number) =>
    call<{ version: number; managerLimitKrw: number }>("PUT", "/settings/compensation-limit", { managerLimitKrw, reason, expectedVersion }),
  lineage: (from: "CONVERSATION" | "ISSUE", id: string) => call<Lineage>("GET", `/crm/lineage?from=${from}&id=${encodeURIComponent(id)}`),
  runRecoveryEvaluation: () => call<RunResult>("POST", "/crm/recovery-evaluation-runs", {}),
  runFlowEvaluation: () => call<RunResult>("POST", "/crm/flow-evaluation-runs", {}),
  runStateCalculation: () => call<RunResult>("POST", "/crm/state-runs", {}),
};

// 화면 문구. 코드 값을 그대로 보이지 않는다.
export const stageLabel: Record<string, string> = {
  SIGNED_UP_ONLY: "가입만", RETURNED: "복귀", CHURNED: "이탈", NEW: "신규", OVERDUE_FIRST: "주기 초과(1회)", ACTIVE: "활성", OVERDUE_REPEAT: "주기 초과(2회 이상)",
};
export const reasonLabel: Record<string, string> = {
  NO_VALID_ORDER: "유효 주문이 없어요", RETURN_WINDOW: "이탈 뒤 다시 구매해 복귀 기간 안이에요",
  DAYS_SINCE_OVER_CHURN_BOUNDARY: "마지막 구매 뒤 경과일이 이탈 경계를 넘었어요", SINGLE_ORDER_WITHIN_NEW_DAYS: "한 번 산 고객이고 신규 기간 안이에요",
  SINGLE_ORDER_PAST_NEW_DAYS: "한 번 산 고객이고 신규 기간을 지났어요", WITHIN_PERSONAL_CYCLE: "자기 구매 주기 안에 있어요",
  PAST_PERSONAL_CYCLE: "자기 구매 주기를 넘었어요", CONTACT_NOT_IDENTIFIED: "주문 없이 연락처만 있는 고객이라 단계 계산 대상이 아니에요",
};
export const conditionLabel: Record<string, string> = {
  CUSTOMER_UNRESOLVED: "고객이 해결 안 됨을 선택", SAME_ISSUE_REINQUIRY: "같은 문제로 다시 문의(직원 확인)", FAILED_CLOSE: "해결 못 하고 종료",
  LOW_SATISFACTION: "낮은 만족도(1~2점)", CONFIRMED_HIGH_VOC: "직원이 확인한 심각한 의견",
};
export const timelineLabel: Record<string, string> = {
  ORDER_PLACED: "주문", ORDER_CANCELED: "주문 취소", RETURN_REQUESTED: "반품 요청", RETURN_REFUNDED: "반품 환불",
  CONVERSATION_STATUS_CHANGED: "상담 상태 변경", SATISFACTION_SUBMITTED: "만족도 응답",
  MESSAGE_SENT: "메시지 접수(FAKE)", CONVERSATION_LINKED_TO_MESSAGE: "메시지 뒤 문의로 연결", ADVERTISING: "재구매 안내", RECOVERY: "회복 안내",
  STAFF_CONFIRMED: "직원 확인", MESSAGE_LINK_TOKEN: "메시지 링크",
  CANDIDATE: "후보", CONFIRMED: "확정", REJECTED: "반려", CLOSED: "종결", DRAFT: "작성 중", APPROVED: "승인",
  PLANNED: "계획", MEASURING: "측정 중", COMPLETED: "완료", CANCELED: "취소",
};
export const taskLabel: Record<string, string> = {
  RECOVERY_CHECK: "회복 확인", SEVERE_REVIEW: "심각 의견 즉시 검토", NOT_READY_BY_WAIT_DEADLINE: "대기 기한까지 처리 준비 안 됨",
  MESSAGE_SKIPPED: "회복 메시지를 보낼 수 없음", MESSAGE_EXPIRED: "회복 메시지 기한 지남", CONFIRMED_HIGH_VOC: "직원이 확인한 심각한 의견",
  OPEN: "대기", IN_PROGRESS: "진행 중", DONE: "완료", CANCELLED: "취소",
};
export const compensationLabel: Record<string, string> = {
  COUPON: "쿠폰", GOODWILL_REFUND: "호의 환불", REQUESTED: "승인 대기", APPROVED: "승인됨", REJECTED: "기각",
  EXECUTED: "실행됨(FAKE)", COMPENSATION_LIMIT_NOT_CONFIGURED: "위임 한도 미설정", OWNER_APPROVAL_REQUIRED: "대표 승인 필요", EXECUTION_UNKNOWN: "실행 결과 미상", ACCEPTED: "제안 수락", MODIFIED: "제안 수정", MANUAL: "직접 지정",
};
