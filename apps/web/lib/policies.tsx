"use client";

// 회사 정책 최소 업무(설계서 4부 "정책·문서 목록·상세", 3부 1장 정책 승인자). 지원 입력은 텍스트 원문뿐이다.
// "승인됨", "시행 중", "검색됨"은 서로 다른 상태라 따로 보인다. 색인이 늦으면 정책 없음과 구분해 알린다.
import { FormEvent, useState } from "react";
import { crm, type PolicyApproval, type PolicyKind, type PolicyVersion } from "@/lib/crm-api";
import { roleLabel, useSession } from "@/lib/session";
import { formatDateTime } from "@/lib/shell";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

export const policyKindLabel: Record<PolicyKind, string> = { BUSINESS: "사업 정책", CS_OPERATIONS: "상담 운영 정책" };
const versionStatusLabel: Record<PolicyVersion["status"], string> = { DRAFT: "승인 대기", APPROVED: "승인됨", REJECTED: "반려", RETIRED: "폐기" };
const requestReasonLabel: Record<string, string> = { APPROVED: "승인", RETIRED: "폐기", EFFECTIVE_SET_CHANGED: "시행·만료 시각 도달", MANUAL: "수동" };
const range = (from: string, until: string | null) => `${formatDateTime(from)} ~ ${until ? formatDateTime(until) : "끝 없음"}`;

export function PolicyPanel() {
  const { can } = useSession();
  const [last, setLast] = useState(0);
  const [selected, setSelected] = useState<string | null>(null);
  const list = useLoad(() => crm.policies(), [last]);
  const index = useLoad(() => crm.policyIndex(), [last]);
  const reload = async () => setLast((n) => n + 1);
  return (
    <section className="card rise">
      <div className="card-head"><h2>회사 정책</h2><span className="sub">텍스트 원문만 지원(PDF·이미지는 후속)</span></div>
      {index.data && <IndexStatus status={index.data} canRebuild={can("POLICY_INDEX_REBUILD")} onRebuilt={reload} />}
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !list.data?.items.length ? <Empty title="등록한 정책이 없어요" mascot={false} /> : (
          <div className="tbl-wrap">
            <table className="tbl">
              <thead><tr><th scope="col">정책</th><th scope="col">유형·승인자</th><th scope="col">시행 중 판</th><th scope="col">검색</th><th scope="col">대기</th></tr></thead>
              <tbody>
                {list.data.items.map((p) => (
                  <tr key={p.id} aria-selected={selected === p.id}>
                    <th scope="row"><button className="btn small" onClick={() => setSelected(selected === p.id ? null : p.id)}>{p.title}</button></th>
                    <td>{policyKindLabel[p.kind]} · {roleLabel[p.approverRole]}</td>
                    <td>{p.effectiveVersion ? `v${p.effectiveVersion}` : "없음"}</td>
                    <td>{p.effectiveVersion ? (p.searchable ? "검색됨" : "색인 늦음") : "—"}</td>
                    <td className="num">{p.drafts}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      {selected && <PolicyDetailView id={selected} onChanged={reload} />}
      {can("POLICY_WRITE") && <NewPolicyForm onCreated={async (id) => { await reload(); setSelected(id); }} />}
      {can("POLICY_SEARCH") && <PolicySearch />}
    </section>
  );
}

function IndexStatus({ status, canRebuild, onRebuilt }: { status: Awaited<ReturnType<typeof crm.policyIndex>>; canRebuild: boolean; onRebuilt: () => Promise<void> }) {
  const action = useAction();
  const latest = status.requests[0];
  return (
    <div className="stack" style={{ marginBottom: 8 }}>
      <p className="note" style={{ margin: 0 }}>
        <span className={`pill ${status.behind ? "" : "mint"}`}>{status.behind ? "색인 늦음" : "색인 최신"}</span>{" "}
        사용 중 판 {status.activeGenerationId ?? "없음"} · 시행 중 판 {status.effectiveVersionIds.length}개 · 색인에 든 판 {status.activeVersionIds.length}개
        {status.pendingRequests > 0 && <> · 발행 대기 {status.pendingRequests}건</>}
      </p>
      {status.behind && <p className="note muted" style={{ margin: 0 }}>
        최근 승인·폐기·시행·만료가 아직 검색 판에 없어요. 정책이 없는 게 아니라 늦은 거예요. 그동안 답변 근거는 Java가 지금 원문과 다시 대조해 만료·폐기 판을 거절해요.
      </p>}
      {latest && <p className="note muted" style={{ margin: 0 }}>
        마지막 발행 요청: {requestReasonLabel[latest.reason] ?? latest.reason} · {formatDateTime(latest.requestedAt)} ·{" "}
        {latest.status === "PENDING" ? "대기" : latest.status === "FAILED" ? `실패(${latest.failureCode}) · 사용 중 판은 그대로` : `처리(${latest.result})`}
      </p>}
      {canRebuild && <div><button className="btn small" disabled={action.busy} onClick={async () => { if (await action.run(() => crm.rebuildPolicyIndex())) await onRebuilt(); }}>
        {action.busy ? "판 만드는 중" : "지금 판 다시 만들기"}</button><InlineProblem error={action.error} /></div>}
    </div>
  );
}

function PolicyDetailView({ id, onChanged }: { id: string; onChanged: () => Promise<void> }) {
  const { can, me } = useSession();
  const [last, setLast] = useState(0);
  const detail = useLoad(() => crm.policy(id), [id, last]);
  const reload = async () => { setLast((n) => n + 1); await onChanged(); };
  if (detail.loading && !detail.data) return <Loading lines={2} />;
  if (detail.error && !detail.data) return <Problem error={detail.error} retry={detail.reload} />;
  const d = detail.data!;
  const isApprover = me?.role === d.approverRole;
  return (
    <div className="stack" aria-label="정책 상세" style={{ borderTop: "1px solid var(--line)", paddingTop: 10 }}>
      <p className="note" style={{ margin: 0 }}><b>{d.title}</b> · {policyKindLabel[d.kind]} · 승인자 {roleLabel[d.approverRole]}</p>
      {d.versions.map((v) => (
        <details key={v.id} open={v.status === "DRAFT" || v.inForce}>
          <summary>v{v.version} · {versionStatusLabel[v.status]}{v.inForce ? " · 시행 중" : ""}{v.searchable ? " · 검색됨" : ""} · {range(v.effectiveFrom, v.effectiveUntil)}</summary>
          <pre className="note" style={{ whiteSpace: "pre-wrap" }}>{v.body}</pre>
          <p className="note muted" style={{ margin: 0 }}>작성 {v.author ?? "기존 자료"} · {formatDateTime(v.createdAt)}
            {v.decider && <> · 결정 {v.decider} {v.decidedAt ? formatDateTime(v.decidedAt) : ""}</>}{v.decisionReason && <> · {v.decisionReason}</>}</p>
        </details>
      ))}
      {can("POLICY_WRITE") && !d.versions.some((v) => v.status === "DRAFT") && <NewVersionForm id={id} onDone={reload} />}
      {can("POLICY_DECIDE") && isApprover && d.versions.some((v) => v.status === "APPROVED") && <RetireForm id={id} onDone={reload} />}
    </div>
  );
}

function NewPolicyForm({ onCreated }: { onCreated: (id: string) => Promise<void> }) {
  const [title, setTitle] = useState("");
  const [kind, setKind] = useState<PolicyKind>("BUSINESS");
  const [body, setBody] = useState("");
  const [from, setFrom] = useState("");
  const [until, setUntil] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    let id = "";
    if (await action.run(async () => { id = (await crm.createPolicy({ title: title.trim(), kind, body, effectiveFrom: from, ...(until ? { effectiveUntil: until } : {}) })).policyId; })) {
      setTitle(""); setBody(""); setFrom(""); setUntil("");
      await onCreated(id);
    }
  }
  return (
    <details>
      <summary>새 정책 등록</summary>
      <form className="stack-form" onSubmit={submit} aria-label="새 정책 등록">
        <label className="field">제목<input required maxLength={160} value={title} onChange={(e) => setTitle(e.target.value)} /></label>
        <label className="field">유형<select value={kind} onChange={(e) => setKind(e.target.value as PolicyKind)}>
          <option value="BUSINESS">사업 정책(대표 승인)</option><option value="CS_OPERATIONS">상담 운영 정책(CS 팀장 승인)</option>
        </select></label>
        <label className="field">원문(텍스트)<textarea required rows={6} maxLength={20000} value={body} onChange={(e) => setBody(e.target.value)} /></label>
        <label className="field">시행 시작<input type="date" required value={from} onChange={(e) => setFrom(e.target.value)} /></label>
        <label className="field">시행 끝(선택)<input type="date" value={until} onChange={(e) => setUntil(e.target.value)} /></label>
        <button className="btn small primary" disabled={action.busy || !title.trim() || !body.trim() || !from}>{action.busy ? "등록 중" : "초안 등록"}</button>
        <InlineProblem error={action.error} />
      </form>
    </details>
  );
}

function NewVersionForm({ id, onDone }: { id: string; onDone: () => Promise<void> }) {
  const [body, setBody] = useState("");
  const [from, setFrom] = useState("");
  const [until, setUntil] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.draftPolicy(id, { body, effectiveFrom: from, ...(until ? { effectiveUntil: until } : {}) }))) {
      setBody(""); setFrom(""); setUntil("");
      await onDone();
    }
  }
  return (
    <details>
      <summary>새 판 초안</summary>
      <form className="stack-form" onSubmit={submit} aria-label="새 판 초안">
        <label className="field">바뀐 원문<textarea required rows={6} maxLength={20000} value={body} onChange={(e) => setBody(e.target.value)} /></label>
        <label className="field">시행 시작<input type="date" required value={from} onChange={(e) => setFrom(e.target.value)} /></label>
        <label className="field">시행 끝(선택)<input type="date" value={until} onChange={(e) => setUntil(e.target.value)} /></label>
        <button className="btn small primary" disabled={action.busy || !body.trim() || !from}>{action.busy ? "등록 중" : "초안 등록"}</button>
        <InlineProblem error={action.error} />
      </form>
    </details>
  );
}

function RetireForm({ id, onDone }: { id: string; onDone: () => Promise<void> }) {
  const [reason, setReason] = useState("");
  const action = useAction();
  return (
    <form className="stack-form" aria-label="정책 폐기" onSubmit={async (e) => { e.preventDefault(); if (await action.run(() => crm.retirePolicy(id, reason.trim()))) { setReason(""); await onDone(); } }}>
      <label className="field">폐기 사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !reason.trim()}>정책 폐기</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

function PolicySearch() {
  const [query, setQuery] = useState("");
  const [result, setResult] = useState<Awaited<ReturnType<typeof crm.policySearch>> | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    await action.run(async () => setResult(await crm.policySearch(query.trim())));
  }
  return (
    <details>
      <summary>정책 근거 찾기</summary>
      <form className="stack-form" onSubmit={submit} aria-label="정책 근거 찾기">
        <label className="field">질문<input required maxLength={500} value={query} onChange={(e) => setQuery(e.target.value)} /></label>
        <button className="btn small" disabled={action.busy || !query.trim()}>{action.busy ? "찾는 중" : "찾기"}</button>
        <InlineProblem error={action.error} />
      </form>
      {result && (result.evidence.length ? (
        <ul className="rule-list">
          {result.evidence.map((e) => <li key={e.sourceRef}><b>{e.sourceRef}</b> · {e.excerpt}</li>)}
        </ul>
      ) : <p className="note">검증을 통과한 근거가 없어요. 사람이 확인해 주세요(관련성 기각 {result.rejectedByRelevance}건, 검증 거절 {result.rejectedByVerification.length}건).</p>)}
    </details>
  );
}

export function PolicyApprovalQueue() {
  const list = useLoad(() => crm.policyApprovals(), []);
  return (
    <section className="card rise">
      <div className="card-head"><h2>정책 승인</h2><span className="sub">내가 승인자인 유형의 초안</span></div>
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !list.data?.items.length ? <Empty title="결정을 기다리는 정책 초안이 없어요" mascot={false} /> : (
          <div className="stack">{list.data.items.map((item) => <PolicyApprovalItem key={item.versionId} item={item} onDone={list.reload} />)}</div>
        )}
    </section>
  );
}

function PolicyApprovalItem({ item, onDone }: { item: PolicyApproval; onDone: () => Promise<void> }) {
  const [reason, setReason] = useState("");
  const action = useAction();
  async function decide(decision: "APPROVE" | "REJECT") {
    if (await action.run(() => crm.decidePolicy(item.policyId, item.versionId, decision, reason.trim()))) {
      setReason("");
      await onDone();
    }
  }
  return (
    <div className="stack" style={{ borderTop: "1px solid var(--line)", paddingTop: 8 }}>
      <p className="note" style={{ margin: 0 }}><b>{item.title}</b> v{item.version} · {policyKindLabel[item.kind]} · 작성 {item.author ?? "—"} · 시행 {range(item.effectiveFrom, item.effectiveUntil)}</p>
      <div className="grid-2">
        <div><div className="k">지금 승인 판{item.before ? ` v${item.before.version}` : ""}</div>
          <pre className="note" style={{ whiteSpace: "pre-wrap" }}>{item.before ? item.before.body : "첫 판이에요"}</pre>
          {item.before && <p className="note muted" style={{ margin: 0 }}>시행 {range(item.before.effectiveFrom, item.before.effectiveUntil)}</p>}</div>
        <div><div className="k">바꿀 판 v{item.version}</div><pre className="note" style={{ whiteSpace: "pre-wrap" }}>{item.body}</pre></div>
      </div>
      {item.mine ? <p className="note muted" style={{ margin: 0 }}>자기가 작성한 판은 다른 승인자가 결정해요. 다른 승인자가 없으면 대기해요.</p> : (
        <div className="stack-form">
          <label className="field">결정 사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          <div style={{ display: "flex", gap: 8 }}>
            <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => decide("APPROVE")}>승인</button>
            <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => decide("REJECT")}>반려</button>
          </div>
          <InlineProblem error={action.error} />
        </div>
      )}
    </div>
  );
}
