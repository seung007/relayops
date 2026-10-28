// 세션 신원으로 여는 업무 주소(설계서 부록 B-8 "고객 상태 조회 첫 구현"부터 "회복 진입·확인 작업 첫 구현"까지)의 클라이언트.
// 기존 콘솔(lib/api.ts)은 머리글 방식이라 섞지 않는다. 서버가 f0 + crm 설정일 때만 동작하고, 권한 판단은 모두 Java가 한다.

// status: HTTP 상태(서버에 닿지 못하면 0). kind는 화면이 서버 꺼짐·권한 없음·연결 전·아직 없음을 구분하려고 붙인다.
import type { ReportView,
  ActionView, CaseStatus, ConversationDetail, CustomerProfile, CustomerSearchItem, ProposalView, VocObservation, VocObservationPage,
} from "@/lib/contracts";
import type { ConversationSummaryView } from "@/lib/session-types";

export type ApiError = { code: string; message: string; requestId?: string; status?: number };
export type FailureKind = "SERVER_DOWN" | "SIGNED_OUT" | "FORBIDDEN" | "NOT_CONNECTED" | "NOT_FOUND" | "CONFLICT" | "INVALID" | "ABORTED" | "OTHER";

export function failureKind(error: unknown): FailureKind {
  const known = error as ApiError | undefined;
  if (!known || typeof known !== "object") return "OTHER";
  if (known.code === "ABORTED") return "ABORTED";
  if (known.code === "SERVER_UNREACHABLE" || known.code === "CSRF_UNAVAILABLE" && (known.status ?? 0) >= 500 || known.status === 0 || known.status === 502 || known.status === 503 || known.status === 504) return "SERVER_DOWN";
  if (known.status === 401) return "SIGNED_OUT";
  if (known.code === "FEATURE_NOT_ENABLED") return "NOT_CONNECTED";
  if (known.status === 403) return "FORBIDDEN";
  if (known.status === 404) return "NOT_FOUND";
  if (known.status === 409) return "CONFLICT";
  if (known.status === 400 || known.status === 422) return "INVALID";
  return "OTHER";
}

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
  evidence: Array<{ conversationId: string; condition: string; experiencedAt: string; sourceRef: string }> | null;
  severeReview: Array<{ conversationId: string; condition: string; experiencedAt: string }> | null;
  coverage: Record<string, string>;
};

export type TimelineItem = {
  type: string; occurredAt: string; orderId?: string; conversationId?: string; status?: string; validOrder?: boolean; score?: number;
  messagePurpose?: string; messageStep?: number; basisRevision?: number; detail?: string; amountKrw?: number; recoveryRef?: string; outcome?: string;
};
export type Timeline = { items: TimelineItem[]; nextCursor: string | null; asOfAt: string };

export type Task = {
  id: string; kind: string; reasonCode: string; dueAt: string; status: string; rowVersion: number;
  customerId?: string; assigneeUserId?: string | null; note?: string | null;
};

export type ModelEvaluation = {
  modelVersion: string; synthetic: boolean; status: string; testSize: number; threshold: number; testAccuracy: number; testMacroF1: number;
  acceptedAccuracy: number; coverage: number; accepted: number; errorsAfterRejection: number;
};
export type SuggestScope = {
  synthetic: boolean;
  models: Array<{ modelVersion: string; globalStage: string; organizationStage: string; reason: string | null; changedBy: string | null; changedAt: string | null;
    evaluation: ModelEvaluation | null }>;
};
export type TypeSuggestion = {
  conversationId: string; sourceRevision: number;
  suggestion: { predictionId: string; suggestedType: string; rejected: boolean; reason: string | null; modelVersion: string;
    scores: Array<{ type: string; score: number }> | null; evaluation?: ModelEvaluation | null } | null;
  lastDecision: { type: string; decision: string; predictionId: string | null; sourceRevision: number; decidedBy: string; decidedAt: string } | null;
  types: Array<{ code: string; name: string }>;
};

export type Compensation = {
  id: string; taskId: string; customerId: string; kind: string; amountKrw: number; reason: string; requestedBy: string; status: string;
  decidedBy: string | null; decisionReason: string | null; executionKey: string | null; fakeExecution: boolean; rowVersion: number; createdAt: string;
};

export type RunResult = {
  runId: string; basisDate: string; status: string; attemptNo: number; processedCount: number; lastCustomerId: string | null; skipped: boolean;
  errorCode: string | null; statusUrl?: string | null; resumable?: boolean;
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
// 회사를 바꾸거나 로그아웃하면 진행 중인 요청을 모두 끊는다. 이전 회사의 응답이 새 화면에 섞이지 않게 한다.
let inflight = new AbortController();

export function abortAll(): void {
  inflight.abort();
  inflight = new AbortController();
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  const signal = inflight.signal;
  if (method !== "GET") {
    if (!csrfToken) await refreshCsrf();
    headers["X-CSRF-TOKEN"] = csrfToken ?? "";
  }
  let response: Response;
  try {
    response = await fetch(`/backend/console${path}`, {
      method, headers, credentials: "same-origin", cache: "no-store", signal, body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    if (signal.aborted) throw { code: "ABORTED", message: "다른 회사로 바꾸어 이전 요청을 멈췄어요.", status: 0 } as ApiError;
    throw { code: "SERVER_UNREACHABLE", message: "서버에 닿지 못했어요.", status: 0 } as ApiError;
  }
  if (response.status === 204) return undefined as T;
  // 서버가 꺼져 있으면 Next 중계가 JSON이 아닌 500을 돌려준다. 이 경우를 서버 꺼짐으로 본다.
  const json = await response.json().catch(() => (response.status >= 500
    ? { code: "SERVER_UNREACHABLE", message: "서버에 연결하지 못했어요." } : { code: "UNREADABLE", message: "응답을 읽지 못했어요." }));
  if (signal.aborted) throw { code: "ABORTED", message: "다른 회사로 바꾸어 이전 응답을 버렸어요.", status: 0 } as ApiError;
  if (!response.ok) throw { ...(json as ApiError), status: response.status } as ApiError;
  return json as T;
}

export async function refreshCsrf(): Promise<void> {
  let response: Response;
  try {
    response = await fetch("/backend/console/auth/csrf", { credentials: "same-origin", cache: "no-store" });
  } catch {
    throw { code: "SERVER_UNREACHABLE", message: "서버에 닿지 못했어요.", status: 0 } as ApiError;
  }
  if (!response.ok) throw { code: "CSRF_UNAVAILABLE", message: "보안 토큰을 받지 못했어요.", status: response.status } as ApiError;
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
    try {
      await call<void>("POST", "/auth/logout");
    } finally {
      csrfToken = null;
    }
  },
  state: (customerId: string, basisDate?: string) =>
    call<CustomerState>("GET", `/customers/${encodeURIComponent(customerId)}/state${basisDate ? `?basisDate=${basisDate}` : ""}`),
  risk: (customerId: string) => call<CustomerRisk>("GET", `/customers/${encodeURIComponent(customerId)}/risk`),
  timeline: (customerId: string, cursor?: string | null) =>
    call<Timeline>("GET", `/customers/${encodeURIComponent(customerId)}/timeline?limit=20${cursor ? `&cursor=${cursor}` : ""}`),
  tasks: (scope: "queue" | "mine" | "all", status?: "OPEN" | "IN_PROGRESS" | "DONE" | "CANCELLED") =>
    call<{ items: Task[] }>("GET", `/tasks?scope=${scope}${status ? `&status=${status}` : ""}`),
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
  unfinishedRuns: () => call<{ items: Array<{ runId: string; jobKey: string; basisDate: string; status: string; processedCount: number }> }>("GET", "/crm/job-runs"),
  resumeRun: (runId: string) => call<RunResult>("POST", `/crm/job-runs/${runId}/resume`, {}),
  assign: (task: Task, assigneeUserId: string) => call<Task>("POST", `/tasks/${task.id}/assign`, { expectedVersion: task.rowVersion, assigneeUserId }),
  cancel: (task: Task, reason: string) => call<Task>("POST", `/tasks/${task.id}/cancel`, { expectedVersion: task.rowVersion, reason }),
  flowResults: () => call<FlowResults>("GET", "/flows/CONSUMABLE_REORDER_V1/results"),
  toggleFlow: (enable: boolean, reason: string) => call<FlowSwitch>("POST", `/flows/CONSUMABLE_REORDER_V1/${enable ? "enable" : "disable"}`, { reason }),
  setProductCycle: (productId: string, body: { cycleDays: number; enabled: boolean; expectedVersion: number; reason: string }) =>
    call<{ productId: string; version: number; cycleDays: number; enabled: boolean }>("PUT", `/products/${encodeURIComponent(productId)}/cycle`, body),
  evaluateFlow: (customerId: string) => call<FlowEvaluation>("POST", "/crm/flow-evaluations", { customerId }),
  recoveryResults: () => call<RecoveryResults>("GET", "/crm/recovery-results"),
  issues: (status?: "OPEN" | "ALL") => call<{ items: IssueSummary[]; total: number }>("GET", `/crm/issues${status ? `?status=${status}` : ""}`),
  issue: (id: string) => call<IssueSummary>("GET", `/crm/issues/${encodeURIComponent(id)}`),
  // 흐름 메시지와 직원 확인으로 이어진 상담을 반복 문제 근거로 잇는다(문의를 불만으로 확정하지 않음)
  linkIssueInquiry: (issueId: string, conversationId: string, reason: string) =>
    call<IssueSummary>("POST", `/crm/issues/${encodeURIComponent(issueId)}/inquiry-links`, { conversationId, reason }),
  // 측정 중인 개선 과제의 결과(전후 비교)를 기록한다. 완료는 결과가 있어야 된다
  recordActionOutcome: (actionId: number, body: { asOf: string; externalFactors: string; limitations: string }) =>
    call<{ syntheticData?: boolean }>("POST", `/crm/improvement-actions/${actionId}/outcome`, body),
  decideIssue: (id: string, decision: "CONFIRMED" | "REJECTED" | "CLOSED", reason: string, decidedAsOf?: string) =>
    call<IssueSummary>("POST", `/crm/issues/${encodeURIComponent(id)}/decision`, { decision, reason, decidedAsOf: decidedAsOf ?? new Date().toISOString() }),
  startCorrection: (fromDate: string, reason: string, confirmLongRange: boolean) =>
    call<CorrectionBatch>("POST", "/crm/state-corrections", { fromDate, reason, confirmLongRange }),
  resumeCorrection: (id: string) => call<CorrectionBatch>("POST", `/crm/state-corrections/${encodeURIComponent(id)}/resume`),
  // 긴 작업(202) 뒤 상태 주소를 다시 부른다. 서버가 준 주소(/api/console/...)를 Next 중계 경로로 바꾼다
  poll: <T,>(statusUrl: string) => call<T>("GET", statusUrl.replace(/^\/api\/console/, "")),
  // 상담 목록 한 쪽(기본 20건·최대 100건). cursor는 앞 쪽 응답의 page.nextCursor. 큐별 수는 첫 쪽에만 온다
  conversations: (page: ConversationPageQuery = {}) => {
    const query = new URLSearchParams({ queue: page.queue ?? "ALL", size: String(page.size ?? 20) });
    if (page.type) query.set("type", page.type);
    if (page.cursor) query.set("cursor", page.cursor);
    return call<ConversationList>("GET", `/crm/conversations?${query.toString()}`);
  },
  conversation: (id: string) => call<ConversationDetail>("GET", `/crm/conversations/${encodeURIComponent(id)}`),
  reply: (id: string, body: string, internal: boolean) => call<unknown>("POST", `/crm/conversations/${encodeURIComponent(id)}/messages`, { body, internal }),
  transition: (id: string, body: { status: CaseStatus; reason: string; resolutionOutcome?: string; waitReason?: string; snoozeUntil?: string }) =>
    call<unknown>("POST", `/crm/conversations/${encodeURIComponent(id)}/status`, body),
  assignConversation: (id: string, assigneeId: string | null, reason: string) =>
    call<unknown>("POST", `/crm/conversations/${encodeURIComponent(id)}/assignee`, { assigneeId: assigneeId === null ? null : Number(assigneeId), reason }),
  decideApproval: (approvalId: number, decision: "APPROVED" | "REJECTED", reason: string, reasonCode?: string) =>
    call<unknown>("POST", `/crm/approvals/${approvalId}/decision`, { decision, reason, reasonCode }),
  searchCustomers: (q: string) => call<{ items: CustomerSearchItem[]; total: number }>("GET", `/crm/customers?q=${encodeURIComponent(q)}`),
  profile: (id: string) => call<CustomerProfile>("GET", `/crm/customers/${encodeURIComponent(id)}/profile`),
  assigneeCandidates: () => call<{ items: Array<{ userId: string; displayName: string; role: string; availableForAssignment: boolean }> }>("GET", "/crm/assignee-candidates"),
  recoveryEntries: (open = true) => call<{ items: RecoveryEntry[] }>("GET", `/crm/recovery-entries?open=${open}`),
  recoveryEntry: (id: string) => call<RecoveryEntryDetail>("GET", `/crm/recovery-entries/${encodeURIComponent(id)}`),
  requestRecoveryConfirmation: (id: string) => call<{ entryId: string; basisRevision: number; messageStatus: string }>("POST",
    `/crm/recovery-entries/${encodeURIComponent(id)}/confirmation-requests`),
  flowState: () => call<FlowState>("GET", "/flows/CONSUMABLE_REORDER_V1"),
  cycleProposals: (status?: string) => call<{ items: CycleProposal[] }>("GET", `/cycle-proposals${status ? `?status=${status}` : ""}`),
  computeCycleProposal: (productId: string) => call<CycleProposalOutcome>("POST", `/products/${productId}/cycle-proposals`, {}),
  decideCycleProposal: (id: string, decision: "APPROVE" | "REJECT", reason: string) =>
    call<{ proposalId: string; status: string; cycleVersion: number | null }>("POST", `/cycle-proposals/${id}/decision`, { decision, reason }),
  flowPeriodReport: (from: string, to: string) => call<FlowPeriodReport>("GET", `/reports/flow-period?from=${from}&to=${to}`),
  experiments: () => call<ExperimentList>("GET", "/experiments"),
  experiment: (id: string) => call<Experiment>("GET", `/experiments/${id}`),
  startExperiment: (variantBTemplate: string, reason: string, recruitDays?: number) =>
    call<Experiment>("POST", "/experiments", { variantBTemplate, reason, ...(recruitDays ? { recruitDays } : {}) }),
  policies: () => call<{ items: PolicySummary[]; supportedInput: "TEXT" }>("GET", "/crm/policies"),
  policy: (id: string) => call<PolicyDetail>("GET", `/crm/policies/${id}`),
  policyIndex: () => call<PolicyIndexStatus>("GET", "/crm/policy-index"),
  policyApprovals: () => call<{ items: PolicyApproval[] }>("GET", "/crm/policy-approvals"),
  createPolicy: (body: { title: string; kind: PolicyKind; body: string; effectiveFrom: string; effectiveUntil?: string }) =>
    call<{ policyId: string; versionId: string }>("POST", "/crm/policies", body),
  draftPolicy: (id: string, body: { body: string; effectiveFrom: string; effectiveUntil?: string }) =>
    call<{ policyId: string; versionId: string }>("POST", `/crm/policies/${id}/versions`, body),
  decidePolicy: (id: string, versionId: string, decision: "APPROVE" | "REJECT", reason: string) =>
    call<PolicyVersion>("POST", `/crm/policies/${id}/versions/${versionId}/decision`, { decision, reason }),
  retirePolicy: (id: string, reason: string) => call<PolicyDetail>("POST", `/crm/policies/${id}/retire`, { reason }),
  policySearch: (query: string) => call<PolicySearchResult>("POST", "/crm/policy-search", { query }),
  rebuildPolicyIndex: () => call<{ generationId: string; result: string; failureCode: string | null; activeGenerationId: string | null }>("POST", "/crm/policy-index/rebuild"),
  suggestScope: () => call<SuggestScope>("GET", "/crm/ml/suggest-scope"),
  setSuggestScope: (modelVersion: string, stage: "SHADOW" | "SUGGEST", reason: string) =>
    call<SuggestScope>("POST", "/crm/ml/suggest-scope", { modelVersion, stage, reason }),
  myRequests: (state?: "OPEN" | "DECIDED") => call<{ items: MyRequest[] }>("GET", `/crm/my-requests${state ? `?state=${state}` : ""}`),
  flowAdjustmentReview: () => call<FlowAdjustmentReview>("GET", "/crm/flow-adjustments/review"),
  flowAdjustments: (status?: string) => call<{ items: FlowAdjustment[] }>("GET", `/crm/flow-adjustments${status ? `?status=${status}` : ""}`),
  proposeFlowInquiry: (changeKind: FlowAdjustment["changeKind"], note: string, variantTemplate?: string) =>
    call<{ status: string; adjustmentId: string | null }>("POST", "/crm/flow-adjustments/inquiry", { changeKind, note, ...(variantTemplate ? { variantTemplate } : {}) }),
  reviewFlowEffect: () => call<{ status: string; adjustmentId: string | null }>("POST", "/crm/flow-adjustments/effect-review"),
  decideFlowAdjustment: (id: string, decision: "APPROVE" | "REJECT", reason: string) =>
    call<FlowAdjustment>("POST", `/crm/flow-adjustments/${id}/decision`, { decision, reason }),
  products: () => call<{ items: Product[] }>("GET", "/crm/products"),
  issueProposals: (issueId: number) => call<{ items: ProposalView[] }>("GET", `/crm/issues/${issueId}/proposals`),
  improvementActions: (includeDone = false) => call<{ items: ActionView[] }>("GET", `/crm/improvement-actions?includeDone=${includeDone}`),
  actionStatus: (actionId: number, status: string, reason: string) => call<unknown>("POST", `/crm/improvement-actions/${actionId}/status`, { status, reason }),
  observations: (params: Record<string, string> = {}) =>
    call<VocObservationPage>("GET", `/crm/voc/observations${Object.keys(params).length ? `?${new URLSearchParams(params)}` : ""}`),
  collectVoc: (limit = 200) => call<{ created: number; skippedDuplicates: number }>("POST", "/crm/voc/collections", { limit }),
  extractVoc: (limit = 10) => call<{ succeeded: number; partial: number; failed: number }>("POST", "/crm/voc/extractions", { limit }),
  correctObservation: (id: number, body: { type: "RELABEL" | "DISMISS" | "REGRADE"; reason: string; severity?: string; subjectType?: string; attribute?: string; polarity?: string }) =>
    call<VocObservation>("POST", `/crm/voc/observations/${id}/corrections`, body),
  kpis: () => call<{ computedAt: string; metrics: Array<{ id: string; name: string; value: number | null; unit: string; sampleCount: number }> }>("GET", "/crm/kpis"),
  confirmReinquiry: (previousConversationId: string, newConversationId: string, reason: string) =>
    call<RiskEvidenceResult>("POST", "/crm/risk-evidence/reinquiries", { previousConversationId, newConversationId, reason }),
  confirmSevereOpinion: (observationId: number, severity: "HIGH" | "CRITICAL", reason: string) =>
    call<RiskEvidenceResult>("POST", "/crm/risk-evidence/severe-opinions", { observationId: String(observationId), severity, reason }),
  cancelRiskEvidence: (customerId: string, condition: string, sourceRef: string, reason: string) =>
    call<RiskEvidenceResult>("POST", "/crm/risk-evidence/cancellations", { customerId, condition, sourceRef, reason }),
  propose: (issueId: number, body: { problem: string; scope: string; rootCauseHypothesis: string; proposedAction: string; ltvDrivers: string[];
    businessImpactHypothesis: string; metricCode: string }) => call<unknown>("POST", `/crm/issues/${issueId}/proposals`, body),
  requestProposalApproval: (proposalId: number) => call<unknown>("POST", `/crm/proposals/${proposalId}/approval-requests`),
  // asOf는 판단 기준 시각. 비우면 지금. 합성 회사 화면만 과거 시각을 고를 수 있다(서버는 미래 시각을 거절)
  decideProposal: (proposalId: number, body: ProposalDecision, asOf?: string) =>
    call<unknown>("POST", `/crm/proposals/${proposalId}/decision`, { ...body, asOf: asOf ?? new Date().toISOString() }),
  // 반복 문제 탐지(기존 탐지 규칙). preview면 저장하지 않음
  detectIssues: (asOf: string, preview: boolean) => call<IssueDetection>("POST", "/crm/issue-detections", { asOf, preview }),
  proposalReport: (proposalId: number) => call<ReportView>("GET", `/crm/proposals/${proposalId}/report`),
  // 생애 단계 이동표: 기간 시작·끝의 활성 발행 결과(정정 반영)를 고객별로 맞댄 합계
  stageTransitions: (from?: string, to?: string) => {
    const q = new URLSearchParams(); if (from) q.set("from", from); if (to) q.set("to", to);
    return call<StageTransitions>("GET", `/crm/metrics/stage-transitions${q.toString() ? `?${q}` : ""}`);
  },
  decisionContext: () => call<DecisionContext>("GET", "/crm/improvement-decision-context"),
  // 이 상담에 이을 수 있는 실제 흐름 메시지(서버가 같은 회사·고객·보낸 시각을 확인해 고른 것)
  messageLinkCandidates: (conversationId: string) => call<MessageLinkCandidates>("GET", `/conversations/${encodeURIComponent(conversationId)}/message-link-candidates`),
  linkMessage: (conversationId: string, messageAttemptId: string, reason: string) =>
    call<unknown>("POST", `/conversations/${encodeURIComponent(conversationId)}/message-link`, { messageAttemptId, reason }),
  // 고정 업무 보기 한 쪽(기본 50건·최대 100건). 담당자는 자기 담당만, 나머지는 회사 전체(설계서 부록 B-3)
  workView: (view: WorkViewName, size = 50, cursor?: string | null) =>
    call<WorkViewPage>("GET", `/crm/work-views/${view}?size=${size}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`),
  caution: (customerId: string) => call<CautionSummary>("GET", `/crm/customers/${encodeURIComponent(customerId)}/caution`),
  setCaution: (customerId: string, body: { reasonCode: string; evidenceConversationId: string; description: string; protectedUserId: string; reviewDueOn?: string }) =>
    call<CautionFlag>("POST", `/crm/customers/${encodeURIComponent(customerId)}/caution`, body),
  reviewCaution: (flag: CautionFlag, note: string) =>
    call<CautionFlag>("POST", `/crm/customers/${encodeURIComponent(flag.customerId)}/caution/${flag.id}/review`, { rowVersion: flag.rowVersion, note }),
  releaseCaution: (flag: CautionFlag, reason: string) =>
    call<CautionFlag>("POST", `/crm/customers/${encodeURIComponent(flag.customerId)}/caution/${flag.id}/release`, { rowVersion: flag.rowVersion, reason }),
  cautionReviews: () => call<{ items: CautionFlag[] }>("GET", "/crm/caution-reviews"),
  handoff: (conversationId: string, body: { toUserId: string | null; reason: string; request: string; doneSoFar?: string; cautions?: string; evidenceRefs?: string }) =>
    call<unknown>("POST", `/crm/conversations/${encodeURIComponent(conversationId)}/handoff`, body),
  handoffs: (conversationId: string) => call<{ items: Handoff[] }>("GET", `/crm/conversations/${encodeURIComponent(conversationId)}/handoffs`),
};

export type WorkViewName = "REFUND" | "APPROVAL" | "CAUTION";
export type WorkViewItem = {
  conversationId: string; customerId: string; status?: string; assigneeId?: string; assigneeName?: string; createdAt?: string; updatedAt?: string;
  confirmedType?: string; refundDueOn?: string; openClaims?: number; approvalPending?: boolean;
  approvalId?: string; expiresAt?: string; expired?: boolean; requiredAuthority?: string; authorityReason?: string; reason?: string; requestedAt?: string;
  requester?: string; amountKrw?: number; requestedByMe?: boolean;
  cautionId?: string; reasonCode?: string; guidance?: string; reviewDueOn?: string; protectedUser?: string;
};
export type WorkViewPage = { view: WorkViewName; scope: "PERSONAL" | "TEAM"; items: WorkViewItem[]; page: { size: number; hasNext: boolean; nextCursor?: string } };
export type CautionFlag = {
  id: string; customerId: string; status: "ACTIVE" | "RELEASED"; reasonCode: string; evidenceConversationId: string; description?: string;
  protectedUserId: string; protectedUserName?: string; reviewDueOn: string; createdBy?: string; createdAt: string; releasedAt?: string; releaseReason?: string; rowVersion: number;
};
export type CautionSummary = {
  active?: CautionFlag; automationExcluded: boolean;
  history: Array<{ id: string; flagId: string; action: "SET" | "REVIEWED" | "RELEASED"; note?: string; reviewDueOn?: string; occurredAt: string; actor?: string }>;
};
export type Handoff = { id: string; from?: string; to?: string; by?: string; reason: string; request: string; doneSoFar?: string; cautions?: string; evidenceRefs?: string; createdAt: string };
export const cautionReasonLabel: Record<string, string> = {
  ABUSIVE_LANGUAGE: "폭언·욕설", THREAT: "위협", REPEATED_UNREASONABLE_DEMAND: "반복된 무리한 요구", RETURN_ABUSE: "반품 악용", OTHER_CONDUCT: "기타 응대 곤란 행동",
};

export type IssueDetection = { asOf: string; preview: boolean; previewReason?: string; runId?: string | number | null; items?: Array<Record<string, unknown>> } & Record<string, unknown>;
export type StageSnapshot = { basisDate: string; stateRunId: string; purpose: "SCHEDULED" | "CORRECTION"; revision: number };
export type StageTransitions = { timezone: string; latestPublishedDate: string | null; requestedFrom?: string; requestedTo?: string;
  from?: StageSnapshot | null; to?: StageSnapshot | null; status: "OK" | "NOT_PUBLISHED" | "NO_START_SNAPSHOT" | "SAME_SNAPSHOT";
  rows: Array<{ fromStage: string; toStage: string; customers: number }>; customers?: number };
export type DecisionContext = { ownerCandidates: Array<{ userId: string; displayName: string; role: string }>; plannerCanApprove: boolean; syntheticData: boolean;
  outcomeMaturationDays: number };
export type MessageLinkCandidates = { conversationId: string; linkedMessageAttemptId?: string | null;
  items: Array<{ messageAttemptId: string; enrollmentId: string; step: number; templateKey: string; status: string; attemptedAt: string }> };

export type ConversationPageQuery = { queue?: string; type?: string; size?: number; cursor?: string };
export type ConversationList = { role: string; members: Array<Record<string, unknown>>; conversations: ConversationSummaryView[];
  queueCounts?: Record<string, number>; unassignedOpenCount?: number; page: { size: number; hasNext: boolean; nextCursor?: string | null } };
export type RecoveryEntry = {
  id: string; customerId: string; episodeStart: string; enteredAt: string; observationEndsAt: string; experimentGroup?: string; basisRevision: number;
  basisConversationIds: string[]; autoStepStatus: string; messageStatus: string; controlGateStatus: string | null; firstConfirmedAt: string | null;
  openTaskCount: number;
};
export type RecoveryEntryDetail = RecoveryEntry & {
  basisRevisions: Array<{ revision: number; conversationIds: string[]; addedConversationIds: string[]; reason: string; createdAt: string }>;
  tasks: Array<{ id: string; kind: string; reasonCode: string; status: string; dueAt: string; assigneeUserId: string | null }>;
  confirmations: Array<{ basisRevision: number; answer: string; occurredAt: string }>;
  compensations: Array<{ id: string; kind: string; amountKrw: number; status: string; createdAt: string }>;
};
export type FlowState = { flowKey: string; dataKind: "FAKE"; enabled: boolean; activatedAt: string | null; controlPercent: number; emergencyPaused: boolean; rowVersion: number };
export type Product = { productId: string; sku: string; name: string; category: string; cycle: { version: number; cycleDays: number; enabled: boolean } | null };
export type RiskEvidenceResult = { customerId: string; conversationId: string; condition: string; sourceRef: string; action: string; experiencedAt: string;
  created: boolean; severeReviewTaskId?: string | null };
export type CorrectionBatch = { id: string; fromDate: string; toDate: string; revision: number; status: string; datesDone: number; failedDate: string | null;
  resumable?: boolean; statusUrl?: string };
export type FlowGroup = { assigned: number; closed: number; observing: number; target: number; other_purchase: number; consent_stopped: number; targetRate: number | null };
export type Comparison = { status: "INSUFFICIENT_SAMPLE" | "DIFFERENCE" | "NO_CLEAR_DIFFERENCE"; minimumClosedPerGroup?: number;
  difference?: number; ci95Low?: number; ci95High?: number };
export type FlowResults = {
  flowKey: string; dataKind: "FAKE"; metric: string; groups: Record<"TREATMENT" | "CONTROL", FlowGroup>; comparison: Comparison;
  inquiryRates: Array<{ step: number; acceptedCustomers: number; inquiredCustomers: number; linkedConversations: number; inquiryRate: number | null }>;
  asOfAt: string;
};
export type PolicyKind = "BUSINESS" | "CS_OPERATIONS";
export type PolicySummary = {
  id: string; code: string | null; title: string; kind: PolicyKind; approverRole: string; drafts: number;
  effectiveVersion: number | null; effectiveFrom: string | null; effectiveUntil: string | null; searchable: boolean;
};
export type PolicyVersion = {
  id: string; version: number; status: "DRAFT" | "APPROVED" | "REJECTED" | "RETIRED"; effectiveFrom: string; effectiveUntil: string | null;
  inForce: boolean; searchable: boolean; body: string; author: string | null; decider: string | null; decisionReason: string | null;
  createdAt: string; decidedAt: string | null; retiredAt: string | null;
};
export type PolicyDetail = { id: string; code: string | null; title: string; kind: PolicyKind; approverRole: string; versions: PolicyVersion[] };
export type PolicyApproval = {
  policyId: string; title: string; kind: PolicyKind; versionId: string; version: number; body: string; effectiveFrom: string; effectiveUntil: string | null;
  author: string | null; mine: boolean; createdAt: string;
  before?: { version: number; body: string; effectiveFrom: string; effectiveUntil: string | null } | null;
};
export type PolicyIndexStatus = {
  activeGenerationId: string | null; activeVersionIds: string[]; effectiveVersionIds: string[]; behind: boolean; pendingRequests: number;
  generations: Array<{ generationId: string; status: string; failureCode: string | null; documentCount: number; createdAt: string; decidedAt: string | null }>;
  requests: Array<{ id: string; reason: string; status: string; generationId: string | null; result: string | null; failureCode: string | null;
    requestedAt: string; processedAt: string | null }>;
};
export type PolicySearchResult = {
  generationId: string; rejectedByRelevance: number;
  evidence: Array<{ policyId: number; policyVersionId: number; version: string; sourceRef: string; excerpt: string; coverage: number }>;
  rejectedByVerification: Array<{ reason: string }>;
};
export type MyRequest = {
  type: "COMPENSATION" | "TRANSACTION_APPROVAL" | "IMPROVEMENT_PROPOSAL" | "FLOW_ADJUSTMENT"; id: string; status: string; open: boolean;
  summary: string; href: string; requestedAt: string | null; decidedAt: string | null; decider: string | null; decisionReason: string | null;
};
export type FlowAdjustment = {
  id: string; layer: "INQUIRY" | "EFFECT"; changeKind: "REDUCE_TO_ONE_STEP" | "START_COPY_TEST"; variantTemplate: string | null;
  status: "PROPOSED" | "APPROVED" | "REJECTED" | "STALE"; requestedBy: string | null; requester: string; requesterNote: string | null;
  decider: string | null; decisionReason: string | null; decidedAt: string | null; createdAt: string;
  applied: { stepSettingVersion?: number; stepCount?: number; experimentId?: string; appliesTo?: string } | null;
};
export type FlowAdjustmentReview = {
  dataKind: "FAKE"; asOfAt: string; minimumAcceptedPerStep: number;
  inquiryRates: Array<FlowResults["inquiryRates"][number] & { sampleEnough: boolean }>;
  comparison?: Comparison; groups?: FlowResults["groups"];
  stepSetting: { version: number; stepCount: 1 | 2 }; open: FlowAdjustment | null; templates: Record<string, string>;
};
export type FlowSwitch = { flow_key: string; enabled: boolean; activated_at: string | null; control_percent: number; emergency_paused: boolean; row_version: number };
export type FlowEvaluation = { flowStatus: string; enrolledIds: string[]; missed: unknown; skippedReasons: Record<string, string> | string[] | null };
export type RecoveryResults = {
  name: string; dataKind: "FAKE"; window: string; groups: Record<"TREATMENT" | "CONTROL", Record<string, number>>; confirmationRateDifference: Comparison; asOfAt: string;
};
export type IssueSummary = {
  issueId: number; title: string; status: "CANDIDATE" | "CONFIRMED" | "REJECTED" | "CLOSED"; subjectType: string; attribute: string;
  sourceCount: number; customerCount: number; validEvidenceCount: number; hasNoEvidence: boolean; maxSeverity: string | null;
};
export type ProposalDecision = {
  decision: "APPROVED" | "REJECTED"; reason: string; ownerId?: string; primaryTarget?: string; secondaryTargets?: string[]; metricCode?: string;
  periodDays?: number; measureFrom?: string;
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
  RECOVERY_ENTERED: "관계 회복 시작", RECOVERY_BASIS_EXTENDED: "회복 근거 추가", RECOVERY_TASK_CREATED: "확인 작업 생김", RECOVERY_TASK_CLOSED: "확인 작업 끝남",
  COMPENSATION_REQUESTED: "보상 요청", COMPENSATION_DECIDED: "보상 결정", RECOVERY_CONFIRMED: "고객 해결 확인 응답", RECOVERY_WINDOW_CLOSED: "회복 관측 끝남",
  RESOLVED: "해결됨", NOT_RESOLVED: "아직 해결 안 됨", DONE: "완료", CANCELLED: "취소", REQUESTED: "승인 대기", EXECUTED: "실행됨(FAKE)",
  CONFIRMED_NO_ADDITIONAL_COMPLAINT: "해결 확인·후속 불만 없음", CONFIRMED_WITH_ADDITIONAL_COMPLAINT: "해결 확인·후속 불만 있음",
  UNCONFIRMED_WITH_ADDITIONAL_COMPLAINT: "해결 미확인·추가 불만 있음", UNCONFIRMED_NO_ADDITIONAL_COMPLAINT: "해결 미확인·추가 불만 없음",
  IN_PROGRESS: "진행 중", SNOOZED: "대기",
  CANDIDATE: "후보", CONFIRMED: "확정", REJECTED: "반려", CLOSED: "종결", DRAFT: "작성 중", APPROVED: "승인",
  PLANNED: "계획", MEASURING: "측정 중", COMPLETED: "완료", CANCELED: "취소",
  CAUTION_FLAG_SET: "주의 표시 등록", CAUTION_FLAG_REVIEWED: "주의 표시 재검토", CAUTION_FLAG_RELEASED: "주의 표시 해제",
};
export const taskLabel: Record<string, string> = {
  RECOVERY_CHECK: "회복 확인", SEVERE_REVIEW: "심각 의견 즉시 검토", NOT_READY_BY_WAIT_DEADLINE: "대기 기한까지 처리 준비 안 됨",
  MESSAGE_SKIPPED: "동의 없음·주의 표시(연락 확인 필요)", MESSAGE_EXPIRED: "안내 기한 지남(확인 필요)", CONFIRMED_HIGH_VOC: "직원이 확인한 심각한 의견",
  OPEN: "대기", IN_PROGRESS: "진행 중", DONE: "완료", CANCELLED: "취소",
};
export const compensationLabel: Record<string, string> = {
  COUPON: "쿠폰", GOODWILL_REFUND: "호의 환불", REQUESTED: "승인 대기", APPROVED: "승인됨", REJECTED: "기각",
  EXECUTED: "실행됨(FAKE)", COMPENSATION_LIMIT_NOT_CONFIGURED: "위임 한도 미설정", OWNER_APPROVAL_REQUIRED: "대표 승인 필요", EXECUTION_UNKNOWN: "실행 결과 미상", ACCEPTED: "제안 수락", MODIFIED: "제안 수정", MANUAL: "직접 지정",
};

/** 문구 A/B(설계서 2부 5장). 표본은 귀속 기간이 닫힌 고객만 세고, 열린 고객은 관측 중으로 따로 센다. */
export type ExperimentVariantCounts = {
  variant: "A" | "B"; assignedCustomers: number; closedCustomers: number; observingCustomers: number; conversions: number; conversionRate: number | null;
};
export type ExperimentObservation = {
  variants: ExperimentVariantCounts[]; final: boolean; kind: "WINNER_SIGNIFICANT" | "DEADLINE_OBSERVED" | "KEEP_DEFAULT" | "CONTINUE";
  winner: "A" | "B" | null; winProbabilityB: number | null; overlap: number | null; reason: string;
};
export type Experiment = {
  id: string; flowKey: string; status: "RUNNING" | "DECIDED"; defaultVariant: "A" | "B"; recruitDays: number; startedAt: string; recruitUntil: string;
  reason: string; dataKind: string; variants: { variant: "A" | "B"; templateKey: string; preview: string }[];
  observation?: ExperimentObservation;
  decision?: { kind: ExperimentObservation["kind"]; winner: "A" | "B" | null; templateKey: string | null; winProbabilityB: number | null; overlap: number | null;
    reason: string; decidedAt: string; observation: ExperimentObservation };
  currentDefault: { version: number; templateKey: string };
};
export type ExperimentList = {
  items: { id: string; status: "RUNNING" | "DECIDED"; startedAt: string; recruitUntil: string; decisionKind: string | null; winner: string | null }[];
  templates: Record<string, string>; currentDefault: { version: number; templateKey: string };
};

/** 상품 주기 조정 제안(설계서 2부 5장 "일수 조정"). 근거 칸은 계산 때 고정한 값. */
export type CycleProposalEvidence = {
  calcVersion: string; basisDate: string; windowFrom: string; windowUntil: string; timeZone: string; currentVersion: number; currentDays: number;
  historyFrom: string | null; lastCommerceSyncAt: string | null; customersWithInterval?: number; intervals?: number;
  excludedCanceledOrRefundedLines?: number; intervalsEndingInFlowWindow?: number; targetDays?: number; proposedDays?: number;
};
export type CycleProposal = {
  id: string; productId: string; productName: string; basisDate: string; calcVersion: string; baseVersion: number; currentDays: number; targetDays: number;
  proposedDays: number; evidence: CycleProposalEvidence; status: "PROPOSED" | "APPROVED" | "REJECTED" | "STALE"; proposedAt: string;
  decidedAt: string | null; decisionReason: string | null; approvedVersion: number | null;
};
export type CycleProposalOutcome = { status: string; proposalId: string | null; evidence: CycleProposalEvidence };

/** 흐름 기간 보고(부록 B-10). 분모는 기간 안 고객의 첫 진입, 결과는 최신 판정 판. 5명 미만 군은 상세 칸이 null(hidden). */
export type FlowPeriodGroup = {
  assigned: number; closed: number; observing: number; pendingJudgement: number; judged: number; targetPurchase: number | null; otherPurchase: number | null;
  inquiry: number | null; unsubscribe: number | null; observedRevenueWon: number | null; corrected: number | null; consentStopped: number; hidden: boolean;
  targetRate: number | null;
};
export type FlowPeriodReport = {
  flowKey: string; dataKind: string; timeZone: string; asOfAt: string; measurementWindow: string; denominator: string;
  basisPeriod: { from: string; to: string; startAt: string; endAt: string; meaning: string };
  groups: { TREATMENT: FlowPeriodGroup; CONTROL: FlowPeriodGroup };
  comparison: { status: "INSUFFICIENT_SAMPLE" | "INCREASE_OBSERVED" | "DECREASE_OBSERVED" | "NO_CLEAR_DIFFERENCE"; differencePoints?: number; ci95LowPoints?: number; ci95HighPoints?: number };
  corrections: { enrollmentId: string; group: string; revisions: { revision: number; reason: string; computedAt: string; targetPurchase: boolean; observedRevenueWon: number }[] }[];
  notes: string[];
};
