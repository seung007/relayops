"use client";

import {
  Bot, Check, ChevronRight, CircleAlert, Clock3, Inbox, LoaderCircle,
  MessageSquareText, Package, Pencil, RefreshCw, Search, Send, ShieldCheck,
  Star, Trash2, UserRound, UsersRound, X,
} from "lucide-react";
import { FormEvent, useCallback, useEffect, useMemo, useState } from "react";
import { api, setConsoleActor } from "@/lib/api";
import type {
  Cancellation, ConsoleBootstrap, ConversationDetail, CustomerBootstrap,
  Member, Message, QueueKey, Summary,
} from "@/lib/contracts";

const queues: Array<{ key: QueueKey; label: string }> = [
  { key: "ALL", label: "전체 상담" },
  { key: "AI_PROCESSING", label: "AI 처리 중" },
  { key: "HUMAN_RESPONSE_REQUIRED", label: "사람 응답 필요" },
  { key: "APPROVAL_PENDING", label: "승인 대기" },
  { key: "EXECUTION_FAILED", label: "실행 실패" },
  { key: "RESOLUTION_CONFIRMATION", label: "해결 확인" },
  { key: "CLOSED", label: "종료" },
];

const statusLabel: Record<string, string> = {
  IN_PROGRESS: "진행 중", SNOOZED: "고객 대기", RESOLVED: "해결 확인", CLOSED: "종료",
};
const actorLabel: Record<string, string> = {
  AI: "AI", CUSTOMER: "고객", AGENT: "상담사", TEAM_LEAD: "팀장", SYSTEM: "시스템",
};

function time(value?: string) {
  if (!value) return "";
  return new Intl.DateTimeFormat("ko-KR", { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }).format(new Date(value));
}

function ErrorBar({ error, clear }: { error: string; clear: () => void }) {
  if (!error) return null;
  return <div className="error-bar"><CircleAlert size={16} /><span>{error}</span><button onClick={clear} aria-label="오류 닫기"><X size={16} /></button></div>;
}

function StatusPill({ status }: { status: string }) {
  return <span className={`status status-${status.toLowerCase()}`}>{statusLabel[status] ?? status}</span>;
}

function AppRail({ mode, setMode }: { mode: "console" | "customer"; setMode: (mode: "console" | "customer") => void }) {
  return (
    <nav className="app-rail" aria-label="제품 영역">
      <div className="brand-mark">R</div>
      <button className={mode === "console" ? "active" : ""} onClick={() => setMode("console")} title="상담 운영"><Inbox /></button>
      <button className={mode === "customer" ? "active" : ""} onClick={() => setMode("customer")} title="고객 화면"><UserRound /></button>
      <span className="rail-spacer" />
      <div className="avatar">팀</div>
    </nav>
  );
}

function QueuePanel({ data, queue, setQueue, selected, setSelected, reload, actorId, setActorId, className = "" }: {
  data: ConsoleBootstrap | null; queue: QueueKey; setQueue: (q: QueueKey) => void;
  selected?: number; setSelected: (id: number) => void; reload: () => void;
  actorId: number; setActorId: (id: number) => void; className?: string;
}) {
  const [query, setQuery] = useState("");
  const cases = useMemo(() => (data?.conversations ?? []).filter(item =>
    `${item.customerName} ${item.subject}`.toLowerCase().includes(query.toLowerCase())), [data, query]);
  return <aside className={`queue-panel ${className}`}>
    <header className="panel-title"><div><span>상담 운영</span><strong>상담함</strong></div><button onClick={reload} title="새로고침"><RefreshCw size={18} /></button></header>
    <label className="search-box">작업자<select value={actorId} onChange={e => setActorId(Number(e.target.value))}>
      {(data?.members ?? []).map(member => <option key={member.id} value={member.id}>{member.display_name} · {member.role === "AGENT" ? "상담사" : "팀장"}</option>)}
    </select></label>
    <div className="queue-tabs">
      {queues.map(item => <button key={item.key} className={queue === item.key ? "active" : ""} onClick={() => setQueue(item.key)}>
        <span>{item.label}</span><b>{data?.queueCounts?.[item.key] ?? 0}</b>
      </button>)}
    </div>
    <label className="search-box"><Search size={16} /><input value={query} onChange={e => setQuery(e.target.value)} placeholder="고객 또는 상담 검색" /></label>
    <div className="case-list">
      {cases.map(item => <button key={item.id} onClick={() => setSelected(item.id)} className={`case-row ${selected === item.id ? "selected" : ""}`}>
        <span className="case-top"><strong>{item.customerName}</strong><time>{time(item.updatedAt)}</time></span>
        <span className="case-subject">{item.subject}</span>
        <span className="case-meta"><StatusPill status={item.status} />{item.responseRequired && <i>응답 필요</i>}{item.approvalAuthority && <i>{item.approvalAuthority === "AGENT" ? "상담사 실행 확인" : "팀장 예외 승인"}</i>}{item.unread && <em aria-label="안 읽음" />}</span>
      </button>)}
      {!cases.length && <div className="empty-small">이 상담함에는 Case가 없습니다.</div>}
    </div>
  </aside>;
}

function MessageBubble({ message, actorId, onChanged }: { message: Message; actorId: number; onChanged: (data: ConversationDetail) => void }) {
  const [editing, setEditing] = useState(false);
  const [body, setBody] = useState(message.body);
  const mine = message.senderType === "AGENT" && message.senderId === actorId && message.generatedBy === "HUMAN";
  const canDelete = actorId > 0 && message.senderType === "AGENT" && message.generatedBy === "HUMAN" && !message.deletedAt;
  async function save() { onChanged(await api.editMessage(message.id, body)); setEditing(false); }
  return <article className={`message ${message.senderType.toLowerCase()} ${message.internal ? "internal" : ""}`}>
    <div className="message-label">
      <strong>{message.senderType === "CUSTOMER" ? "고객" : message.generatedBy === "AI" ? "AI 자동 응답" : message.senderType === "SYSTEM" ? "시스템" : "상담사"}</strong>
      <time>{time(message.createdAt)}</time>{message.editedAt && <span>수정됨</span>}
      {mine && <button title="메시지 수정" onClick={() => setEditing(true)}><Pencil size={14} /></button>}
      {canDelete && <button title="메시지 삭제" onClick={async () => { if (confirm("메시지를 삭제할까요? 이력은 감사 로그에 남습니다.")) onChanged(await api.deleteMessage(message.id)); }}><Trash2 size={14} /></button>}
    </div>
    {editing ? <div className="edit-row"><input value={body} onChange={e => setBody(e.target.value)} /><button onClick={save}><Check size={16} /></button><button onClick={() => setEditing(false)}><X size={16} /></button></div>
      : <div className="bubble">{message.body}</div>}
  </article>;
}

function ConversationPanel({ detail, actorId, onChanged, className = "" }: { detail: ConversationDetail | null; actorId: number; onChanged: (d: ConversationDetail) => void; className?: string }) {
  const [body, setBody] = useState("");
  const [internal, setInternal] = useState(false);
  if (!detail) return <main className={`conversation-panel empty ${className}`}><MessageSquareText /><strong>상담을 선택하세요</strong><span>Case의 대화와 처리 상태를 확인할 수 있습니다.</span></main>;
  const c = detail.conversation;
  async function submit(event: FormEvent) {
    event.preventDefault(); if (!body.trim()) return;
    onChanged(await api.reply(c.id, body, internal)); setBody("");
  }
  return <main className={`conversation-panel ${className}`}>
    <header className="conversation-head">
      <div><h1>{c.subject}</h1><span>Case #{c.id} · 고객 #{c.customerId}</span></div>
      <StatusPill status={c.status} />
    </header>
    <div className="responsibility-bar"><span>다음 행동</span><strong>{actorLabel[c.nextActor] ?? c.nextActor}</strong>{c.nextResponseDueAt && <time><Clock3 size={14} /> {time(c.nextResponseDueAt)}</time>}</div>
    <div className="messages">
      {detail.messages.map(message => <MessageBubble key={message.id} message={message} actorId={actorId} onChanged={onChanged} />)}
    </div>
    {c.status !== "CLOSED" && <form className="composer" onSubmit={submit}>
      <div className="composer-mode"><button type="button" className={!internal ? "active" : ""} onClick={() => setInternal(false)}>고객 답변</button><button type="button" className={internal ? "active" : ""} onClick={() => setInternal(true)}>내부 메모</button></div>
      <textarea value={body} onChange={e => setBody(e.target.value)} placeholder={internal ? "팀에 남길 메모" : "고객에게 보낼 답변"} />
      <button className="send-button" aria-label="보내기"><Send size={18} /></button>
    </form>}
  </main>;
}

function ContextPanel({ detail, data, changed, reload, className = "" }: {
  detail: ConversationDetail | null; data: ConsoleBootstrap | null;
  changed: (d: ConversationDetail) => void; reload: () => void; className?: string;
}) {
  if (!detail) return <aside className={`context-panel empty ${className}`}><ShieldCheck /><strong>업무 맥락</strong><span>주문, 정책과 승인 업무가 여기에 표시됩니다.</span></aside>;
  const c = detail.conversation;
  const commerce = detail.commerce;
  const pending = commerce?.cancellations?.find(item => item.approvalStatus === "PENDING");
  async function updateStatus(status: string) {
    const extra = status === "SNOOZED" ? { waitReason: "고객 추가 정보 대기", snoozeUntil: new Date(Date.now() + 48 * 3600_000).toISOString() } : {};
    changed(await api.status(c.id, status, `콘솔에서 ${statusLabel[status]} 상태로 변경`, extra)); reload();
  }
  return <aside className={`context-panel ${className}`}>
    <header className="panel-title"><div><span>업무 맥락</span><strong>처리와 근거</strong></div></header>
    <section className="context-section"><h2>담당과 진행</h2>
      <label>담당 상담사<select value={c.assignedUserId ?? ""} onChange={async e => { changed(await api.assign(c.id, e.target.value ? Number(e.target.value) : null)); reload(); }}>
        <option value="">팀장 배정 대기</option>
        {data?.members.filter(member => member.role === "AGENT" && member.available_for_assignment).map(member => <option key={member.id} value={member.id}>{member.display_name}</option>)}
      </select></label>
      <div className="state-actions">
        {c.status === "IN_PROGRESS" && <><button onClick={() => updateStatus("SNOOZED")}>고객 대기</button><button onClick={() => updateStatus("RESOLVED")}>해결 요청</button></>}
        {c.status === "SNOOZED" && <button onClick={() => updateStatus("IN_PROGRESS")}>상담 재개</button>}
      </div>
    </section>
    {c.handoffReason && <section className="context-section warning"><h2>사람 이관</h2><p>{c.handoffReason}</p></section>}
    <section className="context-section"><h2>주문 정보</h2>
      {(commerce?.orders ?? []).map(order => <div className="order-line" key={String(order.id)}><Package size={18} /><div><strong>{String(order.order_number)}</strong><span>{String(order.status)} · {Number(order.amount).toLocaleString()}원</span></div></div>)}
      {!commerce?.orders?.length && <p className="muted">연결된 주문이 없습니다.</p>}
    </section>
    {pending && <ApprovalBox approval={pending} canDecide={canDecide(pending, data?.currentUser, c.assignedUserId)} onDone={async () => { await reload(); }} />}
    <section className="context-section"><h2>적용 정책</h2>{(commerce?.policies ?? []).map(policy => <div className="policy" key={String(policy.policy_version_id)}><ShieldCheck size={16} /><div><strong>{String(policy.title)}</strong><span>v{String(policy.version)}</span></div></div>)}</section>
  </aside>;
}

// ADR-038: 표준 전체 취소는 담당 상담사가 실행 확인, 위임 한도 초과는 팀장이 예외 승인. 최종 권한 검사는 Java가 한다.
function canDecide(approval: Cancellation, user: Member | undefined, assignedUserId?: number) {
  if (!user) return false;
  if (approval.requiredAuthority === "MANAGER") return user.role === "MANAGER" || user.role === "ADMIN";
  return assignedUserId !== undefined && assignedUserId !== null && user.id === assignedUserId;
}

function ApprovalBox({ approval, canDecide, onDone }: { approval: Cancellation; canDecide: boolean; onDone: () => void }) {
  const manager = approval.requiredAuthority === "MANAGER";
  const title = manager ? "팀장 예외 승인 필요" : "담당 상담사 실행 확인 필요";
  const guide = manager ? "상담사 위임 한도를 넘는 거래입니다. 팀장이 결정합니다." : "표준 전체 취소입니다. 이 Case의 담당 상담사가 주문 상태와 정책을 확인한 뒤 실행합니다.";
  return <section className="context-section approval"><h2>{title}</h2><p>{guide}</p>
    {canDecide
      ? <div><button className="danger" onClick={async () => { await api.decide(approval.approvalId, "REJECTED"); onDone(); }}>거절</button><button className="primary" onClick={async () => { await api.decide(approval.approvalId, "APPROVED"); onDone(); }}>{manager ? "승인 후 실행" : "확인 후 실행"}</button></div>
      : <p className="muted">{manager ? "팀장 권한이 필요합니다." : "담당 상담사를 배정하면 그 상담사가 결정할 수 있습니다."}</p>}
  </section>;
}

function ConsoleView({ onError }: { onError: (e: string) => void }) {
  const [queue, setQueue] = useState<QueueKey>("ALL");
  const [data, setData] = useState<ConsoleBootstrap | null>(null);
  const [selected, setSelected] = useState<number>();
  const [detail, setDetail] = useState<ConversationDetail | null>(null);
  const [mobilePane, setMobilePane] = useState<"list" | "conversation" | "context">("list");
  const [actorId, setActorId] = useState(1);
  const loadList = useCallback(async () => {
    setConsoleActor(actorId);
    try { const next = await api.consoleBootstrap(queue); setData(next); setSelected(current => current ?? next.conversations[0]?.id); }
    catch (e) { onError((e as Error).message); }
  }, [queue, actorId, onError]);
  const loadDetail = useCallback(async () => {
    if (!selected) { setDetail(null); return; }
    try { setDetail(await api.consoleDetail(selected)); } catch (e) { onError((e as Error).message); }
  }, [selected, actorId, onError]);
  useEffect(() => { void loadList(); }, [loadList]);
  useEffect(() => { void loadDetail(); }, [loadDetail]);
  return <div className="workspace console-grid">
    <div className="mobile-switcher"><button className={mobilePane === "list" ? "active" : ""} onClick={() => setMobilePane("list")}>목록</button><button className={mobilePane === "conversation" ? "active" : ""} onClick={() => setMobilePane("conversation")}>대화</button><button className={mobilePane === "context" ? "active" : ""} onClick={() => setMobilePane("context")}>업무</button></div>
    <QueuePanel className={mobilePane !== "list" ? "mobile-hidden" : ""} data={data} queue={queue} setQueue={setQueue} selected={selected} setSelected={id => { setSelected(id); setMobilePane("conversation"); }} reload={loadList} actorId={actorId} setActorId={id => { setConsoleActor(id); setActorId(id); }} />
    <ConversationPanel className={mobilePane !== "conversation" ? "mobile-hidden" : ""} detail={detail} actorId={data?.currentUser.id ?? 1} onChanged={d => { setDetail({ ...d, commerce: detail?.commerce }); void loadList(); }} />
    <ContextPanel className={mobilePane !== "context" ? "mobile-hidden" : ""} detail={detail} data={data} changed={d => setDetail({ ...d, commerce: detail?.commerce })} reload={async () => { await loadList(); await loadDetail(); }} />
  </div>;
}

function CustomerView({ onError }: { onError: (e: string) => void }) {
  const [data, setData] = useState<CustomerBootstrap | null>(null);
  const [selected, setSelected] = useState<number>();
  const [detail, setDetail] = useState<ConversationDetail | null>(null);
  const [subject, setSubject] = useState(""); const [message, setMessage] = useState(""); const [reply, setReply] = useState("");
  const [score, setScore] = useState(0); const [sent, setSent] = useState(false);
  const [mobilePane, setMobilePane] = useState<"start" | "detail">("start");
  const load = useCallback(async () => { try { const next = await api.customerBootstrap(); setData(next); const first = next.conversations[0]?.id as number | undefined; setSelected(current => current ?? first); } catch (e) { onError((e as Error).message); } }, [onError]);
  const loadDetail = useCallback(async () => { if (selected) try { setDetail(await api.customerDetail(selected)); } catch (e) { onError((e as Error).message); } }, [selected, onError]);
  useEffect(() => { void load(); }, [load]);
  useEffect(() => { void loadDetail(); const id = setInterval(() => void loadDetail(), 3000); return () => clearInterval(id); }, [loadDetail]);
  async function create(event: FormEvent) { event.preventDefault(); try { const next = await api.createCase(subject, message, detail?.conversation.status === "CLOSED" ? detail.conversation.id : undefined); setSubject(""); setMessage(""); setSelected(next.conversation.id); setDetail(next); await load(); } catch (e) { onError((e as Error).message); } }
  const customerName = String(data?.customer?.name ?? "고객");
  return <div className="workspace customer-grid">
    <div className="mobile-switcher"><button className={mobilePane === "start" ? "active" : ""} onClick={() => setMobilePane("start")}>문의·목록</button><button className={mobilePane === "detail" ? "active" : ""} onClick={() => setMobilePane("detail")}>진행 상태</button></div>
    <aside className={`customer-start ${mobilePane !== "start" ? "mobile-hidden" : ""}`}><header className="panel-title"><div><span>{customerName}님</span><strong>무엇을 도와드릴까요?</strong></div></header>
      <form className="intake-form" onSubmit={create}><label>문의 제목<input required maxLength={160} value={subject} onChange={e => setSubject(e.target.value)} placeholder="예: 주문을 취소하고 싶어요" /></label><label>문의 내용<textarea required maxLength={4000} value={message} onChange={e => setMessage(e.target.value)} placeholder="확인에 필요한 내용을 적어주세요." /></label><button className="primary">문의 접수 <ChevronRight size={17} /></button></form>
      <div className="customer-cases"><h2>내 문의</h2>{(data?.conversations ?? []).map(item => <button key={String(item.id)} className={selected === item.id ? "active" : ""} onClick={() => { setSelected(Number(item.id)); setMobilePane("detail"); }}><div><strong>{String(item.subject)}</strong><span>{time(String(item.updated_at))}</span></div><StatusPill status={String(item.status)} /></button>)}</div>
    </aside>
    <main className={`customer-detail ${mobilePane !== "detail" ? "mobile-hidden" : ""}`}>
      {!detail ? <div className="empty"><MessageSquareText /><strong>문의 내용을 선택하세요</strong></div> : <>
        <header className="customer-head"><div><span>문의 #{detail.conversation.id}</span><h1>{detail.conversation.subject}</h1></div><StatusPill status={detail.conversation.status} /></header>
        <div className="customer-progress"><span className="done"><Check />접수</span><i /><span className={detail.conversation.status !== "IN_PROGRESS" ? "done" : "current"}><Bot />처리</span><i /><span className={["RESOLVED", "CLOSED"].includes(detail.conversation.status) ? "done" : ""}><ShieldCheck />해결 확인</span></div>
        <div className="customer-messages">{detail.messages.filter(m => !m.internal && m.senderType !== "SYSTEM").map(m => <MessageBubble key={m.id} message={m} actorId={-1} onChanged={() => undefined} />)}</div>
        {detail.conversation.status === "IN_PROGRESS" || detail.conversation.status === "SNOOZED" ? <form className="customer-reply" onSubmit={async e => { e.preventDefault(); if (!reply.trim()) return; try { const next = await api.customerMessage(detail.conversation.id, reply); setDetail(next); setReply(""); } catch (error) { onError((error as Error).message); } }}><input value={reply} onChange={e => setReply(e.target.value)} placeholder="추가 내용을 입력하세요" /><button aria-label="메시지 보내기"><Send size={18} /></button></form> : null}
        {detail.conversation.status === "RESOLVED" && <div className="resolution-box"><strong>문의가 해결되었나요?</strong><p>해결 여부를 알려주시면 상담을 정확하게 마무리할 수 있습니다.</p><div><button onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, false, "추가 확인이 필요합니다.")); await load(); } catch (e) { onError((e as Error).message); } }}>아직 해결되지 않았어요</button><button className="primary" onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, true)); await load(); } catch (e) { onError((e as Error).message); } }}>해결됐어요</button></div></div>}
        {detail.conversation.status === "CLOSED" && !sent && <div className="satisfaction"><strong>이번 상담은 어떠셨나요?</strong><div>{[1,2,3,4,5].map(value => <button key={value} onClick={() => setScore(value)} className={value <= score ? "active" : ""} aria-label={`${value}점`}><Star size={24} /></button>)}</div><button disabled={!score} onClick={async () => { try { await api.satisfaction(detail.conversation.id, score, ""); setSent(true); } catch (e) { onError((e as Error).message); } }}>평가 보내기</button></div>}
      </>}
    </main>
  </div>;
}

export default function Home() {
  const [mode, setMode] = useState<"console" | "customer">("console");
  const [error, setError] = useState("");
  const report = useCallback((message: string) => setError(message), []);
  return <div className="app-shell"><AppRail mode={mode} setMode={setMode} /><ErrorBar error={error} clear={() => setError("")} />{mode === "console" ? <ConsoleView onError={report} /> : <CustomerView onError={report} />}</div>;
}
