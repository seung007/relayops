"use client";

// 반복 문제: 고객 의견·문의에서 모인 같은 문제를 확정·반려하고, 개선 제안 → 과제 → 결과까지 계보로 따라간다.
import { FormEvent, useState } from "react";
import { crm, type IssueDetection, type IssueSummary } from "@/lib/crm-api";
import type { ActionView, ReportView } from "@/lib/contracts";
import { formatDate } from "@/lib/shell";
import { asOfIso, IssueLineage, issuePill, issueStatusLabel, issueSubject, metricLabel, ProposalForm, targetLabel } from "@/lib/improve";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Empty, Forbidden, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

export default function IssuesPage() {
  const { can } = useSession();
  const [status, setStatus] = useState<"OPEN" | "ALL">("OPEN");
  const [picked, setPicked] = useState<number | null>(null);
  const list = useLoad(can("ISSUE_READ") ? () => crm.issues(status) : null, [status]);
  if (!can("ISSUE_READ")) return <div className="page"><PageHead crumb="반복 문제" title="반복 문제" /><Forbidden /></div>;
  const items = list.data?.items ?? [];
  const current = items.find((issue) => issue.issueId === picked) ?? null;

  return (
    <div className="page">
      <PageHead crumb="반복 문제" title="같은 불편이 반복되는 곳"
        desc="여러 고객이 같은 문제를 말하면 후보로 모여요. 근거를 보고 확정하거나 반려하고, 개선 제안과 과제로 이어 가요." />
      {can("ISSUE_DETECT") && <DetectionCard onDone={list.reload} />}
      <div className="grid-2 issues-grid">
        <section className="card rise">
          <div className="card-head">
            <h2>문제 목록</h2>
            <div className="tabs inline-tabs" role="tablist" aria-label="상태">
              <button role="tab" aria-selected={status === "OPEN"} onClick={() => setStatus("OPEN")}>열린 문제</button>
              <button role="tab" aria-selected={status === "ALL"} onClick={() => setStatus("ALL")}>전체</button>
            </div>
          </div>
          {list.loading && !list.data ? <Loading lines={4} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
            !items.length ? <Empty title="모인 반복 문제가 없어요" mascot={false} /> : (
              <div className="rows">
                {items.map((issue) => (
                  <button key={issue.issueId} className={`row row-button ${picked === issue.issueId ? "picked" : ""}`} aria-pressed={picked === issue.issueId}
                    onClick={() => setPicked(issue.issueId)}>
                    <span><span className="name">{issue.title}</span><span className="meta" style={{ display: "block" }}>{issueSubject(issue)}</span></span>
                    <span className="meta num">원천 {issue.sourceCount} · 고객 {issue.customerCount}</span>
                    <span className="meta">{issue.hasNoEvidence ? "유효 근거 없음" : `유효 근거 ${issue.validEvidenceCount}`}</span>
                    <span className={`pill ${issuePill[issue.status] ?? ""}`}>{issueStatusLabel[issue.status] ?? "기타"}</span>
                  </button>
                ))}
              </div>
            )}
        </section>
        <aside className="stack">
          {current ? <IssueDetail key={current.issueId} issue={current} onChanged={list.reload} /> : (
            <section className="card rise"><Empty title="왼쪽에서 문제를 고르세요" mascot={false}>근거와 개선 계보를 여기에 보여 줘요.</Empty></section>
          )}
        </aside>
      </div>
      {can("IMPROVEMENT_READ") && <ActionList />}
    </div>
  );
}

function IssueDetail({ issue, onChanged }: { issue: IssueSummary; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const [reason, setReason] = useState("");
  const [asOf, setAsOf] = useState("");
  const [writing, setWriting] = useState(false);
  const [version, setVersion] = useState(0);
  const action = useAction();
  // 합성 회사만 지난 결정 기준 시각을 고른다(마지막 근거 이후·지금 이전만 서버가 받음)
  const context = useLoad(can("IMPROVEMENT_DECISION_CONTEXT") ? () => crm.decisionContext() : null, []);
  async function decide(decision: "CONFIRMED" | "REJECTED" | "CLOSED") {
    const ok = await action.run(() => crm.decideIssue(String(issue.issueId), decision, reason.trim(), asOfIso(asOf)));
    if (ok) setReason("");
    await onChanged();
  }
  const open = issue.status === "CANDIDATE" || issue.status === "CONFIRMED";
  return (
    <section className="card tint-lav rise">
      <div className="k">반복 문제 {issue.issueId}</div>
      <h2 style={{ margin: "4px 0 0", fontSize: 18 }}>{issue.title}</h2>
      <p className="note">{issueSubject(issue)} · 원천 {issue.sourceCount}건 · 고객 {issue.customerCount}명 · {issue.hasNoEvidence ? "유효 근거 없음(확정 불가)" : `유효 근거 ${issue.validEvidenceCount}건`}</p>
      {can("ISSUE_DECIDE") && open && (
        <div className="inline-panel" style={{ marginTop: 10 }}>
          <label className="field grow">결정 사유<input value={reason} onChange={(event) => setReason(event.target.value)} placeholder="반려·종결은 사유가 필요해요" /></label>
          {context.data?.syntheticData && (
            <label className="field">결정 기준 시각(합성 자료만, 비우면 지금)<input type="datetime-local" value={asOf} onChange={(event) => setAsOf(event.target.value)} /></label>
          )}
          {issue.status === "CANDIDATE" && <button className="btn small primary" disabled={action.busy || issue.hasNoEvidence} onClick={() => void decide("CONFIRMED")}>확정</button>}
          {issue.status === "CANDIDATE" && <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void decide("REJECTED")}>반려</button>}
          {issue.status === "CONFIRMED" && <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void decide("CLOSED")}>종결</button>}
        </div>
      )}
      <InlineProblem error={action.error} />
      {can("ISSUE_DECIDE") && open && <InquiryLinkForm issueId={issue.issueId} onDone={async () => { setVersion((n) => n + 1); await onChanged(); }} />}
      {can("IMPROVEMENT_READ") && <ProposalList key={`p${version}`} issueId={issue.issueId} />}
      <h3 className="sub-head">개선 계보</h3>
      {can("PROPOSAL_WRITE") && issue.status === "CANDIDATE" && <p className="note">개선 제안은 문제를 확정한 뒤에 쓸 수 있어요.</p>}
      {can("LINEAGE_READ") ? <IssueLineage key={version} issueId={issue.issueId} onChanged={() => void onChanged()} /> : <p className="note">이 직책에는 계보를 보여 주지 않아요.</p>}
      {can("PROPOSAL_WRITE") && issue.status === "CONFIRMED" && (
        <div style={{ marginTop: 12 }}>
          {!writing ? <button className="btn small" onClick={() => setWriting(true)}>개선 제안 쓰기</button>
            : <ProposalForm issueId={issue.issueId} onDone={() => { setWriting(false); setVersion((n) => n + 1); }} />}
        </div>
      )}
    </section>
  );
}

/** 흐름 메시지와 이어진 상담(상담 작업대에서 직원이 확인한 것)만 근거로 이을 수 있다. 서버가 회사·연결 여부·문제 상태를 다시 확인한다. */
function InquiryLinkForm({ issueId, onDone }: { issueId: number; onDone: () => Promise<void> }) {
  const [conversation, setConversation] = useState("");
  const [reason, setReason] = useState("");
  const [done, setDone] = useState<string | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    setDone(null);
    if (await action.run(() => crm.linkIssueInquiry(String(issueId), conversation, reason.trim()))) {
      setDone(`상담 ${conversation}을 근거로 이었어요`);
      setConversation("");
      setReason("");
      await onDone();
    }
  }
  return (
    <form className="inline-panel" onSubmit={submit} aria-label="문의 근거 잇기" style={{ marginTop: 10 }}>
      <label className="field">상담 번호<input inputMode="numeric" required value={conversation} onChange={(e) => setConversation(e.target.value.replace(/[^0-9]/g, ""))} /></label>
      <label className="field grow">같은 문제라고 본 이유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !conversation || !reason.trim()}>{action.busy ? "잇는 중" : "문의 근거 잇기"}</button>
      {done && <p className="note" role="status" style={{ flexBasis: "100%" }}>{done}</p>}
      <InlineProblem error={action.error} />
    </form>
  );
}

/**
 * 반복 문제 탐지(기존 탐지 규칙·기간·원천·중복 처리 그대로). 판단 기준 시각은 지금 이전만 되고, 미리 보기는 저장하지 않는다.
 * 지난 저장보다 이른 시각이면 서버가 미리 보기로만 돌려준다.
 */
function DetectionCard({ onDone }: { onDone: () => Promise<void> }) {
  const [asOf, setAsOf] = useState("");
  const [preview, setPreview] = useState(true);
  const [result, setResult] = useState<IssueDetection | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    setResult(null);
    if (await action.run(async () => setResult(await crm.detectIssues(asOfIso(asOf) ?? new Date().toISOString(), preview)))) await onDone();
  }
  const items = (result?.items ?? []) as Array<{ subjectType?: string; attribute?: string; rules?: string[]; sourceCount?: number; customerCount?: number; issueId?: number; created?: boolean }>;
  return (
    <section className="card rise" aria-label="반복 문제 탐지">
      <div className="card-head"><h2>반복 문제 탐지</h2><span className="sub">고객 의견·문의 근거로 같은 문제를 모아 후보로 올려요</span></div>
      <form className="inline-panel" onSubmit={submit}>
        <label className="field">판단 기준 시각(비우면 지금)<input type="datetime-local" value={asOf} onChange={(e) => setAsOf(e.target.value)} /></label>
        <label className="check"><input type="checkbox" checked={preview} onChange={(e) => setPreview(e.target.checked)} />미리 보기(저장 안 함)</label>
        <button className="btn small primary" disabled={action.busy}>{action.busy ? "탐지 중" : preview ? "미리 보기" : "탐지하고 저장"}</button>
      </form>
      {result && (
        <div role="status">
          <p className="note">기준 {result.asOf} · {result.preview ? (result.previewReason ? "지난 저장보다 이른 시각이라 미리 보기만" : "미리 보기(저장 안 함)") : "저장함"} · 걸린 문제 {items.length}건</p>
          {items.length > 0 && (
            <ul className="rule-list">
              {items.map((hit, index) => (
                <li key={index}>{hit.subjectType} · {hit.attribute} · 원천 {hit.sourceCount} · 고객 {hit.customerCount}
                  {hit.issueId !== undefined ? ` · 문제 ${hit.issueId}${hit.created ? "(새 후보)" : "(기존 문제에 근거 추가)"}` : ""}</li>
              ))}
            </ul>
          )}
        </div>
      )}
      <InlineProblem error={action.error} />
    </section>
  );
}

const proposalStatus: Record<string, string> = { DRAFT: "작성 중", APPROVED: "승인", REJECTED: "기각" };

function ProposalList({ issueId }: { issueId: number }) {
  const list = useLoad(() => crm.issueProposals(issueId), [issueId]);
  if (list.loading && !list.data) return <Loading lines={1} />;
  if (list.error && !list.data) return <Problem error={list.error} retry={list.reload} />;
  const items = list.data?.items ?? [];
  return (
    <>
      <h3 className="sub-head">개선 제안</h3>
      {!items.length ? <p className="note">아직 제안이 없어요.</p> : (
        <ul className="rule-list">
          {items.map((p) => <li key={p.proposalId}><span className={`pill ${p.status === "APPROVED" ? "mint" : p.status === "REJECTED" ? "" : "lav"}`}>{proposalStatus[p.status] ?? "상태"}</span>
            제안 {p.proposalId} · {p.problem}{p.approvalRequested && p.status === "DRAFT" ? " · 승인 요청됨" : ""}</li>)}
        </ul>
      )}
    </>
  );
}

const actionStatus: Record<string, string> = { PLANNED: "계획", IN_PROGRESS: "진행 중", MEASURING: "측정 중", COMPLETED: "완료", CANCELED: "취소" };
const nextStatus: Record<string, string[]> = { PLANNED: ["IN_PROGRESS", "CANCELED"], IN_PROGRESS: ["MEASURING", "CANCELED"], MEASURING: ["COMPLETED", "CANCELED"] };

function ActionList() {
  const [includeDone, setIncludeDone] = useState(false);
  const list = useLoad(() => crm.improvementActions(includeDone), [includeDone]);
  const items = list.data?.items ?? [];
  return (
    <section className="card rise" style={{ marginTop: 20 }}>
      <div className="card-head">
        <h2>개선 과제</h2><span className="sub">승인된 제안이 담당 실행으로 이어진 것</span>
        <label className="check" style={{ marginLeft: "auto" }}><input type="checkbox" checked={includeDone} onChange={(e) => setIncludeDone(e.target.checked)} />완료·취소 포함</label>
      </div>
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !items.length ? <Empty title="개선 과제가 없어요" mascot={false} /> : (
          <div className="stack">{items.map((a) => <ActionRow key={a.actionId} action={a} onChanged={list.reload} />)}</div>
        )}
    </section>
  );
}

function ActionRow({ action, onChanged }: { action: ActionView; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const [status, setStatus] = useState((nextStatus[action.status] ?? [])[0] ?? "");
  const [reason, setReason] = useState("");
  const change = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await change.run(() => crm.actionStatus(action.actionId, status, reason.trim()))) { setReason(""); await onChanged(); }
  }
  return (
    <article className="approval-item">
      <header><span className="pill mint">과제 {action.actionId}</span><b>{action.issueTitle ?? action.problem ?? "개선 과제"}</b>
        <span className="pill">{actionStatus[action.status] ?? "상태"}</span></header>
      <div className="context-section">
        <p className="note" style={{ marginTop: 0 }}>측정 {formatDate(action.measureFrom)}부터 {action.periodDays}일 · 지표 {action.metricCode}</p>
        {can("IMPROVEMENT_ACTION_WRITE") && (nextStatus[action.status] ?? []).length > 0 && (
          <form className="inline-panel" onSubmit={submit}>
            <label className="field">다음 상태<select value={status} onChange={(e) => setStatus(e.target.value)}>
              {(nextStatus[action.status] ?? []).map((s) => <option key={s} value={s}>{actionStatus[s]}</option>)}
            </select></label>
            <label className="field grow">사유<input required value={reason} onChange={(e) => setReason(e.target.value)} /></label>
            <button className="btn small" disabled={change.busy || !reason.trim()}>{change.busy ? "바꾸는 중" : "상태 바꾸기"}</button>
          </form>
        )}
        <InlineProblem error={change.error} />
        {can("IMPROVEMENT_ACTION_WRITE") && action.status === "MEASURING" && <OutcomeForm actionId={action.actionId} onDone={onChanged} />}
        {can("IMPROVEMENT_REPORT_READ") && <ReportToggle proposalId={action.proposalId} />}
      </div>
    </article>
  );
}

/**
 * 측정 중 과제의 결과 기록(전후 비교). 외부 요인·한계를 함께 남기고, 기록이 있어야 완료로 바꿀 수 있다. 측정 끝 + 성숙 기간 전이면 서버가 거절한다.
 * 합성 회사만 지난 기록 시각을 고를 수 있다(과거 자료로 결과 단계를 재현할 때).
 */
function OutcomeForm({ actionId, onDone }: { actionId: number; onDone: () => Promise<void> }) {
  const { can } = useSession();
  const context = useLoad(can("IMPROVEMENT_DECISION_CONTEXT") ? () => crm.decisionContext() : null, []);
  const [asOf, setAsOf] = useState("");
  const [factors, setFactors] = useState("");
  const [limits, setLimits] = useState("");
  const [done, setDone] = useState<string | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    setDone(null);
    let synthetic = false;
    const ok = await action.run(async () => {
      synthetic = Boolean((await crm.recordActionOutcome(actionId, { asOf: asOfIso(asOf) ?? new Date().toISOString(), externalFactors: factors.trim(),
        limitations: limits.trim() })).syntheticData);
    });
    if (ok) { setDone(synthetic ? "결과를 기록했어요(합성 자료 결과)" : "결과를 기록했어요"); await onDone(); }
  }
  return (
    <form className="inline-panel" onSubmit={submit} aria-label="과제 결과 기록">
      {context.data?.syntheticData && (
        <label className="field">기록 기준 시각(합성 자료만, 비우면 지금)<input type="datetime-local" value={asOf} onChange={(e) => setAsOf(e.target.value)} /></label>
      )}
      <label className="field grow">외부 요인<input required maxLength={300} value={factors} onChange={(e) => setFactors(e.target.value)} /></label>
      <label className="field grow">한계<input required maxLength={300} value={limits} onChange={(e) => setLimits(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !factors.trim() || !limits.trim()}>{action.busy ? "기록 중" : "결과 기록"}</button>
      {done && <p className="note" role="status" style={{ flexBasis: "100%" }}>{done}</p>}
      <InlineProblem error={action.error} />
    </form>
  );
}

/** 승인된 제안의 보고서(기존 보고서 내용 그대로). 전후 비교는 원인 효과가 아니고, 합성 자료면 그렇게 표시한다. */
function ReportToggle({ proposalId }: { proposalId: number }) {
  const [open, setOpen] = useState(false);
  return (
    <div style={{ marginTop: 8 }}>
      <button className="btn small" onClick={() => setOpen((v) => !v)}>{open ? "보고서 닫기" : "보고서 보기"}</button>
      {open && <ReportCard proposalId={proposalId} />}
    </div>
  );
}

function ReportCard({ proposalId }: { proposalId: number }) {
  const report = useLoad<ReportView>(() => crm.proposalReport(proposalId), [proposalId]);
  if (report.loading && !report.data) return <Loading lines={3} />;
  if (report.error && !report.data) return <Problem error={report.error} retry={report.reload} />;
  const r = report.data!;
  return (
    <section className="card tint-mint" aria-label="개선 보고서" style={{ marginTop: 8 }}>
      <div className="k">개선 보고서 · 제안 {r.proposalId} {r.revisionNumber}판{r.syntheticData && <span className="pill dev" style={{ marginLeft: 8 }}>합성 데이터</span>}</div>
      <h3 style={{ margin: "4px 0" }}>{r.title}</h3>
      <p className="note">승인 {r.approvedBy} · {formatDate(r.approvedAt)} · 담당 {r.decision.owner} · 주 반영 {targetLabel[r.decision.primaryTarget] ?? r.decision.primaryTarget}</p>
      <p className="note">근거 원천 {r.observed.sourceCount}건{r.observed.from ? ` (${formatDate(r.observed.from)} ~ ${r.observed.to ? formatDate(r.observed.to) : ""})` : ""}</p>
      <p className="note">원인 가설: {r.hypothesis}</p>
      <p className="note">개선 조치: {r.proposedAction}</p>
      <p className="note">지표 {metricLabel[r.metric.code] ?? r.metric.code} · 기준 {formatDate(r.metric.baseline.from)}~{formatDate(r.metric.baseline.to)} · 측정 {formatDate(r.metric.measurement.from)}~{formatDate(r.metric.measurement.to)} · 성숙 {r.metric.maturationDays}일</p>
      {r.excerpts.length > 0 && (
        <ul className="rule-list">{r.excerpts.map((e) => <li key={e.observationId}>{e.masked ? "(가림) " : ""}{e.quote}{e.correctedAfterApproval ? " · 승인 뒤 교정됨" : ""}</li>)}</ul>
      )}
      <p className="note muted">{r.comparison.fixedNote}</p>
    </section>
  );
}
