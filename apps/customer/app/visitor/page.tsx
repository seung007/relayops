"use client";

// 비회원 일반 문의(설계서 2부 7장, 4부 2장 "고객 문의 시작"): 바로 질문하고, 주문 얘기가 필요할 때만 주문 확인.
// 주문 확인은 쇼핑몰 연동 전이라 FAKE 코드로만 돌아가고, 연락처·코드는 저장하지 않는다. 넣은 글은 실패해도 지우지 않는다.
import { FormEvent, useCallback, useEffect, useState } from "react";
import { saveVisit, savedVisit, visitor, type Challenge, type VisitorConversation, type VisitorError } from "@/lib/visitor";

const ORGANIZATION = process.env.NEXT_PUBLIC_VISITOR_ORGANIZATION_ID ?? "";
const won = (n: number) => `${n.toLocaleString("ko-KR")}원`;

export default function VisitorPage() {
  const [visit, setVisit] = useState<{ token: string; conversationId: string } | null>(null);
  const [conversation, setConversation] = useState<VisitorConversation | null>(null);
  const [error, setError] = useState<VisitorError | null>(null);

  const load = useCallback(async (current: { token: string; conversationId: string }) => {
    try {
      setConversation(await visitor.view(current.conversationId, current.token));
    } catch (e) {
      const failure = e as VisitorError;
      if (failure.status === 401 || failure.status === 404) { saveVisit(null); setVisit(null); setConversation(null); }
      setError(failure);
    }
  }, []);

  useEffect(() => {
    const saved = savedVisit();
    if (saved) { setVisit(saved); void load(saved); }
  }, [load]);

  function begin(next: { token: string; conversationId: string }) {
    saveVisit(next);
    setVisit(next);
    setError(null);
    void load(next);
  }

  return <main className="cs-page">
    <section className="cs-card">
      <img className="cs-mascot" src="/brand/fam_customer.webp" alt="" />
      <h1>궁금한 점을 바로 물어보세요</h1>
      <p>회원 가입 없이 문의할 수 있어요. 주문 이야기가 필요할 때만 주문 확인을 한 번 거쳐요.</p>
      <ol className="cs-steps" aria-label="문의 단계">
        <li className="on">문의 작성</li><li className={conversation?.verifiedOrders.length ? "on" : ""}>주문 확인(필요할 때만)</li>
        <li className={conversation?.messages.some((m) => m.from === "STAFF") ? "on" : ""}>답변 받기</li>
      </ol>
      {!visit ? <StartForm onStarted={begin} /> : conversation && <Thread visit={visit} conversation={conversation} onChanged={() => load(visit)} onRotated={begin} />}
      {error && <div className="cs-pending" role="alert"><b>{error.status === 401 ? "문의를 다시 시작해 주세요" : "처리하지 못했어요"}</b>{error.message}</div>}
    </section>
  </main>;
}

function StartForm({ onStarted }: { onStarted: (v: { token: string; conversationId: string }) => void }) {
  const [subject, setSubject] = useState("");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<VisitorError | null>(null);
  async function submit(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true); setFailure(null);
    try {
      const started = await visitor.start(ORGANIZATION, subject.trim(), message.trim(), null);
      onStarted({ token: started.visitorToken!, conversationId: started.conversationId });
    } catch (err) { setFailure(err as VisitorError); } finally { setBusy(false); }
  }
  if (!ORGANIZATION) return <div className="cs-pending" role="status"><b>문의를 받을 회사가 정해지지 않았어요</b>이 화면 설정에 회사가 없어 보내지 않아요.</div>;
  return <form className="cs-form" onSubmit={submit}>
    <label>문의 제목<input required maxLength={160} value={subject} onChange={e => setSubject(e.target.value)} placeholder="예: 배송은 보통 얼마나 걸리나요?" /></label>
    <label>문의 내용<textarea required maxLength={4000} value={message} onChange={e => setMessage(e.target.value)} placeholder="궁금한 내용을 적어 주세요." /></label>
    <button className="cs-btn" type="submit" disabled={busy || !subject.trim() || !message.trim()}>{busy ? "보내는 중" : "문의 남기기"}</button>
    {failure && <div className="cs-pending" role="alert"><b>문의를 보내지 못했어요</b>{failure.message} 적어 주신 내용은 그대로 있어요.</div>}
  </form>;
}

function Thread({ visit, conversation, onChanged, onRotated }: { visit: { token: string; conversationId: string }; conversation: VisitorConversation;
  onChanged: () => Promise<void>; onRotated: (v: { token: string; conversationId: string }) => void }) {
  const [body, setBody] = useState("");
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<VisitorError | null>(null);
  async function send(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true); setFailure(null);
    try { await visitor.reply(visit.conversationId, visit.token, body.trim()); setBody(""); await onChanged(); }
    catch (err) { setFailure(err as VisitorError); } finally { setBusy(false); }
  }
  return <>
    <div className="cs-pending" role="status" style={{ background: "var(--soft)" }}><b>문의를 받았어요 · {conversation.subject}</b>담당자가 확인하면 이 화면에 답이 보여요.</div>
    <ul className="cs-thread" aria-label="대화">
      {conversation.messages.map((m) => <li key={m.id} className={`message ${m.from === "VISITOR" ? "customer" : "agent"}`}>
        <span className="who">{m.from === "VISITOR" ? "나" : "담당자"}</span><div className="bubble">{m.body}</div></li>)}
    </ul>
    <form className="cs-form" onSubmit={send}>
      <label>더 적기<textarea required maxLength={4000} value={body} onChange={e => setBody(e.target.value)} /></label>
      <button className="cs-btn ghost" type="submit" disabled={busy || !body.trim()}>{busy ? "보내는 중" : "보내기"}</button>
      {failure && <div className="cs-pending" role="alert"><b>보내지 못했어요</b>{failure.message}</div>}
    </form>
    {conversation.verifiedOrders.map((o) => <div key={o.orderNumber} className="cs-card" style={{ marginTop: 12 }}>
      <h2>확인된 주문 {o.orderNumber} <span className="fake-pill">FAKE 확인</span></h2>
      <p>{o.status === "PAID" ? "결제 완료" : o.status} · {won(o.amount)} · {o.items.map((i) => `${i.name} ${i.quantity}개`).join(", ")}</p>
      <p style={{ fontSize: 12.5 }}>이 주문만 {new Date(o.visibleUntil).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit" })}까지 볼 수 있어요.</p>
    </div>)}
    <OrderCheck visit={visit} onVerified={onRotated} />
  </>;
}

function OrderCheck({ visit, onVerified }: { visit: { token: string; conversationId: string }; onVerified: (v: { token: string; conversationId: string }) => void }) {
  const [open, setOpen] = useState(false);
  const [orderNumber, setOrderNumber] = useState("");
  const [last4, setLast4] = useState("");
  const [challenge, setChallenge] = useState<Challenge | null>(null);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<VisitorError | null>(null);
  async function request(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true); setFailure(null);
    try { setChallenge(await visitor.challenge(visit.conversationId, visit.token, orderNumber.trim(), last4)); setCode(""); }
    catch (err) { setFailure(err as VisitorError); } finally { setBusy(false); }
  }
  async function verify(e: FormEvent) {
    e.preventDefault();
    if (busy || !challenge) return;
    setBusy(true); setFailure(null);
    try {
      const done = await visitor.verify(visit.conversationId, visit.token, challenge.challengeId, code);
      setChallenge(null); setOpen(false);
      onVerified({ token: done.visitorToken, conversationId: visit.conversationId });
    } catch (err) { setFailure(err as VisitorError); } finally { setBusy(false); }
  }
  if (!open) return <button className="cs-btn ghost" style={{ marginTop: 12, width: "100%" }} onClick={() => setOpen(true)}>제 주문에 대한 문의예요(주문 확인)</button>;
  return <div className="cs-card" style={{ marginTop: 12 }}>
    <h2>주문 확인 <span className="fake-pill">FAKE</span></h2>
    <p>주문번호와 주문할 때 쓴 연락처 끝 4자리로 주문을 찾고, 그 연락처로 보낸 8자리 코드를 넣어야 주문을 볼 수 있어요. 연락처·코드는 저장하지 않아요.</p>
    {!challenge ? <form className="cs-form" onSubmit={request}>
      <label>주문번호<input required maxLength={64} value={orderNumber} onChange={e => setOrderNumber(e.target.value)} /></label>
      <label>연락처 끝 4자리<input required inputMode="numeric" maxLength={4} value={last4} onChange={e => setLast4(e.target.value.replace(/[^0-9]/g, ""))} /></label>
      <button className="cs-btn" type="submit" disabled={busy || !orderNumber.trim() || last4.length !== 4}>{busy ? "요청 중" : "확인 코드 받기"}</button>
    </form> : <form className="cs-form" onSubmit={verify}>
      <div className="cs-pending" role="status"><b>확인 코드를 보냈어요</b>{challenge.delivery.note}
        {challenge.delivery.fakeInboxCode && <> FAKE 수신함: <b style={{ display: "inline" }} className="num">{challenge.delivery.fakeInboxCode}</b></>}</div>
      <label>확인 코드 8자리<input required inputMode="numeric" maxLength={8} value={code} onChange={e => setCode(e.target.value.replace(/[^0-9]/g, ""))} /></label>
      <button className="cs-btn" type="submit" disabled={busy || code.length !== 8}>{busy ? "확인 중" : "주문 확인"}</button>
      <button className="cs-btn ghost" type="button" onClick={() => { setChallenge(null); setFailure(null); }}>코드 다시 받기</button>
    </form>}
    {failure && <div className="cs-pending" role="alert"><b>확인하지 못했어요</b>{failure.message}{failure.remainingAttempts != null && ` 남은 시도 ${failure.remainingAttempts}번.`}</div>}
  </div>;
}
