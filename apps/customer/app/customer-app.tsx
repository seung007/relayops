"use client";

import { Bot, Check, ChevronRight, CircleAlert, MessageSquareText, Send, ShieldCheck, Star, X } from "lucide-react";
import { FormEvent, useCallback, useEffect, useState } from "react";
import { api, setCustomer } from "@/lib/api";
import type { CustomerBootstrap, CustomerDetail, CustomerMessage } from "@/lib/contracts";

const statusLabel: Record<string, string> = {
  IN_PROGRESS: "진행 중", SNOOZED: "고객 대기", RESOLVED: "해결 확인", CLOSED: "종료",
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

// 작성자 표시는 용어집 6절 대응표를 따른다. AI가 쓴 답변을 사람이 쓴 것처럼 보이게 하지 않는다.
function CustomerMessageBubble({ message }: { message: CustomerMessage }) {
  const author = message.senderType === "CUSTOMER" ? "나" : message.generatedBy === "AI" ? "AI 답변" : "상담 담당";
  return <article className={`message ${message.senderType.toLowerCase()}`}>
    <div className="message-label"><strong>{author}</strong><time>{time(message.createdAt)}</time>{message.editedAt && <span>수정됨</span>}</div>
    <div className="bubble">{message.body}</div>
  </article>;
}

function CustomerView({ customerId, onError }: { customerId: number; onError: (e: string) => void }) {
  const [data, setData] = useState<CustomerBootstrap | null>(null);
  const [selected, setSelected] = useState<number>();
  const [detail, setDetail] = useState<CustomerDetail | null>(null);
  const [subject, setSubject] = useState(""); const [message, setMessage] = useState(""); const [reply, setReply] = useState("");
  const [score, setScore] = useState(0); const [sent, setSent] = useState(false);
  const [mobilePane, setMobilePane] = useState<"start" | "detail">("start");
  const load = useCallback(async () => { try { const next = await api.bootstrap(); setData(next); const first = next.conversations[0]?.id as number | undefined; setSelected(current => current ?? first); } catch (e) { onError((e as Error).message); } }, [onError]);
  const loadDetail = useCallback(async () => { if (selected) try { setDetail(await api.detail(selected)); } catch (e) { onError((e as Error).message); } }, [selected, onError]);
  useEffect(() => { void load(); }, [load, customerId]);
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
      {!detail ? <div className="empty"><MessageSquareText /><strong>문의를 고르면 진행 상태가 보여요</strong></div> : <>
        <header className="customer-head"><div><span>문의 #{detail.conversation.id}</span><h1>{detail.conversation.subject}</h1></div><StatusPill status={detail.conversation.status} /></header>
        <div className="customer-progress"><span className="done"><Check />접수</span><i /><span className={detail.conversation.status !== "IN_PROGRESS" ? "done" : "current"}><Bot />처리</span><i /><span className={["RESOLVED", "CLOSED"].includes(detail.conversation.status) ? "done" : ""}><ShieldCheck />해결 확인</span></div>
        <div className="customer-messages">{detail.messages.map(m => <CustomerMessageBubble key={m.id} message={m} />)}</div>
        {detail.conversation.status === "IN_PROGRESS" || detail.conversation.status === "SNOOZED" ? <form className="customer-reply" onSubmit={async e => { e.preventDefault(); if (!reply.trim()) return; try { const next = await api.message(detail.conversation.id, reply); setDetail(next); setReply(""); } catch (error) { onError((error as Error).message); } }}><input value={reply} onChange={e => setReply(e.target.value)} placeholder="추가 내용을 입력하세요" /><button aria-label="메시지 보내기"><Send size={18} /></button></form> : null}
        {detail.conversation.status === "RESOLVED" && <div className="resolution-box"><strong>문의가 해결되었나요?</strong><p>해결 여부를 알려주시면 상담을 정확하게 마무리할 수 있습니다.</p><div><button onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, false, "추가 확인이 필요합니다.")); await load(); } catch (e) { onError((e as Error).message); } }}>아직 해결되지 않았어요</button><button className="primary" onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, true)); await load(); } catch (e) { onError((e as Error).message); } }}>해결됐어요</button></div></div>}
        {detail.conversation.status === "CLOSED" && !sent && <div className="satisfaction"><strong>이번 상담은 어떠셨나요?</strong><div>{[1,2,3,4,5].map(value => <button key={value} onClick={() => setScore(value)} className={value <= score ? "active" : ""} aria-label={`${value}점`}><Star size={24} /></button>)}</div><button disabled={!score} onClick={async () => { try { await api.satisfaction(detail.conversation.id, score, ""); setSent(true); } catch (e) { onError((e as Error).message); } }}>평가 보내기</button></div>}
      </>}
    </main>
  </div>;
}

export function CustomerApp({ customerIds }: { customerIds: number[] }) {
  const [customerId, setCustomerId] = useState(customerIds[0]);
  const [error, setError] = useState("");
  const report = useCallback((message: string) => setError(message), []);
  setCustomer(customerId);
  return <div className="customer-shell">
    <div className="demo-customer-bar">
      <label>시험 고객 <select aria-label="시험 고객" value={customerId} onChange={e => { setCustomer(Number(e.target.value)); setCustomerId(Number(e.target.value)); }}>
        {customerIds.map(id => <option key={id} value={id}>고객 #{id}</option>)}
      </select></label>
      <span>시연용 선택이에요. 실제 서비스에서는 로그인이나 확인 링크로 바뀌어요.</span>
    </div>
    <ErrorBar error={error} clear={() => setError("")} />
    {/* 고객을 바꾸면 선택한 문의·입력값이 남지 않게 화면을 새로 만든다 */}
    <CustomerView key={customerId} customerId={customerId} onError={report} />
  </div>;
}
