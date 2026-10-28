"use client";

// 주의 표시·인수인계·고정 업무 보기(설계서 부록 B-3). 주의 표시는 직원 보호와 자동 연락 제외를 위한 내부 기록이며 고객에게 어떤 경로로도 보이지 않는다.
// 등록·재검토·해제·인수인계는 CS 팀장만. 서버가 권한과 범위를 다시 확인하므로 화면은 버튼을 감출 뿐이다.
import Link from "next/link";
import { FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { cautionReasonLabel, crm, type CautionFlag, type Handoff, type WorkViewItem, type WorkViewName, type WorkViewPage } from "@/lib/crm-api";
import { roleLabel, useSession } from "@/lib/session";
import { formatDateTime } from "@/lib/shell";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const actionLabel: Record<string, string> = { SET: "등록", REVIEWED: "재검토", RELEASED: "해제" };

/** 고객 상세의 주의 표시 칸. 활성 표시·안내·보호 대상·재검토 예정일과 이력. */
export function CautionCard({ customerId }: { customerId: string }) {
  const { can } = useSession();
  const summary = useLoad(() => crm.caution(customerId), [customerId]);
  if (summary.loading && !summary.data) return <section className="card rise"><Loading lines={2} /></section>;
  if (summary.error && !summary.data) return <section className="card rise"><Problem error={summary.error} retry={summary.reload} /></section>;
  const data = summary.data;
  if (!data) return null;
  const active = data.active;
  return (
    <section className={`card rise ${active ? "tint-rose" : ""}`} aria-label="주의 표시">
      <div className="k">주의 표시(내부)</div>
      {active ? (
        <>
          <p className="note"><span className="pill rose">{cautionReasonLabel[active.reasonCode] ?? "주의"}</span>{" "}
            재검토 예정 <b className="num">{active.reviewDueOn}</b> · 보호 대상 {active.protectedUserName ?? "직원"}</p>
          {active.description && <p className="note">응대 안내: {active.description}</p>}
          <p className="note muted">근거 상담 {active.evidenceConversationId} · 등록 {active.createdBy ?? "직원"} {formatDateTime(active.createdAt)}</p>
          {can("CAUTION_MANAGE") && <CautionChange flag={active} onDone={summary.reload} />}
        </>
      ) : <p className="note">지금 활성 주의 표시가 없어요.</p>}
      <p className="note muted">자동 연락 {data.automationExcluded ? "제외 중" : "허용"}{data.automationExcluded && !active ? "(다른 사유로 제외)" : ""}</p>
      {!active && can("CAUTION_MANAGE") && <CautionSetForm customerId={customerId} onDone={summary.reload} />}
      {data.history.length > 0 && (
        <ol className="rows" aria-label="주의 표시 이력" style={{ marginTop: 8 }}>
          {data.history.map((event) => (
            <li key={event.id} className="row"><span>{actionLabel[event.action] ?? "변경"}</span>
              <span className="meta">{event.note ?? ""}</span><span className="meta">{event.actor ?? ""}</span>
              <span className="meta num">{formatDateTime(event.occurredAt)}</span></li>
          ))}
        </ol>
      )}
    </section>
  );
}

function CautionSetForm({ customerId, onDone }: { customerId: string; onDone: () => Promise<void> }) {
  const candidates = useLoad(() => crm.assigneeCandidates(), []);
  const [reasonCode, setReasonCode] = useState("ABUSIVE_LANGUAGE");
  const [evidence, setEvidence] = useState("");
  const [description, setDescription] = useState("");
  const [protectedUserId, setProtectedUserId] = useState("");
  const [due, setDue] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() => crm.setCaution(customerId, {
      reasonCode, evidenceConversationId: evidence, description: description.trim(), protectedUserId, ...(due ? { reviewDueOn: due } : {}),
    }));
    if (ok) { setEvidence(""); setDescription(""); await onDone(); }
  }
  return (
    <form className="stack-form" onSubmit={submit} aria-label="주의 표시 등록">
      <label className="field">사유<select value={reasonCode} onChange={(e) => setReasonCode(e.target.value)}>
        {Object.entries(cautionReasonLabel).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
      </select></label>
      <label className="field">근거 상담 번호<input inputMode="numeric" required value={evidence} onChange={(e) => setEvidence(e.target.value.replace(/[^0-9]/g, ""))} /></label>
      <label className="field">보호할 직원<select required value={protectedUserId} onChange={(e) => setProtectedUserId(e.target.value)}>
        <option value="">고르기</option>
        {(candidates.data?.items ?? []).map((m) => <option key={m.userId} value={m.userId}>{m.displayName} · {roleLabel[m.role] ?? "직원"}</option>)}
      </select></label>
      <label className="field">응대 안내<textarea required maxLength={1000} value={description} onChange={(e) => setDescription(e.target.value)} /></label>
      <label className="field">재검토 예정일(비우면 30일 뒤, 최대 30일)<input type="date" value={due} onChange={(e) => setDue(e.target.value)} /></label>
      <button className="btn small primary" disabled={action.busy || !evidence || !protectedUserId || !description.trim()}>{action.busy ? "등록 중" : "주의 표시 등록"}</button>
      <InlineProblem error={action.error ?? candidates.error} />
    </form>
  );
}

function CautionChange({ flag, onDone }: { flag: CautionFlag; onDone: () => Promise<void> }) {
  const [text, setText] = useState("");
  const action = useAction();
  async function run(kind: "review" | "release") {
    const ok = await action.run(() => kind === "review" ? crm.reviewCaution(flag, text.trim()) : crm.releaseCaution(flag, text.trim()));
    if (ok) { setText(""); await onDone(); }
  }
  return (
    <div className="inline-panel">
      <label className="field grow">재검토 메모·해제 사유<input maxLength={1000} value={text} onChange={(e) => setText(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy} onClick={() => void run("review")}>재검토(30일 연장)</button>
      <button className="btn small" disabled={action.busy || !text.trim()} onClick={() => void run("release")}>해제</button>
      <InlineProblem error={action.error} />
    </div>
  );
}

/** CS 팀장의 재검토 할 일: 예정일이 오늘이거나 지난 활성 표시. */
export function CautionReviewList() {
  const reviews = useLoad(() => crm.cautionReviews(), []);
  if (reviews.loading && !reviews.data) return <Loading lines={2} />;
  if (reviews.error && !reviews.data) return <Problem error={reviews.error} retry={reviews.reload} />;
  const items = reviews.data?.items ?? [];
  if (!items.length) return <p className="note">재검토할 주의 표시가 없어요.</p>;
  return (
    <div className="rows">
      {items.map((flag) => (
        <Link key={flag.id} className="row" href={`/customers/${flag.customerId}`}>
          <span className="name">고객 {flag.customerId}</span><span className="pill rose">{cautionReasonLabel[flag.reasonCode] ?? "주의"}</span>
          <span className="meta num">예정 {flag.reviewDueOn}</span><span className="meta">{flag.protectedUserName ?? ""}</span>
        </Link>
      ))}
    </div>
  );
}

/** 상담 상세의 인수인계: 담당자를 바꾸며 요청·한 일·주의·근거를 내부 메모와 기록으로 남긴다. 보호 대상 직원에게는 서버가 막는다. */
export function HandoffForm({ conversationId, onDone }: { conversationId: string; onDone: () => Promise<void> }) {
  const candidates = useLoad(() => crm.assigneeCandidates(), []);
  const [open, setOpen] = useState(false);
  const [to, setTo] = useState("");
  const [reason, setReason] = useState("");
  const [request, setRequest] = useState("");
  const [doneSoFar, setDoneSoFar] = useState("");
  const [cautions, setCautions] = useState("");
  const [evidenceRefs, setEvidenceRefs] = useState("");
  const action = useAction();
  if (!open) return <button className="btn small" style={{ marginTop: 8 }} onClick={() => setOpen(true)}>인수인계</button>;
  async function submit(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() => crm.handoff(conversationId, {
      toUserId: to || null, reason: reason.trim(), request: request.trim(), doneSoFar: doneSoFar.trim(), cautions: cautions.trim(), evidenceRefs: evidenceRefs.trim(),
    }));
    if (ok) { setOpen(false); setReason(""); setRequest(""); setDoneSoFar(""); setCautions(""); setEvidenceRefs(""); await onDone(); }
  }
  return (
    <form className="stack-form" onSubmit={submit} aria-label="인수인계">
      <label className="field">받는 사람<select value={to} onChange={(e) => setTo(e.target.value)}>
        <option value="">팀장 대기열</option>
        {(candidates.data?.items ?? []).filter((m) => m.availableForAssignment)
          .map((m) => <option key={m.userId} value={m.userId}>{m.displayName} · {roleLabel[m.role] ?? "직원"}</option>)}
      </select></label>
      <label className="field">넘기는 이유<input required maxLength={1000} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <label className="field">고객 요청<textarea required maxLength={1000} value={request} onChange={(e) => setRequest(e.target.value)} /></label>
      <label className="field">지금까지 한 일<textarea maxLength={1000} value={doneSoFar} onChange={(e) => setDoneSoFar(e.target.value)} /></label>
      <label className="field">주의할 점<textarea maxLength={1000} value={cautions} onChange={(e) => setCautions(e.target.value)} /></label>
      <label className="field">근거(주문·상담 번호 등)<input maxLength={1000} value={evidenceRefs} onChange={(e) => setEvidenceRefs(e.target.value)} /></label>
      <div className="inline-panel">
        <button className="btn small primary" disabled={action.busy || !reason.trim() || !request.trim()}>{action.busy ? "넘기는 중" : "인수인계"}</button>
        <button type="button" className="btn small" onClick={() => setOpen(false)}>닫기</button>
      </div>
      <InlineProblem error={action.error ?? candidates.error} />
    </form>
  );
}

export function HandoffHistory({ conversationId }: { conversationId: string }) {
  const list = useLoad(() => crm.handoffs(conversationId), [conversationId]);
  const items: Handoff[] = list.data?.items ?? [];
  if (list.error && !list.data) return <InlineProblem error={list.error} />;
  if (!items.length) return null;
  return (
    <details style={{ marginTop: 8 }}>
      <summary>인수인계 기록 {items.length}건</summary>
      <ol className="rows">
        {items.map((h) => (
          <li key={h.id} className="row"><span>{h.from ?? "미배정"} → {h.to ?? "팀장 대기열"}</span>
            <span className="meta">{h.reason} · 요청: {h.request}{h.cautions ? ` · 주의: ${h.cautions}` : ""}</span>
            <span className="meta num">{formatDateTime(h.createdAt)}</span></li>
        ))}
      </ol>
    </details>
  );
}

const viewLabel: Record<WorkViewName, string> = { REFUND: "환불", APPROVAL: "승인 대기", CAUTION: "주의 고객" };

/** 고정 업무 보기 3개. 한 쪽 50건, "더 보기"로 다음 쪽. 보기·회사가 바뀌면 처음부터 다시 받고 늦게 온 이전 응답은 버린다. */
export function WorkViews({ onPick, picked }: { onPick: (conversationId: string) => void; picked: string | null }) {
  const { can, generation } = useSession();
  const allowed = can("WORK_VIEW_READ");
  const [view, setView] = useState<WorkViewName>("REFUND");
  const [scope, setScope] = useState<WorkViewPage["scope"] | null>(null);
  const [items, setItems] = useState<WorkViewItem[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const more = useAction();
  const ticket = useRef(0);

  const load = useCallback(async (after: string | null) => {
    const mine = after ? ticket.current : ++ticket.current;
    if (!after) { setItems([]); setCursor(null); setLoading(true); setError(null); }
    try {
      const page = await crm.workView(view, 50, after);
      if (mine !== ticket.current) return;
      setScope(page.scope);
      setItems((current) => after ? [...current, ...page.items] : page.items);
      setCursor(page.page.hasNext ? page.page.nextCursor ?? null : null);
    } catch (failure) {
      if (mine !== ticket.current) return;
      if (after) throw failure;
      setError(failure);
    } finally {
      if (!after && mine === ticket.current) setLoading(false);
    }
  }, [view]);

  useEffect(() => { if (allowed) void load(null); }, [load, generation, allowed]);
  if (!allowed) return null;

  return (
    <section className="card rise" aria-label="업무 보기">
      <div className="card-head"><h2>업무 보기</h2>{scope && <span className="sub">{scope === "PERSONAL" ? "내 담당만" : "팀 전체"}</span>}</div>
      <div className="inline-panel" role="tablist">
        {(Object.keys(viewLabel) as WorkViewName[]).map((name) => (
          <button key={name} role="tab" aria-selected={view === name} className={`btn small ${view === name ? "primary" : ""}`} onClick={() => setView(name)}>{viewLabel[name]}</button>
        ))}
      </div>
      {loading ? <Loading lines={3} /> : error ? <Problem error={error} retry={() => void load(null)} /> : !items.length
        ? <Empty title={`${viewLabel[view]} 보기에 해당하는 상담이 없어요`} mascot={false} /> : (
          <>
            <div className="rows">
              {items.map((item) => (
                <button key={`${item.approvalId ?? item.cautionId ?? ""}-${item.conversationId}`} className={`row row-button ${picked === item.conversationId ? "picked" : ""}`}
                  aria-pressed={picked === item.conversationId} onClick={() => onPick(item.conversationId)}>
                  <span><span className="name">상담 {item.conversationId}</span><span className="meta" style={{ display: "block" }}>고객 {item.customerId}</span></span>
                  <span className="meta">{workViewDetail(view, item)}</span>
                  <span className="meta">{item.assigneeName ?? "미배정"}</span>
                </button>
              ))}
            </div>
            <div className="more-row" aria-live="polite">
              {cursor ? <button className="btn small" disabled={more.busy} onClick={() => void more.run(() => load(cursor))}>{more.busy ? "불러오는 중" : "더 보기"}</button>
                : <span className="muted">목록 끝이에요</span>}
              <InlineProblem error={more.error} />
            </div>
          </>
        )}
    </section>
  );
}

function workViewDetail(view: WorkViewName, item: WorkViewItem): string {
  if (view === "REFUND") {
    return [item.refundDueOn ? `환급 기한 ${item.refundDueOn}` : "기한 기록 없음", item.confirmedType && `확정 유형 ${item.confirmedType}`,
      item.openClaims ? `미결 취소 ${item.openClaims}건` : null, item.approvalPending && "승인 대기"].filter(Boolean).join(" · ");
  }
  if (view === "APPROVAL") {
    return [item.expired ? "만료됨" : item.expiresAt ? `만료 ${formatDateTime(item.expiresAt)}` : "만료 없음",
      item.amountKrw !== undefined && `${item.amountKrw.toLocaleString("ko-KR")}원`, item.requiredAuthority === "MANAGER" ? "팀장 승인" : "담당자 확인",
      item.requester && `요청 ${item.requester}`, item.requestedByMe && "내가 요청(승인 불가)"].filter(Boolean).join(" · ");
  }
  return [cautionReasonLabel[item.reasonCode ?? ""] ?? "주의", item.reviewDueOn && `재검토 ${item.reviewDueOn}`, item.guidance && `안내: ${item.guidance}`]
    .filter(Boolean).join(" · ");
}

