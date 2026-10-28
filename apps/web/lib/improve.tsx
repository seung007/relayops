"use client";

// 반복 문제 → 개선 제안 → 과제 → 결과 계보와 제안 결정. 반복 문제·승인함 화면이 함께 쓴다.
// 제안 결정은 서버가 본인 요청 승인·근거 없음·필수 칸 누락을 거절한다. 화면은 받은 거절 이유를 그대로 보인다.
import { FormEvent, useState } from "react";
import { crm, type DecisionContext, type IssueSummary, timelineLabel } from "@/lib/crm-api";
import type { ProposalView } from "@/lib/contracts";
import { roleLabel, useSession } from "@/lib/session";
import { InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

export const issueStatusLabel: Record<string, string> = { CANDIDATE: "후보", CONFIRMED: "확정", REJECTED: "반려", CLOSED: "종결" };
export const issuePill: Record<string, string> = { CANDIDATE: "butter", CONFIRMED: "rose", REJECTED: "", CLOSED: "mint" };
const subjectLabel: Record<string, string> = { PRODUCT: "상품", DELIVERY: "배송", SERVICE: "서비스", POLICY: "정책" };
export const metricLabel: Record<string, string> = {
  ISSUE_SOURCES_PER_1000_ORDERS: "주문 1000건당 문제 원천 수", PRODUCT_RETURN_RATE: "상품 반품률", ISSUE_SUPPORT_CASE_RATE: "문제 관련 상담 비율",
};
export const targetLabel: Record<string, string> = {
  PRODUCT: "상품", LOGISTICS: "배송·물류", SERVICE_PROCESS: "서비스 절차", SUPPORT_POLICY: "상담 정책", AI_EVALUATION: "AI 평가",
};
const driverLabel: Record<string, string> = {
  RETENTION: "유지", PURCHASE_FREQUENCY: "구매 빈도", AOV: "객단가", CONTRIBUTION_MARGIN: "공헌이익", SERVICE_COST: "상담 비용",
};

export function issueSubject(issue: IssueSummary): string {
  return subjectLabel[issue.subjectType] ?? "기타";
}

/** 계보 한 줄과 그 안의 제안 결정. from=ISSUE로 읽는다. */
export function IssueLineage({ issueId, onChanged }: { issueId: number; onChanged?: () => void }) {
  const lineage = useLoad(() => crm.lineage("ISSUE", String(issueId)), [issueId]);
  const proposals = useLoad(() => crm.issueProposals(issueId), [issueId]);
  if (lineage.loading && !lineage.data) return <Loading lines={2} />;
  if (lineage.error && !lineage.data) return <Problem error={lineage.error} retry={lineage.reload} />;
  const data = lineage.data!;
  const label = (code: string) => timelineLabel[code] ?? "기록";
  return (
    <div className="lineage-chain">
      <ol className="rule-list">
        <li><span className="pill sky">문의</span>흐름 메시지 뒤 직원이 이은 문의 {data.inquiries.length}건</li>
        <li><span className="pill lav">제안</span>{data.proposals.length ? data.proposals.map((proposal) => `제안 ${proposal.proposalId}(${label(proposal.status)})`).join(", ") : "아직 없음"}</li>
        <li><span className="pill mint">과제</span>{data.actions.length ? data.actions.map((action) => `과제 ${action.actionId}(${label(action.status)})`).join(", ") : "아직 없음"}</li>
        <li><span className="pill butter">결과</span>결과 기록 {data.outcomes.length}건 · 전후 비교만이에요</li>
      </ol>
      {data.masked && <p className="note muted">이 직책에는 상담 번호를 가려서 보여요.</p>}
      <div className="stack" style={{ marginTop: 10 }}>
        {(proposals.data?.items ?? []).filter((proposal) => proposal.status === "DRAFT").map((proposal) => (
          <ProposalDecision key={proposal.proposalId} proposal={proposal}
            onChanged={async () => { await Promise.all([lineage.reload(), proposals.reload()]); onChanged?.(); }} />
        ))}
      </div>
    </div>
  );
}

/** 작성 중 제안 하나의 승인 요청·결정. 담당자 목록 주소가 아직 없어 담당자는 결정하는 본인(팀장·기획자)만 고를 수 있다. */
/** 판단 기준 시각 입력값(브라우저 시각 기준 datetime-local)을 ISO 시각으로. 비우면 지금. */
export function asOfIso(local: string): string | undefined {
  return local ? new Date(local).toISOString() : undefined;
}

/**
 * 개선 제안 결정. 담당자는 서버가 받는 담당 역할 중 과제를 진행할 수 있는 사람에서 고른다(대표도 담당자를 정해 승인).
 * 자기가 승인 요청한 제안·회사가 기획자 승인을 끈 경우는 서버처럼 결정 버튼을 내지 않는다. 합성 회사만 과거 판단 기준 시각을 고를 수 있다.
 */
export function ProposalDecision({ proposal, onChanged }: { proposal: ProposalView; onChanged: () => Promise<void> }) {
  const { me, can } = useSession();
  const proposalId = proposal.proposalId;
  const context = useLoad<DecisionContext>(can("IMPROVEMENT_DECISION_CONTEXT") ? () => crm.decisionContext() : null, []);
  const [reason, setReason] = useState("");
  const [owner, setOwner] = useState("");
  const [target, setTarget] = useState("PRODUCT");
  const [metric, setMetric] = useState("ISSUE_SOURCES_PER_1000_ORDERS");
  const [days, setDays] = useState("28");
  // 측정 시작 기본값은 한국 날짜로 내일(보낼 때 +09:00 자정으로 바꿈). UTC 날짜로 계산하면 한국 0~9시에 오늘이 되어 서버가 거절한다
  const [from, setFrom] = useState(() => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Seoul" }).format(new Date(Date.now() + 86_400_000)));
  const [asOf, setAsOf] = useState("");
  const action = useAction();
  if (!can("PROPOSAL_DECIDE") && !can("PROPOSAL_REQUEST")) return null;
  const candidates = context.data?.ownerCandidates ?? [];
  const chosenOwner = owner || candidates.find((c) => c.userId === me?.user.id)?.userId || "";
  const mine = proposal.approvalRequestedBy != null && proposal.approvalRequestedBy === me?.user.id;

  async function decide(decision: "APPROVED" | "REJECTED") {
    const ok = await action.run(() => crm.decideProposal(proposalId, decision === "REJECTED" ? { decision, reason: reason.trim() } : {
      decision, reason: reason.trim(), ownerId: chosenOwner, primaryTarget: target, secondaryTargets: [], metricCode: metric,
      periodDays: Number(days), measureFrom: new Date(`${from}T00:00:00+09:00`).toISOString(),
    }, asOfIso(asOf)));
    if (ok) setReason("");
    await onChanged();
  }

  return (
    <article className="approval-item">
      <header><span className="pill lav">개선 제안</span><b>제안 {proposalId}</b><span className="pill">작성 중</span>
        {proposal.approvalRequested && <span className="pill butter">승인 요청됨</span>}</header>
      <div className="context-section">
        {can("PROPOSAL_REQUEST") && !proposal.approvalRequested && (
          <button className="btn small" disabled={action.busy} onClick={() => void action.run(async () => { await crm.requestProposalApproval(proposalId); await onChanged(); })}>승인 요청</button>
        )}
        {can("PROPOSAL_DECIDE") && mine && <p className="note">내가 승인 요청한 제안이라 다른 사람이 결정해요.</p>}
        {can("PROPOSAL_DECIDE") && !mine && (
          <div className="inline-panel" style={{ marginTop: 8 }} aria-label="개선 제안 결정">
            <label className="field grow">결정 사유<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>
            <label className="field">과제 담당<select value={chosenOwner} onChange={(event) => setOwner(event.target.value)}>
              <option value="">담당자 고르기</option>
              {candidates.map((c) => <option key={c.userId} value={c.userId}>{c.displayName} · {roleLabel[c.role] ?? "직원"}</option>)}
            </select></label>
            <label className="field">주 반영 대상<select value={target} onChange={(event) => setTarget(event.target.value)}>
              {Object.entries(targetLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select></label>
            <label className="field">지표<select value={metric} onChange={(event) => setMetric(event.target.value)}>
              {Object.entries(metricLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select></label>
            <label className="field">기간(일)<input type="number" min={28} max={90} value={days} onChange={(event) => setDays(event.target.value)} /></label>
            <label className="field">측정 시작<input type="date" value={from} onChange={(event) => setFrom(event.target.value)} /></label>
            {context.data?.syntheticData && (
              <label className="field">판단 기준 시각(합성 자료만, 비우면 지금)<input type="datetime-local" value={asOf} onChange={(event) => setAsOf(event.target.value)} /></label>
            )}
            <button className="btn small primary" disabled={action.busy || !reason.trim() || !chosenOwner} onClick={() => void decide("APPROVED")}>승인</button>
            <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void decide("REJECTED")}>기각</button>
          </div>
        )}
        <InlineProblem error={action.error ?? context.error} />
      </div>
    </article>
  );
}

/** 반복 문제에 개선 제안을 쓴다. 가설은 가설로만 남긴다(측정 전 성과로 쓰지 않음). */
export function ProposalForm({ issueId, onDone }: { issueId: number; onDone: () => void }) {
  const [form, setForm] = useState({ problem: "", scope: "", rootCauseHypothesis: "", proposedAction: "", businessImpactHypothesis: "" });
  const [drivers, setDrivers] = useState<string[]>(["RETENTION"]);
  const [metric, setMetric] = useState("ISSUE_SOURCES_PER_1000_ORDERS");
  const action = useAction();
  const set = (key: keyof typeof form) => (event: { target: { value: string } }) => setForm((current) => ({ ...current, [key]: event.target.value }));
  async function submit(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() => crm.propose(issueId, { ...form, ltvDrivers: drivers, metricCode: metric }));
    if (ok) onDone();
  }
  return (
    <form className="stack-form" onSubmit={submit}>
      <label className="field">문제<textarea required value={form.problem} onChange={set("problem")} /></label>
      <label className="field">범위<input required value={form.scope} onChange={set("scope")} /></label>
      <label className="field">원인 가설<textarea required value={form.rootCauseHypothesis} onChange={set("rootCauseHypothesis")} /></label>
      <label className="field">제안 조치<textarea required value={form.proposedAction} onChange={set("proposedAction")} /></label>
      <label className="field">사업 영향 가설<textarea required value={form.businessImpactHypothesis} onChange={set("businessImpactHypothesis")} /></label>
      <fieldset className="field"><legend>영향 요소</legend>
        <div className="chip-row" style={{ marginBottom: 0 }}>
          {Object.entries(driverLabel).map(([value, label]) => (
            <label key={value} className="check"><input type="checkbox" checked={drivers.includes(value)}
              onChange={(event) => setDrivers((current) => event.target.checked ? [...current, value] : current.filter((item) => item !== value))} />{label}</label>
          ))}
        </div>
      </fieldset>
      <label className="field">확인 지표<select value={metric} onChange={(event) => setMetric(event.target.value)}>
        {Object.entries(metricLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
      </select></label>
      <button className="btn small primary" disabled={action.busy || drivers.length === 0}>{action.busy ? "저장 중" : "제안 저장"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}
