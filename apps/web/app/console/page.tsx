"use client";

// 상담 작업대: 고객 서비스는 관계의 첫 접점이다. 상담을 읽고 답하고 상태를 바꾸며, 같은 문제 재문의를 직원이 확인해 관계 위험으로 잇는다.
// 목록·상세 범위는 서버가 정한다(담당자는 자기 담당 상담과 근거 고객만). 모델 제안은 참고용이며 처리 경로·자동 발송을 바꾸지 않는다.
import Link from "next/link";
import { FormEvent, useState } from "react";
import { crm, type TypeSuggestion } from "@/lib/crm-api";
import type { ConversationDetail } from "@/lib/contracts";
import type { ConversationSummaryView } from "@/lib/session-types";
import { dueText } from "@/lib/crm-ui";
import { roleLabel, useSession } from "@/lib/session";
import { formatDateTime, PageHead } from "@/lib/shell";
import { Empty, Forbidden, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";
import { useConversationPages } from "@/lib/use-pages";
import { CautionReviewList, HandoffForm, HandoffHistory, WorkViews } from "@/lib/caution";

const statusLabel: Record<string, string> = { IN_PROGRESS: "진행 중", SNOOZED: "고객 대기", RESOLVED: "해결됨", CLOSED: "종료" };
const statusPill: Record<string, string> = { IN_PROGRESS: "sky", SNOOZED: "butter", RESOLVED: "mint", CLOSED: "" };
const outcomeLabel: Record<string, string> = { CONFIRMED_RESOLVED: "고객 해결 확인", ASSUMED_RESOLVED: "해결로 봄(응답 없음)", FAILED: "해결 못 함" };

export default function ConsolePage() {
  const { can, generation } = useSession();
  const [picked, setPicked] = useState<string | null>(null);
  const [version, setVersion] = useState(0);
  const list = useConversationPages(can("CONVERSATION_READ"), "ALL", undefined, `${generation}:${version}`);
  if (!can("CONVERSATION_READ") && !can("CONVERSATION_TYPE_READ")) return <div className="page"><PageHead crumb="상담" title="상담" /><Forbidden /></div>;
  const items = list.items;
  const total = list.first?.queueCounts?.ALL;

  return (
    <div className="page">
      <PageHead crumb="상담" title="상담 작업대" desc="고객 문의를 읽고 답하며, 같은 문제로 다시 온 문의는 직원이 확인해 관계 위험에 반영해요." />
      <div className="grid-2 console-split">
        <section className="card rise">
          <div className="card-head"><h2>상담 목록</h2>
            {list.first?.unassignedOpenCount !== undefined && <span className="sub">팀 미배정 {list.first.unassignedOpenCount}건</span>}
            {total !== undefined && <span className="sub num">{items.length} / {total}건</span>}
          </div>
          {!can("CONVERSATION_READ") ? <Forbidden /> : list.loading && !list.first ? <Loading lines={4} /> : list.error && !list.first
            ? <Problem error={list.error} retry={list.reload} /> : !items.length ? <Empty title="볼 수 있는 상담이 없어요" mascot={false} /> : (
              <>
                <div className="rows">
                  {items.map((item) => <ConversationRow key={item.id} item={item} picked={picked === String(item.id)} onPick={() => setPicked(String(item.id))} />)}
                </div>
                <div className="more-row" aria-live="polite">
                  {list.hasNext
                    ? <button className="btn small" onClick={() => void list.more()} disabled={list.loadingMore}>{list.loadingMore ? "불러오는 중" : "더 보기"}</button>
                    : <span className="muted">목록 끝이에요</span>}
                  <InlineProblem error={list.moreError} />
                </div>
              </>
            )}
        </section>
        <aside className="stack">
          <WorkViews picked={picked} onPick={setPicked} />
          {can("CAUTION_MANAGE") && <section className="card rise"><div className="k">주의 표시 재검토</div><CautionReviewList key={`${generation}:${version}`} /></section>}
          {picked ? <ConversationPanel key={picked} id={picked} onChanged={() => setVersion((n) => n + 1)} />
            : <section className="card rise"><Empty title="왼쪽에서 상담을 고르세요" mascot={false} /></section>}
          {can("CONVERSATION_TYPE_READ") && <TypeCard conversationId={picked} />}
        </aside>
      </div>
    </div>
  );
}

function ConversationRow({ item, picked, onPick }: { item: ConversationSummaryView; picked: boolean; onPick: () => void }) {
  const due = item.nextResponseDueAt ? dueText(item.nextResponseDueAt) : null;
  return (
    <button className={`row row-button ${picked ? "picked" : ""}`} aria-pressed={picked} onClick={onPick}>
      <span><span className="name">{item.customerName}</span><span className="meta" style={{ display: "block" }}>{item.subject}</span></span>
      <span className="meta">{item.approvalPending ? <span className="pill rose">승인 대기</span> : item.responseRequired ? <span className="pill sky">응답 필요</span>
        : <span className={`pill ${statusPill[item.status] ?? ""}`}>{statusLabel[item.status] ?? "상태 확인"}</span>}</span>
      <span className="meta num">{due ? (due.late ? <b style={{ color: "var(--red)" }}>{due.text}</b> : due.text) : ""}</span>
      <span className="meta">{item.assigneeName ?? "미배정"}</span>
    </button>
  );
}

function ConversationPanel({ id, onChanged }: { id: string; onChanged: () => void }) {
  const { can } = useSession();
  const detail = useLoad(() => crm.conversation(id), [id]);
  if (detail.loading && !detail.data) return <section className="card rise"><Loading lines={4} /></section>;
  if (detail.error && !detail.data) return <section className="card rise"><Problem error={detail.error} retry={detail.reload} /></section>;
  const data = detail.data as ConversationDetail;
  const conversation = data.conversation;
  const reload = async () => { await detail.reload(); onChanged(); };
  const open = conversation.status !== "CLOSED";
  return (
    <section className="card tint-sky rise">
      <div className="k">상담 {conversation.id}</div>
      <h2 style={{ margin: "4px 0 0", fontSize: 18 }}>{conversation.subject}</h2>
      <p className="note">
        <span className={`pill ${statusPill[conversation.status] ?? ""}`}>{statusLabel[conversation.status] ?? "상태 확인"}</span>{" "}
        {conversation.resolutionOutcome && <span className="pill">{outcomeLabel[conversation.resolutionOutcome] ?? "종료 결과"}</span>}{" "}
        <Link className="more-link" href={`/customers/${conversation.customerId}`}>고객 {conversation.customerId} 보기</Link>
      </p>
      <ol className="thread-list" aria-label="대화">
        {data.messages.filter((m) => !m.deletedAt).map((message) => (
          <li key={message.id} className={`bubble-row ${message.senderType === "CUSTOMER" ? "from-customer" : message.internal ? "internal" : "from-staff"}`}>
            <span className="who">{message.senderType === "CUSTOMER" ? "고객" : message.internal ? "내부 메모" : message.generatedBy === "AI" ? "자동 답변" : "직원"}</span>
            <p>{message.body}</p>
            <time className="muted">{formatDateTime(message.createdAt)}</time>
          </li>
        ))}
      </ol>
      {can("CONVERSATION_WRITE") && open && <ReplyForm id={id} onDone={reload} />}
      {can("CONVERSATION_WRITE") && open && <StatusForm id={id} status={conversation.status} onDone={reload} />}
      {can("CONVERSATION_ASSIGN") && <AssignForm id={id} current={conversation.assignedUserId ? String(conversation.assignedUserId) : null} onDone={reload} />}
      {can("CONVERSATION_HANDOFF") && open && <HandoffForm conversationId={id} onDone={reload} />}
      <HandoffHistory key={`${id}:${conversation.assignedUserId ?? ""}`} conversationId={id} />
      {(data.commerce?.cancellations ?? []).filter((c) => c.approvalStatus === "PENDING").map((c) => (
        can("TRANSACTION_APPROVAL_DECIDE") && <ApprovalForm key={c.approvalId} approvalId={c.approvalId} authority={c.requiredAuthority} onDone={reload} />
      ))}
      {can("CONVERSATION_MESSAGE_LINK") && <MessageLinkForm conversationId={id} />}
      {can("RISK_EVIDENCE_CONFIRM") && <ReinquiryForm currentId={id} />}
    </section>
  );
}

function ReplyForm({ id, onDone }: { id: string; onDone: () => Promise<void> }) {
  const [body, setBody] = useState("");
  const [internal, setInternal] = useState(false);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.reply(id, body.trim(), internal))) { setBody(""); await onDone(); }
  }
  return (
    <form className="stack-form" onSubmit={submit}>
      <label className="field">{internal ? "내부 메모(고객에게 보이지 않음)" : "고객에게 답장"}<textarea required maxLength={4000} value={body} onChange={(e) => setBody(e.target.value)} /></label>
      <label className="check"><input type="checkbox" checked={internal} onChange={(e) => setInternal(e.target.checked)} />내부 메모로 남기기</label>
      <button className="btn small primary" disabled={action.busy || !body.trim()}>{action.busy ? "보내는 중" : internal ? "메모 저장" : "답장 보내기"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

function StatusForm({ id, status, onDone }: { id: string; status: string; onDone: () => Promise<void> }) {
  const [next, setNext] = useState(status === "RESOLVED" ? "CLOSED" : "RESOLVED");
  const [outcome, setOutcome] = useState("CONFIRMED_RESOLVED");
  const [reason, setReason] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    const body = { status: next as "RESOLVED" | "CLOSED" | "SNOOZED" | "IN_PROGRESS", reason: reason.trim(),
      ...(next === "CLOSED" ? { resolutionOutcome: outcome } : {}), ...(next === "SNOOZED" ? { waitReason: reason.trim() } : {}) };
    if (await action.run(() => crm.transition(id, body))) { setReason(""); await onDone(); }
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field">상태<select value={next} onChange={(e) => setNext(e.target.value)}>
        {["IN_PROGRESS", "SNOOZED", "RESOLVED", "CLOSED"].filter((s) => s !== status).map((s) => <option key={s} value={s}>{statusLabel[s]}</option>)}
      </select></label>
      {next === "CLOSED" && <label className="field">종료 결과<select value={outcome} onChange={(e) => setOutcome(e.target.value)}>
        {Object.entries(outcomeLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
      </select></label>}
      <label className="field grow">사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !reason.trim()}>{action.busy ? "바꾸는 중" : "상태 바꾸기"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

function AssignForm({ id, current, onDone }: { id: string; current: string | null; onDone: () => Promise<void> }) {
  const candidates = useLoad(() => crm.assigneeCandidates(), []);
  const [assignee, setAssignee] = useState(current ?? "");
  const [reason, setReason] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.assignConversation(id, assignee || null, reason.trim()))) { setReason(""); await onDone(); }
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field">담당<select value={assignee} onChange={(e) => setAssignee(e.target.value)}>
        <option value="">팀 대기열(미배정)</option>
        {(candidates.data?.items ?? []).map((m) => <option key={m.userId} value={m.userId}>{m.displayName} · {roleLabel[m.role] ?? "직원"}{m.availableForAssignment ? "" : " (배정 쉼)"}</option>)}
      </select></label>
      <label className="field grow">배정 사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !reason.trim()}>{action.busy ? "배정 중" : "배정"}</button>
      <InlineProblem error={action.error ?? candidates.error} />
    </form>
  );
}

function ApprovalForm({ approvalId, authority, onDone }: { approvalId: number; authority: string; onDone: () => Promise<void> }) {
  const [reason, setReason] = useState("");
  const [code, setCode] = useState("ALREADY_SHIPPED");
  const action = useAction();
  async function decide(decision: "APPROVED" | "REJECTED") {
    if (await action.run(() => crm.decideApproval(approvalId, decision, reason.trim(), decision === "REJECTED" ? code : undefined))) await onDone();
  }
  return (
    <div className="approval-item" style={{ marginTop: 10 }}>
      <header><span className="pill rose">거래 승인</span><b>취소 요청 {approvalId}</b><span className="pill">{authority === "MANAGER" ? "팀장 예외 승인" : "담당자 실행 확인"}</span></header>
      <div className="context-section">
        <p className="note" style={{ marginTop: 0 }}>승인하면 쇼핑몰 취소를 실행해요(이 환경은 로컬 모의 쇼핑몰). 자기가 요청한 건은 승인할 수 없어요.</p>
        <div className="inline-panel">
          <label className="field grow">사유<input value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} /></label>
          <label className="field">거절 사유<select value={code} onChange={(e) => setCode(e.target.value)}>
            <option value="ALREADY_SHIPPED">이미 출고됨</option><option value="ORDER_NOT_MATCHED">주문 불일치</option>
            <option value="DUPLICATE_REQUEST">중복 요청</option><option value="EXCLUSION_APPLIES">취소 제외 대상</option>
          </select></label>
          <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => void decide("APPROVED")}>승인</button>
          <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void decide("REJECTED")}>거절</button>
        </div>
        <InlineProblem error={action.error} />
      </div>
    </div>
  );
}

/**
 * 흐름 메시지 → 문의 연결: 이 상담 전에 이 고객에게 보낸 흐름 메시지 중 직원이 원인으로 확인한 것을 고른다(서버가 고른 후보만, 번호 직접 입력 없음).
 * 시간이 가깝다는 이유로 미리 고르지 않는다. 상담 하나에 연결 하나.
 */
function MessageLinkForm({ conversationId }: { conversationId: string }) {
  const candidates = useLoad(() => crm.messageLinkCandidates(conversationId), [conversationId]);
  const [picked, setPicked] = useState("");
  const [reason, setReason] = useState("");
  const action = useAction();
  const data = candidates.data;
  if (candidates.error && !data) return <InlineProblem error={candidates.error} />;
  if (!data) return null;
  if (data.linkedMessageAttemptId) return <p className="note">흐름 메시지 {data.linkedMessageAttemptId}번 뒤 문의로 연결돼 있어요.</p>;
  if (!data.items.length) return <p className="note muted">이 상담 전에 이 고객에게 보낸 흐름 메시지가 없어요.</p>;
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.linkMessage(conversationId, picked, reason.trim()))) { setReason(""); await candidates.reload(); }
  }
  return (
    <form className="inline-panel" onSubmit={submit} aria-label="흐름 메시지 연결">
      <label className="field grow">이 문의의 원인이 된 흐름 메시지<select required value={picked} onChange={(e) => setPicked(e.target.value)}>
        <option value="">메시지 고르기</option>
        {data.items.map((m) => <option key={m.messageAttemptId} value={m.messageAttemptId}>{formatDateTime(m.attemptedAt)} · {m.step}차 · {m.templateKey}{m.status === "UNKNOWN" ? " · 접수 결과 미상" : ""}</option>)}
      </select></label>
      <label className="field grow">확인한 이유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !picked || !reason.trim()}>{action.busy ? "잇는 중" : "메시지와 잇기"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

/** 같은 문제 재문의 확인: 이 상담이 이전 상담 종료 뒤 7일 안에 온 같은 문제임을 직원이 확인한다. 이전 상담에 관계 위험 1점이 붙는다. */
function ReinquiryForm({ currentId }: { currentId: string }) {
  const [previous, setPrevious] = useState("");
  const [reason, setReason] = useState("");
  const [result, setResult] = useState<string | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    setResult(null);
    await action.run(async () => {
      const recorded = await crm.confirmReinquiry(previous, currentId, reason.trim());
      setResult(recorded.created ? `이전 상담 ${recorded.conversationId}에 같은 문제 재문의로 기록했어요` : "이미 같은 내용으로 확인돼 있어요");
    });
  }
  return (
    <form className="inline-panel" onSubmit={submit} aria-label="같은 문제 재문의 확인">
      <label className="field">이전 상담 번호<input inputMode="numeric" required value={previous} onChange={(e) => setPrevious(e.target.value.replace(/[^0-9]/g, ""))} /></label>
      <label className="field grow">같은 문제라고 본 이유<input value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !previous}>{action.busy ? "기록 중" : "같은 문제 재문의 확인"}</button>
      {result && <p className="note" role="status" style={{ flexBasis: "100%" }}>{result}</p>}
      <InlineProblem error={action.error} />
    </form>
  );
}

function TypeCard({ conversationId }: { conversationId: string | null }) {
  const { can } = useSession();
  const [view, setView] = useState<TypeSuggestion | null>(null);
  const [choice, setChoice] = useState("");
  const [reason, setReason] = useState("");
  const lookup = useAction();
  const decide = useAction();
  const name = (code: string) => view?.types.find((type) => type.code === code)?.name ?? "기타";
  if (!conversationId) return null;

  async function open() {
    await lookup.run(async () => {
      const next = await crm.typeSuggestion(conversationId!);
      setView(next);
      // 기각된 제안은 미리 고르지 않는다(직접 분류 안내)
      setChoice(next.suggestion && !next.suggestion.rejected ? next.suggestion.suggestedType : next.lastDecision?.type ?? "");
    });
  }

  async function confirm() {
    if (!view || !choice) return;
    const changed = view.suggestion && choice !== view.suggestion.suggestedType;
    const ok = await decide.run(() => crm.decideType(conversationId!, {
      type: choice, sourceRevision: view.sourceRevision, predictionId: view.suggestion?.predictionId, reason: changed ? reason.trim() : undefined,
    }));
    if (ok) setReason("");
    await open();
  }

  const changed = Boolean(view?.suggestion && !view.suggestion.rejected && choice && choice !== view.suggestion.suggestedType);
  const evaluation = view?.suggestion?.evaluation;
  return (
    <section className="card rise">
      <div className="k">상담 유형 확인</div>
      <p className="note">모델 제안은 참고용이에요. 고른 유형은 처리 경로·권한·자동 발송을 바꾸지 않아요.</p>
      {!view ? <button className="btn small" style={{ marginTop: 8 }} disabled={lookup.busy} onClick={() => void open()}>{lookup.busy ? "불러오는 중" : "유형 보기"}</button> : (
        <div className="stack" style={{ marginTop: 8 }}>
          <p className="note">{view.suggestion ? (view.suggestion.rejected
            ? `모델이 확신하지 못해 제안하지 않았어요(가장 가까운 후보: ${name(view.suggestion.suggestedType)}). 아래에서 직접 골라 주세요.`
            : `모델 제안: ${name(view.suggestion.suggestedType)}`) : "지금 글에 대한 모델 제안이 없어요. 직접 골라 주세요."}</p>
          {evaluation && <p className="note muted">
            <span className="pill dev">합성 실험 모델</span> 합성 시험 {evaluation.testSize.toLocaleString("ko-KR")}건 중 {evaluation.accepted}건만 제안했고
            그중 {(evaluation.acceptedAccuracy * 100).toFixed(1)}%가 맞았어요(전체 정확도 {(evaluation.testAccuracy * 100).toFixed(1)}%). 실제 상담 성능이 아니에요.
          </p>}
          {view.lastDecision && <p className="note muted">마지막 확정: {name(view.lastDecision.type)}</p>}
          {can("CONVERSATION_TYPE_DECIDE") && (
            <div className="inline-panel">
              <label className="field">유형<select value={choice} onChange={(event) => setChoice(event.target.value)}>
                <option value="">유형 고르기</option>
                {view.types.map((type) => <option key={type.code} value={type.code}>{type.name}</option>)}
              </select></label>
              {changed && <label className="field grow">제안과 다르게 고른 이유<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>}
              <button className="btn small primary" disabled={decide.busy || !choice || (changed && !reason.trim())} onClick={() => void confirm()}>{decide.busy ? "저장 중" : "확정"}</button>
            </div>
          )}
        </div>
      )}
      <InlineProblem error={lookup.error ?? decide.error} />
    </section>
  );
}
