import type {
  CustomerProfile, CustomerSearchItem, IngestionRun, LastRun, MemberView, Page, ReviewPage, SafetyFlag, SummaryView,
  ConsoleBootstrap, ConversationDetail, InquiryType, QueueKey, RejectionReasonCode,
  VocFilter, VocLabels, VocObservation, VocObservationPage, VocRun, VocSource, VocTaxonomyView,
  ActionView, DetectionResult, EvaluationCandidate, EvaluationSet, EvidenceItem, ImpactView, InboxItem, IssueEvidence, IssuePage, IssueView, ProposalContent,
  ProposalView, ReportView, ValueLatest, ValueSnapshot, CommentView, Recalculation, OutcomeView, LineageView, DraftRun,
} from "./contracts";

// 데모 콘솔의 작업자. 역할별 결정(ADR-038)을 화면에서 시연하려고 바꿀 수 있게 한다. 권한 검사는 Java가 한다.
let consoleActorId = 1;
export function setConsoleActor(id: number) { consoleActorId = id; }
// 왼쪽 메뉴를 옮겨도 고른 작업자를 유지한다(메뉴마다 팀장으로 되돌아가지 않게).
export function getConsoleActor() { return consoleActorId; }
const consoleHeaders = () => ({ "Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": String(consoleActorId) });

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
  vocTaxonomy: () => request<VocTaxonomyView>("/console/voc/taxonomy", { headers: consoleHeaders() }),
  vocObservations: (filter: VocFilter, page: number) => {
    const query = new URLSearchParams({ page: String(page), size: "30", includeDismissed: String(filter.includeDismissed) });
    if (filter.subjectType) query.set("subjectType", filter.subjectType);
    if (filter.polarity) query.set("polarity", filter.polarity);
    if (filter.origin) query.set("origin", filter.origin);
    return request<VocObservationPage>(`/console/voc/observations?${query}`, { headers: consoleHeaders() });
  },
  vocSource: (id: number) => request<VocSource>(`/console/voc/sources/${id}`, { headers: consoleHeaders() }),
  vocCollect: () => request<{ created: number; skippedDuplicates: number }>("/console/voc/collections", {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({}),
  }),
  vocExtract: (limit: number) => request<{ succeeded: number; partial: number; failed: number }>("/console/voc/extractions", {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ limit }),
  }),
  vocExtractSource: (id: number) => request<VocRun>(`/console/voc/sources/${id}/extractions`, { method: "POST", headers: consoleHeaders() }),
  vocRelabel: (id: number, labels: VocLabels, reason: string) => request<VocObservation>(`/console/voc/observations/${id}/corrections`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ type: "RELABEL", ...labels, reason }),
  }),
  vocRegrade: (id: number, severity: string | undefined, journeyStage: string | undefined, reason: string) =>
    request<VocObservation>(`/console/voc/observations/${id}/corrections`, {
      method: "POST", headers: consoleHeaders(), body: JSON.stringify({ type: "REGRADE", severity, journeyStage, reason }),
    }),
  vocDismiss: (id: number, reason: string) => request<VocObservation>(`/console/voc/observations/${id}/corrections`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ type: "DISMISS", reason }),
  }),
  vocAdd: (sourceId: number, spanStart: number, spanEnd: number, labels: VocLabels, reason: string) =>
    request<VocObservation>(`/console/voc/sources/${sourceId}/observations`, {
      method: "POST", headers: consoleHeaders(), body: JSON.stringify({ spanStart, spanEnd, ...labels, reason }),
    }),
  // MVP 2~3 단계 1·2 (CONTRACTS 10.2)
  members: () => request<MemberView[]>("/console/members", { headers: consoleHeaders() }),
  customers: (q: string) => request<Page<CustomerSearchItem>>(`/console/customers?q=${encodeURIComponent(q)}`, { headers: consoleHeaders() }),
  profile: (id: number) => request<CustomerProfile>(`/console/customers/${id}/profile`, { headers: consoleHeaders() }),
  summary: (id: number) => request<SummaryView>(`/console/customers/${id}/summary`, { headers: consoleHeaders() }),
  makeSummary: (id: number, asOf: string) => request<{ runId: number; status: string; failureReason?: string }>(`/console/customers/${id}/summary-runs`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ asOf }),
  }),
  identityReviews: (status: "PENDING" | "DECIDED") => request<ReviewPage>(`/console/identity/reviews?status=${status}&size=50`, { headers: consoleHeaders() }),
  decideIdentity: (recordId: number, decision: "SAME_CUSTOMER" | "SEPARATE", targetCustomerId: number | undefined, reason: string) =>
    request(`/console/identity/reviews/records/${recordId}/decision`, {
      method: "POST", headers: consoleHeaders(), body: JSON.stringify({ decision, targetCustomerId, reason }),
    }),
  ingestions: () => request<Page<IngestionRun> & { inputCount: number; lastRun: LastRun }>("/console/cdp/ingestions?size=50", { headers: consoleHeaders() }),
  safetyFlags: () => request<Page<SafetyFlag>>("/console/voc/safety-flags?size=200", { headers: consoleHeaders() }),
  decideSafety: (id: number, decision: "ADDED_OBSERVATION" | "NOT_A_SAFETY_ISSUE", reason: string) =>
    request(`/console/voc/safety-flags/${id}/decision`, { method: "POST", headers: consoleHeaders(), body: JSON.stringify({ decision, reason }) }),
  // MVP 2~3 단계 3~5b (CONTRACTS 10.2)
  issues: (status: "OPEN" | "ALL") => request<IssuePage>(`/console/issues?status=${status}&size=50`, { headers: consoleHeaders() }),
  issue: (id: number) => request<IssueView>(`/console/issues/${id}`, { headers: consoleHeaders() }),
  issueEvidence: (id: number) => request<{ items: IssueEvidence[] }>(`/console/issues/${id}/evidence`, { headers: consoleHeaders() }),
  detect: (asOf: string, preview: boolean) => request<DetectionResult>("/console/issues/detections", {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ asOf, preview }),
  }),
  decideIssue: (id: number, decision: "CONFIRMED" | "REJECTED" | "CLOSED", reason: string, decidedAsOf: string) =>
    request<IssueView>(`/console/issues/${id}/decision`, { method: "POST", headers: consoleHeaders(), body: JSON.stringify({ decision, reason, decidedAsOf }) }),
  impacts: (issueId: number) => request<{ items: ImpactView[] }>(`/console/issues/${issueId}/impacts`, { headers: consoleHeaders() }),
  makeImpact: (issueId: number, body: { asOf: string; drivers: string[]; expectedEffect: string; verificationMetricCode: string }) =>
    request<ImpactView>(`/console/issues/${issueId}/impacts`, { method: "POST", headers: consoleHeaders(), body: JSON.stringify(body) }),
  proposals: (issueId: number) => request<{ items: ProposalView[] }>(`/console/issues/${issueId}/proposals`, { headers: consoleHeaders() }),
  proposal: (id: number) => request<ProposalView>(`/console/proposals/${id}`, { headers: consoleHeaders() }),
  propose: (issueId: number, content: ProposalContent, impactAnalysisId?: number, supersedesProposalId?: number) =>
    request<ProposalView>(`/console/issues/${issueId}/proposals`, {
      method: "POST", headers: consoleHeaders(), body: JSON.stringify({ ...content, impactAnalysisId, supersedesProposalId }),
    }),
  revise: (id: number, content: ProposalContent, impactAnalysisId?: number) => request<ProposalView>(`/console/proposals/${id}/revisions`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ ...content, impactAnalysisId }),
  }),
  requestApproval: (id: number) => request<ProposalView>(`/console/proposals/${id}/approval-requests`, { method: "POST", headers: consoleHeaders() }),
  decideProposal: (id: number, body: Record<string, unknown>) => request<ProposalView>(`/console/proposals/${id}/decision`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify(body),
  }),
  report: (id: number) => request<ReportView>(`/console/proposals/${id}/report`, { headers: consoleHeaders() }),
  deliver: (id: number, targets: string[], format: "IN_APP" | "EXPORT") => request(`/console/proposals/${id}/report-deliveries`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ targets, format }),
  }),
  inbox: (target: string) => request<{ items: InboxItem[] }>(`/console/report-inbox?target=${target}`, { headers: consoleHeaders() }),
  actions: (includeDone: boolean) => request<{ items: ActionView[] }>(`/console/improvement-actions?includeDone=${includeDone}`, { headers: consoleHeaders() }),
  actionStatus: (id: number, status: string, reason?: string) => request<ActionView>(`/console/improvement-actions/${id}/status`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ status, reason }),
  }),
  reviewStage: () => request<{ stage: number; thresholds: Record<string, unknown> }>("/console/settings/report-review-stage", { headers: consoleHeaders() }),
  changeReviewStage: (stage: number, reason: string) => request("/console/settings/report-review-stage", {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ stage, reason }),
  }),
  valueLatest: () => request<ValueLatest>("/console/customer-values/runs/latest", { headers: consoleHeaders() }),
  valueRun: (asOf: string) => request<{ runId: number }>("/console/customer-values/runs", { method: "POST", headers: consoleHeaders(), body: JSON.stringify({ asOf }) }),
  valueSnapshots: (runId: number) => request<{ items: ValueSnapshot[]; total: number }>(`/console/customer-values/runs/${runId}/snapshots?size=50`, { headers: consoleHeaders() }),
  evidenceItems: () => request<{ items: EvidenceItem[] }>("/console/evidence-items", { headers: consoleHeaders() }),
  addEvidence: (body: Record<string, unknown>) => request<EvidenceItem>("/console/evidence-items", { method: "POST", headers: consoleHeaders(), body: JSON.stringify(body) }),
  evaluationCandidates: (status?: "DECIDED") => request<{ items: EvaluationCandidate[]; total: number }>(`/console/evaluation-candidates${status ? `?status=${status}` : ""}`, { headers: consoleHeaders() }),
  decideCandidate: (id: number, decision: "APPROVED" | "REJECTED", reason?: string) => request(`/console/evaluation-candidates/${id}/decision`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ decision, reason: reason || undefined }),
  }),
  evaluationSets: () => request<{ items: EvaluationSet[] }>("/console/evaluation-sets", { headers: consoleHeaders() }),
  createEvaluationSet: (label: string) => request<{ label: string; itemCount: number }>("/console/evaluation-sets", { method: "POST", headers: consoleHeaders(), body: JSON.stringify({ label }) }),
  exportEvaluationSet: (label: string) => request<unknown[]>(`/console/evaluation-sets/${encodeURIComponent(label)}/export`, { headers: consoleHeaders() }),
  comments: (targetType: string, targetId: number) => request<{ items: CommentView[] }>(`/console/comments?targetType=${targetType}&targetId=${targetId}`, { headers: consoleHeaders() }),
  addComment: (targetType: string, targetId: number, body: string, onBehalfOfTarget?: string) => request<CommentView>("/console/comments", {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ targetType, targetId, body, onBehalfOfTarget: onBehalfOfTarget || undefined }),
  }),
  recalculate: (runId: number) => request<Recalculation>(`/console/issues/detections/${runId}/recalculations`, { method: "POST", headers: consoleHeaders() }),
  makeDraft: (issueId: number) => request<ProposalView & { status: string; failureReason?: string }>(`/console/issues/${issueId}/proposal-drafts`, { method: "POST", headers: consoleHeaders() }),
  draftRuns: (issueId: number) => request<{ items: DraftRun[] }>(`/console/issues/${issueId}/proposal-drafts`, { headers: consoleHeaders() }),
  outcome: (actionId: number) => request<OutcomeView | { state: "NONE" }>(`/console/improvement-actions/${actionId}/outcome`, { headers: consoleHeaders() }),
  recordOutcome: (actionId: number, asOf: string, externalFactors: string, limitations: string) => request<OutcomeView>(`/console/improvement-actions/${actionId}/outcome`, {
    method: "POST", headers: consoleHeaders(), body: JSON.stringify({ asOf, externalFactors, limitations }),
  }),
  lineage: (from: "OUTCOME" | "ISSUE" | "SOURCE_RECORD", id: number) => request<LineageView>(`/console/lineage?from=${from}&id=${id}`, { headers: consoleHeaders() }),
};
