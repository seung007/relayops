"use client";

import { AlertTriangle, FileText, Printer, RefreshCw } from "lucide-react";
import { FormEvent, useCallback, useEffect, useState } from "react";
import { api, getConsoleActor, setConsoleActor } from "@/lib/api";
import type {
  CommentView, DraftRun, EvaluationCandidate, EvaluationSet, LineageView, OutcomeView, ActionView, DetectionResult, EvidenceItem, ImpactView, InboxItem, IssueEvidence, IssuePage, IssueView, MemberView,
  ProposalContent, ProposalView, ReportView, ValueLatest, ValueSnapshot,
} from "@/lib/contracts";
import { ltvDriverLabel, memberLabel, metricLabel, segmentLabel, severityLabel, sourceTypeLabel, targetLabel } from "@/lib/contracts";
import { useNames } from "./voc-view";

// MVP 2~3 단계 3~5b 콘솔 화면 (설계 v6 D53, 출력물 설계 S3~S7·5절, CONTRACTS 10.8.1·10.8.2).
// 권한은 Java가 검사한다. 버튼은 편의로만 숨기고 403은 오류 막대로 보인다(출력물 설계 1.4).
export type ImproveMode = "issues" | "actions";
type IssueTab = "list" | "value";
type ActionTab = "actions" | "inbox" | "evidence" | "evaluation" | "stage";

const statusLabel: Record<string, string> = {
  CANDIDATE: "후보", CONFIRMED: "확정", REJECTED: "반려", CLOSED: "종결",
  DRAFT: "초안", APPROVED: "승인", PLANNED: "계획", IN_PROGRESS: "진행 중", MEASURING: "측정 중", COMPLETED: "완료", CANCELED: "취소",
};
const ruleLabel: Record<string, string> = { REPEAT: "반복", SURGE: "급증", HIGH_SEVERITY: "고위험" };
const nextAction: Record<string, string[]> = { PLANNED: ["IN_PROGRESS", "CANCELED"], IN_PROGRESS: ["MEASURING", "CANCELED"], MEASURING: ["COMPLETED", "CANCELED"] };
const drivers = Object.keys(ltvDriverLabel);
const metrics = Object.keys(metricLabel);
const targets = Object.keys(targetLabel);

function when(value?: string | null) {
  if (!value) return "";
  return new Intl.DateTimeFormat("ko-KR", { dateStyle: "medium", timeStyle: "short", timeZone: "Asia/Seoul" }).format(new Date(value));
}
function day(value?: string | null) {
  if (!value) return "";
  return new Intl.DateTimeFormat("ko-KR", { dateStyle: "medium", timeZone: "Asia/Seoul" }).format(new Date(value));
}
function won(value?: number | null) {
  return value === null || value === undefined ? "알 수 없음" : `${value.toLocaleString("ko-KR")}원`;
}
/** 날짜 입력값(YYYY-MM-DD)을 그날 서울 23:59로. 비었거나 아직 오지 않은 시각이면 지금(asOf는 미래일 수 없음) */
function asOfOf(date: string) {
  const end = date ? new Date(`${date}T23:59:00+09:00`) : new Date();
  return (end.getTime() > Date.now() ? new Date() : end).toISOString();
}
const nowDate = () => new Date(Date.now() + 9 * 3600 * 1000).toISOString().slice(0, 10);

type OnError = (message: string) => void;

function useLoad<T>(loader: () => Promise<T>, onError: OnError): [T | null, () => Promise<void>] {
  const [value, setValue] = useState<T | null>(null);
  const load = useCallback(async () => {
    try { setValue(await loader()); } catch (e) { onError((e as Error).message); setValue(null); }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [onError]);
  useEffect(() => { void load(); }, [load]);
  return [value, load];
}

// ---------------- S3 반복 문제 ----------------

function DetectionBar({ onDone, onError }: { onDone: (r: DetectionResult) => void; onError: OnError }) {
  const [date, setDate] = useState(nowDate());
  const [preview, setPreview] = useState(false);
  async function run(event: FormEvent) {
    event.preventDefault();
    try { onDone(await api.detect(asOfOf(date), preview)); } catch (e) { onError((e as Error).message); }
  }
  return <form className="intel-bar inline-form" onSubmit={run}>
    <label>기준 시각<input aria-label="탐지 기준일" type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
    <label><input type="checkbox" checked={preview} onChange={e => setPreview(e.target.checked)} />미리보기(저장 안 함)</label>
    <button type="submit">탐지 실행</button>
  </form>;
}

function IssueList({ selected, setSelected, onError }: { selected?: number; setSelected: (id: number) => void; onError: OnError }) {
  const [all, setAll] = useState(false);
  const [page, setPage] = useState<IssuePage | null>(null);
  const [notice, setNotice] = useState("");
  const load = useCallback(async () => {
    try { setPage(await api.issues(all ? "ALL" : "OPEN")); } catch (e) { onError((e as Error).message); setPage(null); }
  }, [all, onError]);
  useEffect(() => { void load(); }, [load]);
  function detected(r: DetectionResult) {
    setNotice(r.preview
      ? `미리보기(저장 안 됨${r.previewReason ? " · 마지막 저장 기준보다 이른 기준 시각" : ""}) · 후보 ${r.items.length}건`
      : `기준 ${day(r.asOf)} 탐지 · 후보 ${r.items.length}건(새 Issue ${r.items.filter(i => i.created).length}건)`);
    void load();
  }
  return <aside className="voc-list">
    <DetectionBar onDone={detected} onError={onError} />
    {notice && <p className="muted pad">{notice}</p>}
    <div className="filter-chips pad">
      <button className={!all ? "active" : ""} onClick={() => setAll(false)}>열린 Issue</button>
      <button className={all ? "active" : ""} onClick={() => setAll(true)}>전체</button>
      <button onClick={load} title="새로고침"><RefreshCw size={14} /></button>
    </div>
    {page && <p className="muted pad">{page.lastRun ? `마지막 저장 탐지 기준 ${day(page.lastRun.asOf)} ` : "탐지를 실행하지 않았습니다 · 기준 시각을 정해 실행"}
      {page?.lastRun && page.canDecide && <button onClick={async () => {
        try { const r = await api.recalculate(page.lastRun!.id); setNotice(r.same ? `재계산: 기준 ${day(r.asOf)} 실행과 같음` : "재계산: 입력 변경됨(그 실행 결과와 다름)"); }
        catch (e) { onError((e as Error).message); }
      }}>재계산</button>}</p>}
    {page?.inputCount === 0 && <div className="empty-small">아직 들어온 자료가 없습니다</div>}
    {page?.lastRun && page.total === 0 && <div className="empty-small">{day(page.lastRun.asOf)} 기준 후보 없음</div>}
    <div className="case-list">{(page?.items ?? []).map(issue => <button key={issue.issueId} onClick={() => setSelected(issue.issueId)}
      className={`case-row ${selected === issue.issueId ? "selected" : ""}`}>
      <span className="case-top"><strong>{issue.title}</strong><span className={`status status-${issue.status.toLowerCase()}`}>{statusLabel[issue.status]}</span></span>
      <span className="case-subject">원천 {issue.sourceCount}건 · 고객 {issue.customerCount}명 · 최고 심각도 {issue.maxSeverity ?? "-"}</span>
      <span className="case-meta">{issue.rules.map(r => <i key={r}>{ruleLabel[r] ?? r}</i>)}{issue.hasNoEvidence && <i className="overdue">근거 없음</i>}</span>
    </button>)}</div>
  </aside>;
}

function IssueDecision({ issue, onChanged, onError }: { issue: IssueView; onChanged: () => void; onError: OnError }) {
  const [reason, setReason] = useState("");
  const [date, setDate] = useState(nowDate());
  async function decide(decision: "CONFIRMED" | "REJECTED" | "CLOSED") {
    try { await api.decideIssue(issue.issueId, decision, reason, asOfOf(date)); setReason(""); onChanged(); } catch (e) { onError((e as Error).message); }
  }
  if (issue.status === "REJECTED" || issue.status === "CLOSED") return null;
  return <section className="context-section"><h2>결정</h2>
    <label>결정 기준일<input aria-label="결정 기준일" type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
    <label>사유<input aria-label="결정 사유" value={reason} onChange={e => setReason(e.target.value)} placeholder="반려·종결에는 필수" /></label>
    <div>
      {issue.status === "CANDIDATE" && <><button onClick={() => decide("CONFIRMED")} disabled={issue.hasNoEvidence}>확정</button>
        <button onClick={() => decide("REJECTED")} disabled={!reason.trim()}>반려</button></>}
      {issue.status === "CONFIRMED" && <button onClick={() => decide("CLOSED")} disabled={!reason.trim()}>종결</button>}
    </div>
    {issue.hasNoEvidence && <p className="refund-due overdue">근거 없음: 교정으로 유효 근거가 0건이라 확정·제안·승인이 막힙니다</p>}
  </section>;
}

function ImpactSection({ issue, impacts, reload, onError }: { issue: IssueView; impacts: ImpactView[]; reload: () => void; onError: OnError }) {
  const [chosen, setChosen] = useState<string[]>(["RETENTION"]);
  const [effect, setEffect] = useState("");
  const [metric, setMetric] = useState(metrics[0]);
  const [date, setDate] = useState(nowDate());
  async function make(event: FormEvent) {
    event.preventDefault();
    try { await api.makeImpact(issue.issueId, { asOf: asOfOf(date), drivers: chosen, expectedEffect: effect, verificationMetricCode: metric }); setEffect(""); reload(); }
    catch (e) { onError((e as Error).message); }
  }
  const latest = impacts[0];
  return <section className="context-section"><h2>영향 분석 <span className="muted">사업 영향은 가설</span></h2>
    {latest ? <ImpactCard impact={latest} /> : <p className="muted">영향 분석 없음</p>}
    {issue.status === "CONFIRMED" && <form onSubmit={make} className="stack-form">
      <label>기준일<input aria-label="영향 분석 기준일" type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
      <div className="filter-chips">{drivers.map(d => <button type="button" key={d} className={chosen.includes(d) ? "active" : ""}
        onClick={() => setChosen(chosen.includes(d) ? chosen.filter(x => x !== d) : [...chosen, d])}>{ltvDriverLabel[d]}</button>)}</div>
      <label>사업 영향 가설<input aria-label="사업 영향 가설" value={effect} onChange={e => setEffect(e.target.value)} /></label>
      <label>검증 지표<select aria-label="검증 지표" value={metric} onChange={e => setMetric(e.target.value)}>{metrics.map(m => <option key={m} value={m}>{metricLabel[m]}</option>)}</select></label>
      <button type="submit" disabled={!effect.trim() || !chosen.length}>영향 분석 만들기</button>
    </form>}
  </section>;
}

function ImpactCard({ impact }: { impact: ImpactView }) {
  const rows: Array<[string, ImpactView["comparison"]["complainants"]]> = [["의견 고객군", impact.comparison.complainants], ["노출 고객군(같은 기간 구매)", impact.comparison.exposed]];
  return <div>
    <p className="muted">기준 {day(impact.asOf)} · 영향 요소 {impact.drivers.map(d => ltvDriverLabel[d] ?? d).join(", ")} · 지표 {metricLabel[impact.verificationMetricCode]}</p>
    <table className="plain-table"><thead><tr><th>고객군</th><th>고객 수</th><th>세그먼트 비율</th><th>관측 가치 합</th><th>중앙값</th></tr></thead>
      <tbody>{rows.map(([label, g]) => <tr key={label}><td>{label}</td><td>{g.count}</td>
        <td>{Object.entries(g.segmentShares).map(([k, v]) => `${segmentLabel[k] ?? k} ${Math.round(v * 100)}%`).join(" · ") || "-"}</td>
        <td>{won(g.observedValueSum)}</td><td>{won(g.observedValueMedian)}</td></tr>)}</tbody></table>
    {!impact.comparison.complainants.valueRunId && <p className="muted">고객 가치를 계산하지 않았습니다 · 고객 가치 탭에서 실행(팀장)</p>}
    <p className="refund-due">[가설] {impact.expectedEffect}</p>
    <p className="muted">의견을 남긴 고객 비율은 불량률이 아닙니다. 의견이 없는 고객의 실제 경험은 알 수 없습니다. 관측 고객 가치 합은 예상 손실액이 아닙니다.</p>
  </div>;
}

const emptyContent: ProposalContent = { problem: "", scope: "", rootCauseHypothesis: "", proposedAction: "", ltvDrivers: ["RETENTION"], businessImpactHypothesis: "", metricCode: metrics[0] };

/** 제안이 인용할 근거 자료(근거 연결, 보고서 7칸). 근거 자료 탭에 등록된 것만 고른다. */
function EvidencePicker({ value, onChange }: { value: number[]; onChange: (ids: number[]) => void }) {
  const [items, setItems] = useState<EvidenceItem[]>([]);
  useEffect(() => { void api.evidenceItems().then(r => setItems(r.items)).catch(() => setItems([])); }, []);
  if (!items.length) return <p className="muted">인용할 근거 자료 없음(근거 자료 탭에서 등록)</p>;
  return <fieldset className="filter-chips" aria-label="인용 근거"><legend>인용 근거</legend>{items.map(e => <button type="button" key={e.evidenceId}
    className={value.includes(e.evidenceId) ? "active" : ""} onClick={() => onChange(value.includes(e.evidenceId) ? value.filter(x => x !== e.evidenceId) : [...value, e.evidenceId])}>
    #{e.evidenceId} {evidenceTypeLabel[e.type] ?? e.type} · {e.title}</button>)}</fieldset>;
}

function ProposalForm({ initial, submitLabel, onSubmit }: { initial?: ProposalContent; submitLabel: string; onSubmit: (c: ProposalContent) => Promise<void> }) {
  const [c, setC] = useState<ProposalContent>(initial ?? emptyContent);
  const field = (key: keyof ProposalContent, label: string) => <label key={key}>{label}<textarea aria-label={label} value={c[key] as string} onChange={e => setC({ ...c, [key]: e.target.value })} /></label>;
  const ready = c.problem.trim() && c.scope.trim() && c.rootCauseHypothesis.trim() && c.proposedAction.trim() && c.businessImpactHypothesis.trim() && c.ltvDrivers.length;
  return <form className="stack-form" onSubmit={async e => { e.preventDefault(); await onSubmit(c); }}>
    {field("problem", "문제")}{field("scope", "범위")}{field("rootCauseHypothesis", "원인 가설")}{field("proposedAction", "해결안")}{field("businessImpactHypothesis", "사업 영향 가설")}
    <div className="filter-chips">{drivers.map(d => <button type="button" key={d} className={c.ltvDrivers.includes(d) ? "active" : ""}
      onClick={() => setC({ ...c, ltvDrivers: c.ltvDrivers.includes(d) ? c.ltvDrivers.filter(x => x !== d) : [...c.ltvDrivers, d] })}>{ltvDriverLabel[d]}</button>)}</div>
    <label>검증 지표<select aria-label="제안 지표" value={c.metricCode} onChange={e => setC({ ...c, metricCode: e.target.value })}>{metrics.map(m => <option key={m} value={m}>{metricLabel[m]}</option>)}</select></label>
    <EvidencePicker value={c.evidenceIds ?? []} onChange={ids => setC({ ...c, evidenceIds: ids })} />
    <button type="submit" disabled={!ready}>{submitLabel}</button>
  </form>;
}

function ApprovalForm({ proposal, members, onDone, onError }: { proposal: ProposalView; members: MemberView[]; onDone: () => void; onError: OnError }) {
  const owners = members.filter(m => ["ADMIN", "MANAGER", "CX_MANAGER", "PLANNER"].includes(m.role));
  const [owner, setOwner] = useState(owners[0]?.id ?? 0);
  const [primary, setPrimary] = useState("PRODUCT");
  const [secondary, setSecondary] = useState<string[]>([]);
  const [metric, setMetric] = useState(proposal.metricCode);
  const [period, setPeriod] = useState(56);
  const [asOfDate, setAsOfDate] = useState(nowDate());
  // 측정 시작일은 승인 기준 시각 이후여야 한다(D43). 기본은 다음 날
  const [measureFrom, setMeasureFrom] = useState(new Date(Date.now() + 33 * 3600 * 1000).toISOString().slice(0, 10));
  const [reason, setReason] = useState("");
  async function decide(decision: "APPROVED" | "REJECTED") {
    try {
      await api.decideProposal(proposal.proposalId, {
        decision, reason, ownerId: owner, primaryTarget: primary, secondaryTargets: secondary, metricCode: metric, periodDays: period,
        measureFrom: new Date(`${measureFrom}T00:00:00+09:00`).toISOString(), asOf: asOfOf(asOfDate),
      });
      onDone();
    } catch (e) { onError((e as Error).message); }
  }
  return <div className="stack-form">
    <label>담당자<select aria-label="담당자" value={owner} onChange={e => setOwner(Number(e.target.value))}>{owners.map(m => <option key={m.id} value={m.id}>{memberLabel(m.displayName, m.role)}</option>)}</select></label>
    <label>주 반영 대상<select aria-label="주 반영 대상" value={primary} onChange={e => setPrimary(e.target.value)}>{targets.map(t => <option key={t} value={t}>{targetLabel[t]}</option>)}</select></label>
    <div className="filter-chips">보조 {targets.filter(t => t !== primary).map(t => <button type="button" key={t} className={secondary.includes(t) ? "active" : ""}
      onClick={() => setSecondary(secondary.includes(t) ? secondary.filter(x => x !== t) : [...secondary, t])}>{targetLabel[t]}</button>)}</div>
    <label>지표<select aria-label="승인 지표" value={metric} onChange={e => setMetric(e.target.value)}>{metrics.map(m => <option key={m} value={m}>{metricLabel[m]}</option>)}</select></label>
    <label>기간(일, 28~90)<input aria-label="기간" type="number" min={28} max={90} value={period} onChange={e => setPeriod(Number(e.target.value))} /></label>
    <label>승인 기준일<input aria-label="승인 기준일" type="date" value={asOfDate} onChange={e => setAsOfDate(e.target.value)} /></label>
    <label>측정 시작일<input aria-label="측정 시작일" type="date" value={measureFrom} onChange={e => setMeasureFrom(e.target.value)} /></label>
    <label>사유<input aria-label="승인 사유" value={reason} onChange={e => setReason(e.target.value)} /></label>
    <div><button disabled={!reason.trim()} onClick={() => decide("APPROVED")}>승인</button><button disabled={!reason.trim()} onClick={() => decide("REJECTED")}>반려</button></div>
  </div>;
}

function ProposalSection({ issue, impacts, members, onOpenReport, onError }: {
  issue: IssueView; impacts: ImpactView[]; members: MemberView[]; onOpenReport: (id: number) => void; onError: OnError;
}) {
  const [list, reload] = useLoad(() => api.proposals(issue.issueId), onError);
  const [open, setOpen] = useState<number>();
  const [detail, setDetail] = useState<ProposalView | null>(null);
  const [creating, setCreating] = useState(false);
  const impactId = impacts[0]?.impactAnalysisId;
  useEffect(() => { if (open) void api.proposal(open).then(setDetail).catch(e => onError((e as Error).message)); }, [open, onError]);
  const latestRejected = (list?.items ?? []).find(p => p.status === "REJECTED");
  async function create(c: ProposalContent) {
    try { const p = await api.propose(issue.issueId, c, impactId, latestRejected?.proposalId); setCreating(false); await reload(); setOpen(p.proposalId); }
    catch (e) { onError((e as Error).message); }
  }
  async function revise(c: ProposalContent) {
    if (!detail) return;
    // 개정 응답에는 개정판 목록이 없다. 저장 뒤 상세를 다시 읽어야 열린 제안이 사라지지 않는다
    try { await api.revise(detail.proposalId, c, impactId); setDetail(await api.proposal(detail.proposalId)); await reload(); } catch (e) { onError((e as Error).message); }
  }
  async function requestApproval() {
    if (!detail) return;
    try { await api.requestApproval(detail.proposalId); await reload(); setDetail(await api.proposal(detail.proposalId)); } catch (e) { onError((e as Error).message); }
  }
  const last = detail?.revisions?.[detail.revisions.length - 1];
  return <section className="context-section"><h2>개선 제안</h2>
    {(list?.items ?? []).map(p => <button key={p.proposalId} className={`case-row ${open === p.proposalId ? "selected" : ""}`} onClick={() => setOpen(p.proposalId)}>
      <span className="case-top"><strong>제안 #{p.proposalId} · {p.problem}</strong><span className="status">{statusLabel[p.status]}</span></span>
      <span className="case-meta">개정판 {p.revisionCount}{p.approvalRequested && p.status === "DRAFT" && <i>승인 요청됨</i>}{p.supersedesProposalId && <i>제안 #{p.supersedesProposalId} 다음</i>}</span>
    </button>)}
    {!list?.items.length && <p className="muted">제안 없음</p>}
    <DraftRuns issueId={issue.issueId} canDraft={issue.status === "CONFIRMED" && !issue.hasNoEvidence} onCreated={async id => { await reload(); setOpen(id); }} onError={onError} />
    {issue.status === "CONFIRMED" && !issue.hasNoEvidence && (creating
      ? <ProposalForm submitLabel={latestRejected ? `새 제안(반려 #${latestRejected.proposalId} 다음)` : "제안 저장"} onSubmit={create} />
      : <button onClick={() => setCreating(true)}>제안 작성</button>)}
    {detail && last && <div className="assist-transaction">
      <strong>제안 #{detail.proposalId} · {statusLabel[detail.status]} · 개정판 {last.number}({last.origin === "AI" ? "AI 원본" : "사람 작성"})</strong>
      <p>[관측] {last.problem}</p><p className="muted">범위: {last.scope}</p><p>[가설] {last.rootCauseHypothesis}</p>
      <p>[제안] {last.proposedAction}</p><p>[가설] {last.businessImpactHypothesis} · {last.ltvDrivers.map(d => ltvDriverLabel[d]).join(", ")} · {metricLabel[last.metricCode]}</p>
      {!!last.evidenceIds?.length && <p className="muted">인용 근거: {last.evidenceIds.map(id => `#${id}`).join(", ")}</p>}
      {detail.status === "DRAFT" && <>
        {/* 승인된 제안은 고칠 수 없다(ADR-054 P7). 근거 인용·수정은 승인 전에만 된다는 것을 화면에서 먼저 알린다 */}
        <p className={last.evidenceIds?.length ? "muted" : "refund-due overdue"}>
          인용 근거 {last.evidenceIds?.length ?? 0}건 · 승인되면 내용과 인용 근거를 바꿀 수 없습니다. 근거 자료를 붙이려면 승인 전에 &ldquo;개정판 추가&rdquo;에서 고르세요.
        </p>
        <details><summary>개정판 추가</summary><ProposalForm initial={last} submitLabel="개정판 저장" onSubmit={revise} /></details>
        <button onClick={requestApproval} disabled={detail.approvalRequested}>{detail.approvalRequested ? "승인 요청됨" : "승인 요청"}</button>
        <details><summary>승인·반려(팀장)</summary><ApprovalForm proposal={detail} members={members} onDone={async () => { await reload(); setDetail(await api.proposal(detail.proposalId)); }} onError={onError} /></details>
      </>}
      {detail.status === "APPROVED" && <button onClick={() => onOpenReport(detail.proposalId)}><FileText size={14} /> 보고서</button>}
      {detail.status === "APPROVED" && <p className="muted">승인된 제안은 고칠 수 없습니다(개정판·인용 근거 추가 불가). 결정 당시 내용이 보고서와 결과 비교의 기준이 됩니다.</p>}
      {detail.status !== "DRAFT" && <p className="muted">결정 {when(detail.decidedAt)} · {detail.decisionReason}</p>}
      <Comments targetType="PROPOSAL" targetId={detail.proposalId} onError={onError} />
    </div>}
  </section>;
}

function DraftRuns({ issueId, canDraft, onCreated, onError }: { issueId: number; canDraft: boolean; onCreated: (id: number) => void; onError: OnError }) {
  const [runs, setRuns] = useState<DraftRun[]>([]);
  const [busy, setBusy] = useState(false);
  const load = useCallback(async () => { try { setRuns((await api.draftRuns(issueId)).items); } catch { setRuns([]); } }, [issueId]);
  useEffect(() => { void load(); }, [load]);
  async function make() {
    setBusy(true);
    try { const r = await api.makeDraft(issueId); await load(); if (r.proposalId && !r.failureReason) onCreated(r.proposalId); } catch (e) { onError((e as Error).message); } finally { setBusy(false); }
  }
  const last = runs[0];
  return <div className="assist-transaction">
    <strong>AI 초안</strong>
    {!last ? <p className="muted">초안 없음 · 검수 1단계: 모든 AI 초안은 사람이 승인해야 전달</p>
      : last.status === "FAILED" ? <p className="refund-due overdue">초안을 저장하지 않았습니다({last.failureReason}) · {when(last.createdAt)} · 다시 만들기</p>
        : <p className="muted">마지막 초안 {when(last.createdAt)} · {last.provider} {last.promptVersion} → 제안 #{last.proposalId}</p>}
    {canDraft && <button disabled={busy} onClick={make}>{busy ? "만드는 중" : "AI 초안 만들기"}</button>}
  </div>;
}

function LineagePanel({ from, id, onError }: { from: "OUTCOME" | "ISSUE" | "SOURCE_RECORD"; id: number; onError: OnError }) {
  const [view, setView] = useState<LineageView | null>(null);
  useEffect(() => { void api.lineage(from, id).then(setView).catch(e => onError((e as Error).message)); }, [from, id, onError]);
  if (!view) return null;
  return <div className="lineage">
    <strong>계보{view.masked ? " (가린 발췌)" : ""}</strong>
    <ol>
      <li>결과 {view.outcomes.map(o => `#${o.outcomeId}(${day(o.asOf)})`).join(", ") || "-"}</li>
      <li>과제 {view.actions.map(a => `#${a.actionId} ${statusLabel[a.status] ?? a.status}`).join(", ") || "-"}</li>
      <li>제안 {view.proposals.map(p => `#${p.proposalId} ${statusLabel[p.status] ?? p.status}`).join(", ") || "-"}</li>
      <li>반복 문제 {view.issues.map(i => `#${i.issueId} ${i.title}`).join(", ")}</li>
      <li>근거 조각 {view.observations.length}개: {view.observations.slice(0, 3).map(o => `“${o.quote}”`).join(" · ")}</li>
      <li>VOC 원천 {view.sources.map(s => `#${s.sourceId} ${sourceTypeLabel[s.sourceType] ?? s.sourceType}`).join(", ")}</li>
      <li>원천 레코드 {view.sourceRecords.map(r => `${r.sourceSystem}:${r.sourceCustomerId}`).join(", ") || "-"} · 주문 {view.orders.map(o => o.orderNumber).join(", ") || "-"}</li>
    </ol>
  </div>;
}

/** 미연결 비율: 원천이 없으면 응답이 빈 글(비율 없음), 0은 0으로 보인다 */
function ratioText(value: number | string | null | undefined) {
  return value === "" || value === null || value === undefined ? "-" : String(value);
}

function OutcomeBox({ action, onChanged, onError }: { action: ActionView; onChanged: () => void; onError: OnError }) {
  const [outcome, setOutcome] = useState<OutcomeView | null>(null);
  const [date, setDate] = useState(nowDate());
  const [factors, setFactors] = useState("");
  const [limits, setLimits] = useState("");
  const load = useCallback(async () => {
    try { const r = await api.outcome(action.actionId); setOutcome("outcomeId" in r ? r : null); } catch { setOutcome(null); }
  }, [action.actionId]);
  useEffect(() => { void load(); }, [load]);
  const recordable = new Date(new Date(action.measureFrom).getTime() + (action.periodDays + 30) * 86400000);
  async function record(event: FormEvent) {
    event.preventDefault();
    try { await api.recordOutcome(action.actionId, asOfOf(date), factors, limits); await load(); onChanged(); } catch (e) { onError((e as Error).message); }
  }
  const ratio = (v: { numerator: number; denominator: number; value: number }) => `${v.value} (${v.numerator}/${v.denominator})`;
  return <div className="assist-transaction">
    <strong>결과 보고</strong>
    {outcome ? <>
      {outcome.syntheticData && <p className="refund-due overdue">합성 데이터 시연 결과(실제 상품·물류 변경 없음)</p>}
      <p>{metricLabel[outcome.metricCode]} · 기준 {day(outcome.baseline.from)}~{day(outcome.baseline.to)} {ratio(outcome.baseline)} → 측정 {day(outcome.result.from)}~{day(outcome.result.to)} {ratio(outcome.result)}</p>
      <p className="muted">주문 미연결 비율 기준 {ratioText(outcome.baseline.unlinkedRatio)} · 측정 {ratioText(outcome.result.unlinkedRatio)} · 성숙 지연 {outcome.maturationDays}일 · 기록 {day(outcome.asOf)}</p>
      <p className="muted">외부 요인: {outcome.externalFactors} · 한계: {outcome.limitations}</p>
      <p className="muted">{outcome.fixedNote}</p>
      <LineagePanel from="OUTCOME" id={outcome.outcomeId} onError={onError} />
    </> : action.status === "MEASURING" ? <form className="stack-form" onSubmit={record}>
      <p className="muted">측정 끝 + 성숙 지연 뒤({day(recordable.toISOString())} 이후) 기록 가능</p>
      <label>기록 기준일<input aria-label={`결과 기준일 ${action.actionId}`} type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
      <label>외부 요인<input aria-label={`외부 요인 ${action.actionId}`} value={factors} onChange={e => setFactors(e.target.value)} /></label>
      <label>한계<input aria-label={`한계 ${action.actionId}`} value={limits} onChange={e => setLimits(e.target.value)} /></label>
      <button type="submit" disabled={!factors.trim() || !limits.trim()}>결과 기록</button>
    </form> : <p className="muted">측정 중일 때 기록합니다</p>}
  </div>;
}

function IssueDetail({ id, members, onChanged, onOpenReport, onError }: {
  id: number; members: MemberView[]; onChanged: () => void; onOpenReport: (id: number) => void; onError: OnError;
}) {
  const [issue, reloadIssue] = useLoad(() => api.issue(id), onError);
  const [evidence] = useLoad(() => api.issueEvidence(id), onError);
  const [impacts, setImpacts] = useState<ImpactView[]>([]);
  // 상담사는 고객 가치가 담긴 영향 분석·계보를 볼 수 없다(Java가 거부). "없음"이 아니라 권한 때문임을 보여준다
  const [impactDenied, setImpactDenied] = useState(false);
  const [lineageOpen, setLineageOpen] = useState(false); // 계보는 펼칠 때만 불러온다(상담사가 닫힌 채로 403 오류를 보지 않게)
  const loadImpacts = useCallback(async () => {
    try { setImpacts((await api.impacts(id)).items); setImpactDenied(false); }
    catch (e) { setImpacts([]); setImpactDenied((e as Error).message.includes("볼 수 없습니다")); }
  }, [id]);
  useEffect(() => { void loadImpacts(); }, [loadImpacts]);
  if (!issue) return <div className="empty-small">Issue를 볼 수 없습니다.</div>;
  return <div className="intel-360">
    <header className="panel-title"><div><span>Issue #{issue.issueId} · {statusLabel[issue.status]} · {issue.rules.map(r => ruleLabel[r] ?? r).join("·")}</span><strong>{issue.title}</strong></div></header>
    <section className="context-section"><h2>지표</h2>
      <p>원천 {issue.sourceCount}건 · 기준 고객 {issue.customerCount}명 · 최고 심각도 {issue.maxSeverity ?? "-"} · 유효 근거 {issue.validEvidenceCount}건</p>
      <p className="muted">원천 유형별 {Object.entries(issue.sourceBreakdown).map(([k, v]) => `${sourceTypeLabel[k] ?? k} ${v}`).join(" · ")}</p>
      {issue.lastHit && <p className="muted">규칙 판정: 기준 {day(issue.lastHit.asOf)} 탐지에서 원천 {issue.lastHit.sourceCount}건 · 고객 {issue.lastHit.customerCount}명</p>}
      {issue.resolution && <p className="muted">RelayOps 상담 근거 {issue.resolution.relayopsCases}건 중 고객 해결 확인 {issue.resolution.resolvedRate == null ? "-" : `${Math.round(issue.resolution.resolvedRate * 100)}%`} · 관련 재문의(7일 안) {issue.resolution.recontactRate == null ? "-" : `${Math.round(issue.resolution.recontactRate * 100)}%`} · {issue.resolution.note}</p>}
      <p className="muted">탐지 뒤 새로 생긴 원천은 다음 탐지 때 연결됩니다.</p>
    </section>
    <IssueDecision issue={issue} onChanged={() => { void reloadIssue(); onChanged(); }} onError={onError} />
    <section className="context-section"><h2>근거 원천 {evidence?.items.length ?? 0}건</h2>
      <ul>{(evidence?.items ?? []).map((e: IssueEvidence) => <li key={e.observationId} className={e.valid ? "" : "muted"}>
        {day(e.occurredAt)} · {sourceTypeLabel[e.sourceType] ?? e.sourceType} · 원천 #{e.sourceId} · 심각도 {e.severity ? severityLabel[e.severity] ?? e.severity : "-"} · &ldquo;{e.quote}&rdquo;{e.masked ? " (가린 값)" : ""}{e.valid ? "" : " · 교정으로 빠짐"}
      </li>)}</ul>
    </section>
    <section className="context-section"><h2>작업 의견</h2><Comments targetType="ISSUE" targetId={issue.issueId} onError={onError} /></section>
    {impactDenied
      ? <section className="context-section"><h2>영향 분석 · 계보</h2><p className="muted">상담사에게는 보이지 않습니다(고객 가치·세그먼트 포함). 결정·영향 분석·제안은 CS/CX 관리자나 팀장이 합니다.</p></section>
      : <>
        <details className="context-section" onToggle={e => setLineageOpen(e.currentTarget.open)}><summary>계보 보기</summary>{lineageOpen && <LineagePanel from="ISSUE" id={issue.issueId} onError={onError} />}</details>
        <ImpactSection issue={issue} impacts={impacts} reload={loadImpacts} onError={onError} />
      </>}
    <ProposalSection issue={issue} impacts={impacts} members={members} onOpenReport={onOpenReport} onError={onError} />
  </div>;
}

function Comments({ targetType, targetId, onError }: { targetType: "ISSUE" | "PROPOSAL" | "ACTION"; targetId: number; onError: OnError }) {
  const [items, setItems] = useState<CommentView[]>([]);
  const [body, setBody] = useState("");
  const [onBehalf, setOnBehalf] = useState("");
  const load = useCallback(async () => { try { setItems((await api.comments(targetType, targetId)).items); } catch { setItems([]); } }, [targetType, targetId]);
  useEffect(() => { void load(); }, [load]);
  async function add(event: FormEvent) {
    event.preventDefault();
    try { await api.addComment(targetType, targetId, body, onBehalf); setBody(""); setOnBehalf(""); await load(); } catch (e) { onError((e as Error).message); }
  }
  return <div className="comments">
    <strong>작업 의견 {items.length}</strong>
    <ul>{items.map(c => <li key={c.commentId}><span className="muted">{when(c.createdAt)} · {c.author}{c.onBehalfOfTarget ? ` · ${targetLabel[c.onBehalfOfTarget]} 대신 기록` : ""}</span><br />{c.body}</li>)}</ul>
    <form className="inline-form" onSubmit={add}>
      <input aria-label={`작업 의견 ${targetType} ${targetId}`} value={body} onChange={e => setBody(e.target.value)} placeholder="작업 의견" />
      <select aria-label="받는 쪽 대신" value={onBehalf} onChange={e => setOnBehalf(e.target.value)}><option value="">본인 의견</option>{targets.map(t => <option key={t} value={t}>{targetLabel[t]} 대신 기록</option>)}</select>
      <button type="submit" disabled={!body.trim()}>남기기</button>
    </form>
  </div>;
}

function ValueTab({ onError }: { onError: OnError }) {
  const [latest, reload] = useLoad<ValueLatest>(() => api.valueLatest(), onError);
  const [rows, setRows] = useState<ValueSnapshot[]>([]);
  const [date, setDate] = useState(nowDate());
  useEffect(() => { if (latest?.lastRun) void api.valueSnapshots(latest.lastRun.runId).then(p => setRows(p.items)).catch(e => onError((e as Error).message)); }, [latest, onError]);
  async function run(event: FormEvent) {
    event.preventDefault();
    try { await api.valueRun(asOfOf(date)); await reload(); } catch (e) { onError((e as Error).message); }
  }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>고객 가치(관측 값, 예측 CLV는 보류)</span><strong>{latest?.result.state === "HAS_RESULT" ? `고객 ${latest.result.customerCount}명` : "계산 안 함"}</strong></div></header>
    <form className="inline-form" onSubmit={run}><label>기준일<input aria-label="가치 기준일" type="date" value={date} onChange={e => setDate(e.target.value)} /></label><button type="submit">실행(팀장)</button></form>
    {latest?.lastRun ? <p className="muted">기준 {day(latest.lastRun.asOf)} · {latest.result.valueVersion} · {latest.result.segmentVersion} · 원가 없는 주문 {latest.result.costMissingOrders}건</p>
      : <p className="muted">고객 가치를 계산하지 않았습니다 · 기준일을 정해 실행</p>}
    {latest?.result.segments && <p>{Object.entries(latest.result.segments).map(([k, v]) => `${segmentLabel[k] ?? k} ${v}명`).join(" · ")}</p>}
    <p className="muted">고객 가치·세그먼트는 처리 경로·승인·법정 기한·자동 전송에 쓰지 않습니다. 상담사에게는 보이지 않습니다.</p>
    <table className="plain-table"><thead><tr><th>고객</th><th>매출</th><th>원가</th><th>공헌이익</th><th>12개월</th><th>완료 주문</th><th>RFM</th><th>세그먼트</th></tr></thead>
      <tbody>{rows.map(r => <tr key={r.customerId}><td>#{r.customerId}</td><td>{won(r.revenue)}</td><td>{won(r.cost)}</td><td>{won(r.contribution)}</td><td>{won(r.contribution12m)}</td>
        <td>{r.completedOrders}</td><td>{r.rfm.r ? `${r.rfm.r}-${r.rfm.f}-${r.rfm.m}` : "-"}</td><td>{r.segments.map(s => segmentLabel[s] ?? s).join(", ")}</td></tr>)}</tbody></table>
  </div>;
}

// ---------------- S6·5절 보고서 ----------------

export function ReportPanel({ id, onClose, onError }: { id: number; onClose: () => void; onError: OnError }) {
  const [report] = useLoad<ReportView>(() => api.report(id), onError);
  const [chosen, setChosen] = useState<string[]>([]);
  const [done, setDone] = useState("");
  async function deliver(format: "IN_APP" | "EXPORT") {
    try { await api.deliver(id, chosen, format); setDone(format === "EXPORT" ? "내보내기용 보고서를 제공했다고 기록했습니다" : `${chosen.map(t => targetLabel[t]).join(", ")} 전달함으로 보냈습니다`); }
    catch (e) { onError((e as Error).message); }
  }
  if (!report) return <div className="empty-small">보고서를 볼 수 없습니다(승인된 제안만 보고서가 됩니다).</div>;
  const r = report;
  return <article className="report-sheet">
    <div className="no-print report-actions"><button onClick={onClose}>닫기</button><button onClick={() => window.print()}><Printer size={14} /> 인쇄·PDF</button>
      <div className="filter-chips">받는 쪽 {r.recipients.map(x => <button key={x.target} className={chosen.includes(x.target) ? "active" : ""}
        onClick={() => setChosen(chosen.includes(x.target) ? chosen.filter(t => t !== x.target) : [...chosen, x.target])}>{targetLabel[x.target]}{x.recipient.department ? `(${x.recipient.department})` : "(받는 쪽 미설정)"}</button>)}</div>
      <button disabled={!chosen.length} onClick={() => deliver("IN_APP")}>전달</button><button disabled={!chosen.length} onClick={() => deliver("EXPORT")}>내보내기 기록</button>
      {done && <span className="muted">{done}</span>}</div>
    <header><h1>[개선 보고서] {r.title}</h1><p>제안 개정판 {r.revisionNumber} · 승인 {when(r.approvedAt)} ({r.approvedBy})</p>
      <p>받는 쪽: {r.recipients.map(x => `${targetLabel[x.target]}${x.role === "PRIMARY" ? "(주)" : "(보조)"}`).join(" · ")}</p>
      {r.syntheticData && <p className="refund-due overdue">합성 데이터 시연 결과(실제 상품·물류 변경 없음)</p>}</header>
    <section><h2>1. 필요한 결정 <small>[승인된 결정]</small></h2><p>담당 {r.decision.owner} · 측정 시작 {day(r.decision.measureFrom)} · 기간 {r.decision.periodDays}일 · 주 {targetLabel[r.decision.primaryTarget]}{r.decision.secondaryTargets.length ? ` · 보조 ${r.decision.secondaryTargets.map(t => targetLabel[t]).join(", ")}` : ""}</p></section>
    <section><h2>2. 관측된 문제 <small>[관측]</small></h2><p>기간 {day(r.observed.from)}~{day(r.observed.to)} · 원천 {r.observed.sourceCount}건</p></section>
    <section><h2>3. 고객이 한 말 <small>[관측]</small></h2><ul>{r.excerpts.map(e => <li key={e.observationId}>&ldquo;{e.quote}&rdquo; ({sourceTypeLabel[e.sourceType] ?? e.sourceType}){e.correctedAfterApproval ? " · 이후 교정됨" : ""}</li>)}</ul></section>
    <section><h2>4. 비교 정보와 해석 한계 <small>[관측]</small></h2>
      {r.comparison.complainants && r.comparison.exposed ? <p>의견 고객군 {r.comparison.complainants.count}명(관측 가치 합 {won(r.comparison.complainants.observedValueSum)}) / 같은 기간 구매 고객군 {r.comparison.exposed.count}명(관측 가치 합 {won(r.comparison.exposed.observedValueSum)})</p> : <p>영향 분석 없음</p>}
      {r.impactAnalysis?.newerExists && <p className="muted">이후 분석 있음</p>}
      <p className="muted">{r.comparison.fixedNote}</p></section>
    <section><h2>5. 원인 가설 <small>[가설]</small></h2><p>{r.hypothesis}</p></section>
    <section><h2>6. 제안 조치 <small>[승인된 결정]</small></h2><p>{r.proposedAction}</p><p className="muted">[가설] {r.businessImpactHypothesis} · {r.ltvDrivers.map(d => ltvDriverLabel[d] ?? d).join(", ")}</p></section>
    <section><h2>7. 외부 근거</h2>{r.evidence.length ? <ul>{r.evidence.map(e => <li key={e.evidenceId}>
      {evidenceTypeLabel[e.type] ?? e.type} · {e.title} · 주장: {e.claim}
      {internalTypes.includes(e.type)
        ? <div className="muted">내부 근거{e.internalConversationId ? ` · Case #${e.internalConversationId}` : e.policyVersionId ? ` · 정책 버전 #${e.policyVersionId}` : e.internalMetricCode ? ` · 지표 ${metricLabel[e.internalMetricCode] ?? e.internalMetricCode}` : ""}</div>
        : <>
          <div className="muted">출처 {e.url} · 수집 {day(e.collectedAt)} · 게시 {e.publishedAtUnknown ? "모름" : day(e.publishedAt)}{e.applicability ? ` · 적용 조건: ${e.applicability}` : ""}</div>
          <div className="muted">{fourLabel.map(([key, label]) => { const cell = e[key as "similarities"]; return `${label}: ${cell?.text || "-"}${!cell || cell.status === "UNVERIFIED" ? "(미확인)" : ""}`; }).join(" · ")}</div>
        </>}
    </li>)}</ul> : <p className="muted">연결된 근거 자료 없음</p>}</section>
    <section><h2>8. 확인할 지표</h2><p>{metricLabel[r.metric.code] ?? r.metric.code} · 기준 기간 {day(r.metric.baseline.from)}~{day(r.metric.baseline.to)} · 측정 기간 {day(r.metric.measurement.from)}~{day(r.metric.measurement.to)} · 성숙 지연 {r.metric.maturationDays}일</p></section>
  </article>;
}

// ---------------- S7 개선 과제·전달함·근거 자료·검수 단계 ----------------

function ActionsTab({ onError }: { onError: OnError }) {
  const [includeDone, setIncludeDone] = useState(false);
  const [list, setList] = useState<ActionView[]>([]);
  const [reason, setReason] = useState<Record<number, string>>({});
  const load = useCallback(async () => { try { setList((await api.actions(includeDone)).items); } catch (e) { onError((e as Error).message); setList([]); } }, [includeDone, onError]);
  useEffect(() => { void load(); }, [load]);
  async function move(id: number, status: string) {
    try { await api.actionStatus(id, status, reason[id]); await load(); } catch (e) { onError((e as Error).message); }
  }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>개선 과제</span><strong>{list.length}건</strong></div><button onClick={load} title="새로고침"><RefreshCw size={18} /></button></header>
    <label><input type="checkbox" checked={includeDone} onChange={e => setIncludeDone(e.target.checked)} />완료·취소 포함</label>
    {!list.length && <div className="empty-small">승인된 과제가 없습니다(승인된 제안만 과제가 됩니다)</div>}
    {list.map(a => <section key={a.actionId} className="context-section"><h2>과제 #{a.actionId} · {statusLabel[a.status]} · {a.issueTitle}</h2>
      <p>{a.problem}</p>
      <p className="muted">주 {targetLabel[a.primaryTarget]}{a.secondaryTargets.length ? ` · 보조 ${a.secondaryTargets.map(t => targetLabel[t]).join(", ")}` : ""} · {metricLabel[a.metricCode]} · 측정 {day(a.measureFrom)}부터 {a.periodDays}일</p>
      {a.policyReviewNeeded && <p className="refund-due overdue">정책 검토 필요(상담 정책 반영 과제 완료)</p>}
      {a.supportAnalysisEvaluationTarget && <p className="muted">상담 분석 평가 대상(AI 평가 반영)</p>}
      <OutcomeBox action={a} onChanged={load} onError={onError} />
      {!!a.evidenceCorrectedAfterApproval?.count && <p className="refund-due overdue"><AlertTriangle size={14} /> 승인 뒤 근거 {a.evidenceCorrectedAfterApproval.count}건이 교정됨 · 계속하거나 취소(사유)</p>}
      {(nextAction[a.status] ?? []).length > 0 && <div>
        <label>사유<input aria-label={`과제 사유 ${a.actionId}`} value={reason[a.actionId] ?? ""} onChange={e => setReason({ ...reason, [a.actionId]: e.target.value })} /></label>
        {nextAction[a.status].map(s => <button key={s} onClick={() => move(a.actionId, s)}>{statusLabel[s]}</button>)}
      </div>}
      <Comments targetType="ACTION" targetId={a.actionId} onError={onError} />
    </section>)}
  </div>;
}

function InboxTab({ onOpenReport, onError }: { onOpenReport: (id: number) => void; onError: OnError }) {
  const [target, setTarget] = useState("PRODUCT");
  const [items, setItems] = useState<InboxItem[]>([]);
  useEffect(() => { void api.inbox(target).then(r => setItems(r.items)).catch(e => { onError((e as Error).message); setItems([]); }); }, [target, onError]);
  return <div className="intel-pane">
    <header className="panel-title"><div><span>보고서 전달함</span><strong>{targetLabel[target]} {items.length}건</strong></div></header>
    <div className="filter-chips">{targets.map(t => <button key={t} className={target === t ? "active" : ""} onClick={() => setTarget(t)}>{targetLabel[t]}</button>)}</div>
    {!items.length && <div className="empty-small">받은 보고서 없음</div>}
    {items.map(i => <section key={i.deliveryId} className="context-section"><h2>{i.problem}</h2>
      <p className="muted">{when(i.deliveredAt)} · {i.format === "EXPORT" ? "내보내기" : "앱 안 전달"} · 제안 #{i.proposalId}</p>
      <button onClick={() => onOpenReport(i.proposalId)}>보고서 열기</button></section>)}
  </div>;
}

const internalTypes = ["INTERNAL_CASE", "INTERNAL_METRIC", "POLICY"];
const evidenceTypes = [...internalTypes, "OFFICIAL_SOURCE", "BENCHMARK", "SIMILAR_CASE", "VENDOR_CASE"];
const evidenceTypeLabel: Record<string, string> = {
  INTERNAL_CASE: "내부 Case", INTERNAL_METRIC: "내부 지표", POLICY: "정책", OFFICIAL_SOURCE: "공식 자료", BENCHMARK: "벤치마크", SIMILAR_CASE: "유사 사례", VENDOR_CASE: "벤더 사례",
};
const candidateReasonLabel: Record<string, string> = { CORRECTION: "분류 교정", HUMAN_ADDITION: "사람 추가", AI_EVALUATION_ACTION: "AI 평가 과제 완료" };
const fourLabel: Array<[string, string]> = [["similarities", "같은 점"], ["differences", "다른 점"], ["sideEffects", "부작용"], ["limitations", "한계"]];

function EvidenceTab({ onError }: { onError: OnError }) {
  const [list, reload] = useLoad(() => api.evidenceItems(), onError);
  const [form, setForm] = useState<Record<string, string>>({ type: "BENCHMARK", collectedAt: nowDate() });
  const [unknown, setUnknown] = useState(true);
  const internal = internalTypes.includes(form.type);
  async function save(event: FormEvent) {
    event.preventDefault();
    if (internal) {
      const ref = form.type === "INTERNAL_CASE" ? { internalConversationId: Number(form.ref) } : form.type === "POLICY" ? { policyVersionId: Number(form.ref) } : { internalMetricCode: form.ref };
      try { await api.addEvidence({ type: form.type, title: form.title, claim: form.claim, ...ref }); setForm({ type: form.type, collectedAt: nowDate() }); await reload(); }
      catch (e) { onError((e as Error).message); }
      return;
    }
    const body: Record<string, unknown> = {
      type: form.type, title: form.title, url: form.url, claim: form.claim, applicability: form.applicability,
      collectedAt: new Date(`${form.collectedAt}T00:00:00+09:00`).toISOString(), publishedAtUnknown: unknown,
      publishedAt: unknown || !form.publishedAt ? undefined : new Date(`${form.publishedAt}T00:00:00+09:00`).toISOString(),
    };
    for (const [key] of fourLabel) body[key] = { text: form[key] ?? "", status: form[`${key}Verified`] === "1" ? "VERIFIED" : "UNVERIFIED" };
    try { await api.addEvidence(body); setForm({ type: "BENCHMARK", collectedAt: nowDate() }); await reload(); } catch (e) { onError((e as Error).message); }
  }
  const input = (key: string, label: string) => <label key={key}>{label}<input aria-label={label} value={form[key] ?? ""} onChange={e => setForm({ ...form, [key]: e.target.value })} /></label>;
  return <div className="intel-pane">
    <header className="panel-title"><div><span>근거 자료</span><strong>{list?.items.length ?? 0}건</strong></div></header>
    <p className="muted">외부 수치는 주장 글로만 남고 예상 효과·결과 값으로 옮겨지지 않습니다. 내부 근거는 Case 번호·지표 코드·정책 버전을 가리킵니다.</p>
    <form className="stack-form" onSubmit={save}>
      <label>유형<select aria-label="근거 유형" value={form.type} onChange={e => setForm({ ...form, type: e.target.value })}>{evidenceTypes.map(t => <option key={t} value={t}>{evidenceTypeLabel[t]}</option>)}</select></label>
      {internal ? <>{input("title", "제목")}{input("ref", form.type === "INTERNAL_CASE" ? "Case 번호" : form.type === "POLICY" ? "정책 버전 번호" : "지표 코드")}{input("claim", "주장 원문")}
        <button type="submit" disabled={!form.title?.trim() || !form.claim?.trim() || !form.ref?.trim()}>등록</button></> : <>
      {input("title", "제목")}{input("url", "URL")}
      <label>수집일<input aria-label="수집일" type="date" value={form.collectedAt} onChange={e => setForm({ ...form, collectedAt: e.target.value })} /></label>
      <label><input type="checkbox" checked={unknown} onChange={e => setUnknown(e.target.checked)} />게시일 모름</label>
      {!unknown && <label>게시일<input aria-label="게시일" type="date" value={form.publishedAt ?? ""} onChange={e => setForm({ ...form, publishedAt: e.target.value })} /></label>}
      {input("claim", "주장 원문")}{input("applicability", "적용 조건")}
      {fourLabel.map(([key, label]) => <div key={key} className="inline-form">{input(key, label)}
        <label><input type="checkbox" checked={form[`${key}Verified`] === "1"} onChange={e => setForm({ ...form, [`${key}Verified`]: e.target.checked ? "1" : "" })} />확인함</label></div>)}
      <button type="submit" disabled={!form.title?.trim() || !form.url?.trim() || !form.claim?.trim() || !form.applicability?.trim()}>등록</button></>}
    </form>
    {(list?.items ?? []).map(e => <section key={e.evidenceId} className="context-section"><h2>#{e.evidenceId} {evidenceTypeLabel[e.type] ?? e.type} · {e.title}</h2>
      {internalTypes.includes(e.type)
        ? <p className="muted">{e.internalConversationId ? `Case #${e.internalConversationId}` : e.policyVersionId ? `정책 버전 #${e.policyVersionId}` : `지표 ${e.internalMetricCode}`}</p>
        : <p className="muted">{e.url} · 수집 {day(e.collectedAt)} · 게시 {e.publishedAtUnknown ? "모름" : day(e.publishedAt)}</p>}
      <p>주장: {e.claim}</p>{e.applicability && <p className="muted">적용 조건: {e.applicability}</p>}
      {e.similarities && <p className="muted">{fourLabel.map(([key, label]) => { const cell = e[key as "similarities"]; return `${label}: ${cell?.text || "-"}${cell?.status === "UNVERIFIED" ? "(미확인)" : ""}`; }).join(" · ")}</p>}
    </section>)}
  </div>;
}

/** 평가 후보(D51): 교정·사람 추가·AI 평가 과제 완료 원천. 승인한 것만 평가셋 버전에 들어간다(AC-VOC-25). */
function EvaluationTab({ onError }: { onError: OnError }) {
  const [decided, setDecided] = useState(false);
  const [list, setList] = useState<{ items: EvaluationCandidate[]; total: number } | null>(null);
  const reload = useCallback(async () => {
    try { setList(await api.evaluationCandidates(decided ? "DECIDED" : undefined)); } catch (e) { onError((e as Error).message); setList(null); }
  }, [decided, onError]);
  const [sets, reloadSets] = useLoad(() => api.evaluationSets(), onError);
  const [taxonomy] = useLoad(() => api.vocTaxonomy(), onError);
  const names = useNames(taxonomy ?? null);
  const [reasons, setReasons] = useState<Record<number, string>>({});
  const [label, setLabel] = useState("");
  const [exported, setExported] = useState<string>();
  useEffect(() => { void reload(); }, [reload]);
  async function decide(c: EvaluationCandidate, decision: "APPROVED" | "REJECTED") {
    try { await api.decideCandidate(c.candidateId, decision, reasons[c.candidateId]); await reload(); } catch (e) { onError((e as Error).message); }
  }
  async function create(event: FormEvent) {
    event.preventDefault();
    try { await api.createEvaluationSet(label.trim()); setLabel(""); await reloadSets(); } catch (e) { onError((e as Error).message); }
  }
  async function exportSet(s: EvaluationSet) {
    try {
      const body = JSON.stringify(await api.exportEvaluationSet(s.label), null, 2);
      setExported(`${s.label}: ${s.itemCount}건`);
      const link = document.createElement("a");
      link.href = URL.createObjectURL(new Blob([body], { type: "application/json" }));
      link.download = `evaluation-${s.label}.json`;
      link.click();
    } catch (e) { onError((e as Error).message); }
  }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>평가 후보</span><strong>{list?.total ?? 0}건</strong></div>
      <div className="filter-chips"><button className={!decided ? "active" : ""} onClick={() => setDecided(false)}>검토 대기</button>
        <button className={decided ? "active" : ""} onClick={() => setDecided(true)}>결정됨</button></div></header>
    <p className="muted">원문은 가린 상태로만 보입니다. 승인 전 후보는 어떤 평가셋에도 들어가지 않습니다.</p>
    {(list?.items ?? []).map(c => <section key={c.candidateId} className="context-section">
      <h2>후보 #{c.candidateId} · {candidateReasonLabel[c.reason] ?? c.reason}{c.actionId ? ` · 과제 #${c.actionId}` : ""}</h2>
      <p>{c.maskedText}</p>
      <ul className="plain-list">{c.observations.map((o, i) => <li key={i}>「{o.quote}」 {(n => [n.subject, n.attribute, n.polarity].join("·"))(names(o as Parameters<typeof names>[0]))}</li>)}</ul>
      {c.decision ? <p className="muted">{c.decision.decision === "APPROVED" ? "승인" : "제외"}{c.decision.reason ? ` · ${c.decision.reason}` : ""}</p>
        : <div className="inline-form">
          <label>제외 사유<input aria-label={`제외 사유 ${c.candidateId}`} value={reasons[c.candidateId] ?? ""} onChange={e => setReasons({ ...reasons, [c.candidateId]: e.target.value })} /></label>
          <button onClick={() => decide(c, "APPROVED")}>승인</button>
          <button onClick={() => decide(c, "REJECTED")} disabled={!reasons[c.candidateId]?.trim()}>제외</button>
        </div>}
    </section>)}
    {!list?.items.length && <p className="muted">후보 없음 · 후보는 고객 의견에서 &ldquo;값 바꾸기&rdquo;·&ldquo;의견 아님&rdquo;으로 교정한 원천, 사람이 추가한 의견, 완료된 AI 평가 과제의 근거 원천에서 생깁니다. 심각도·여정 바꾸기는 후보가 되지 않습니다.</p>}
    <section className="context-section"><h2>평가셋 버전</h2>
      <form className="inline-form" onSubmit={create}>
        <label>버전 이름<input aria-label="평가셋 이름" value={label} onChange={e => setLabel(e.target.value)} placeholder="feedback-2026-10" /></label>
        <button type="submit" disabled={!label.trim()}>평가셋 만들기</button>
      </form>
      {(sets?.items ?? []).map(s => <div key={s.label} className="inline-form"><span>{s.label} · {s.itemCount}건 · {when(s.createdAt)}</span>
        <button onClick={() => exportSet(s)}>내보내기</button></div>)}
      {exported && <p className="muted">내보냄 {exported}</p>}
    </section>
  </div>;
}

function StageTab({ onError }: { onError: OnError }) {
  const [stage, reload] = useLoad(() => api.reviewStage(), onError);
  const [next, setNext] = useState(2);
  const [reason, setReason] = useState("");
  async function change() { try { await api.changeReviewStage(next, reason); await reload(); } catch (e) { onError((e as Error).message); } }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>AI 보고서 검수 단계</span><strong>{stage ? `${stage.stage}단계` : ""}</strong></div></header>
    <p className="muted">1단계: 모든 AI 초안을 사람이 승인해야 전달. 기준값이 비어 있으면 1단계로 고정됩니다.</p>
    <p>기준값: {stage && Object.keys(stage.thresholds).length ? JSON.stringify(stage.thresholds) : "설정 안 됨"}</p>
    <label>바꿀 단계<select aria-label="검수 단계" value={next} onChange={e => setNext(Number(e.target.value))}>{[1, 2, 3].map(s => <option key={s} value={s}>{s}단계</option>)}</select></label>
    <label>사유<input aria-label="단계 사유" value={reason} onChange={e => setReason(e.target.value)} /></label>
    <button onClick={change}>단계 변경(팀장)</button>
  </div>;
}

export function ImprovementView({ mode, onError }: { mode: ImproveMode; onError: OnError }) {
  const [members, setMembers] = useState<MemberView[]>([]);
  const [actorId, setActorId] = useState(getConsoleActor);
  const [issueTab, setIssueTab] = useState<IssueTab>("list");
  const [actionTab, setActionTab] = useState<ActionTab>("actions");
  const [selected, setSelected] = useState<number>();
  const [report, setReport] = useState<number>();
  const [listKey, setListKey] = useState(0);
  useEffect(() => { void (async () => { try { setMembers(await api.members()); } catch (e) { onError((e as Error).message); } })(); }, [onError]);
  setConsoleActor(actorId);
  const issueTabs: Array<[IssueTab, string]> = [["list", "반복 문제"], ["value", "고객 가치"]];
  const actionTabs: Array<[ActionTab, string]> = [["actions", "개선 과제"], ["inbox", "보고서 전달함"], ["evidence", "근거 자료"], ["evaluation", "평가 후보"], ["stage", "검수 단계"]];
  return <div className="workspace intel-workspace">
    <div className="intel-bar no-print">
      <label className="search-box">작업자<select aria-label="작업자" value={actorId} onChange={e => { setConsoleActor(Number(e.target.value)); setActorId(Number(e.target.value)); }}>
        {members.map(m => <option key={m.id} value={m.id}>{memberLabel(m.displayName, m.role)}</option>)}</select></label>
      <div className="filter-chips">{mode === "issues"
        ? issueTabs.map(([key, label]) => <button key={key} className={issueTab === key ? "active" : ""} onClick={() => { setIssueTab(key); setReport(undefined); }}>{label}</button>)
        : actionTabs.map(([key, label]) => <button key={key} className={actionTab === key ? "active" : ""} onClick={() => { setActionTab(key); setReport(undefined); }}>{label}</button>)}</div>
    </div>
    <div key={`${mode}-${issueTab}-${actionTab}-${actorId}`} className="intel-body">
      {report ? <ReportPanel id={report} onClose={() => setReport(undefined)} onError={onError} />
        : mode === "issues" ? (issueTab === "list"
          ? <div className="voc-grid">
            <IssueList key={listKey} selected={selected} setSelected={setSelected} onError={onError} />
            <main className="voc-source">{selected
              ? <IssueDetail key={selected} id={selected} members={members} onChanged={() => setListKey(listKey + 1)} onOpenReport={setReport} onError={onError} />
              : <div className="empty"><strong>Issue를 고르세요</strong></div>}</main>
          </div>
          : <ValueTab onError={onError} />)
          : actionTab === "actions" ? <ActionsTab onError={onError} />
            : actionTab === "inbox" ? <InboxTab onOpenReport={setReport} onError={onError} />
              : actionTab === "evidence" ? <EvidenceTab onError={onError} />
                : actionTab === "evaluation" ? <EvaluationTab onError={onError} /> : <StageTab onError={onError} />}
    </div>
  </div>;
}
