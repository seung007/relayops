"use client";

import {
  Bot, Check, ChevronRight, CircleAlert, Clock3, Inbox, LoaderCircle,
  MessageSquareQuote, MessageSquareText, Package, Pencil, RefreshCw, Search, Send, ShieldCheck,
  Star, Trash2, UserRound, UsersRound, X,
} from "lucide-react";
import { FormEvent, ReactNode, useCallback, useEffect, useMemo, useState } from "react";
import { api, setConsoleActor } from "@/lib/api";
import { VocView } from "./voc-view";
import type {
  AgentAssist, Cancellation, ConsoleBootstrap, ConversationDetail, CustomerBootstrap, CustomerDetail,
  CustomerMessage, InquiryType, Member, Message, QueueKey, RejectionReasonCode,
} from "@/lib/contracts";

// REQUIREMENTS 3.4: 다음 행동이 있는 Queue 6종과, 다음 행동이 없는 보조 필터를 나눠 보인다
const queues: Array<{ key: QueueKey; label: string }> = [
  { key: "AI_PROCESSING", label: "AI 처리 중" },
  { key: "HUMAN_RESPONSE_REQUIRED", label: "사람 응답 필요" },
  { key: "EXECUTION_CONFIRMATION", label: "실행 확인" },
  { key: "EXCEPTION_APPROVAL", label: "예외 승인 대기" },
  { key: "EXECUTION_FAILED", label: "실행 실패" },
  { key: "RESOLUTION_CONFIRMATION", label: "해결 확인 대기" },
];
const listFilters: Array<{ key: QueueKey; label: string }> = [
  { key: "ALL", label: "전체" },
  { key: "UNREAD", label: "안 읽음" },
  { key: "CLOSED", label: "종료" },
];
const inquiryTypes: Array<{ key: InquiryType; label: string }> = [
  { key: "SHIPPING", label: "배송" },
  { key: "POLICY", label: "정책" },
  { key: "CANCELLATION", label: "주문 취소" },
  { key: "UNCLASSIFIED", label: "분류 불가" },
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

type Mode = "console" | "voc" | "customer";

function AppRail({ mode, setMode }: { mode: Mode; setMode: (mode: Mode) => void }) {
  return (
    <nav className="app-rail" aria-label="제품 영역">
      <div className="brand-mark">R</div>
      <button className={mode === "console" ? "active" : ""} onClick={() => setMode("console")} title="상담 운영"><Inbox /></button>
      <button className={mode === "voc" ? "active" : ""} onClick={() => setMode("voc")} title="고객 의견"><MessageSquareQuote /></button>
      <button className={mode === "customer" ? "active" : ""} onClick={() => setMode("customer")} title="고객 화면"><UserRound /></button>
      <span className="rail-spacer" />
      <div className="avatar">팀</div>
    </nav>
  );
}

function QueuePanel({ data, queue, setQueue, type, setType, selected, setSelected, reload, actorId, setActorId, className = "" }: {
  data: ConsoleBootstrap | null; queue: QueueKey; setQueue: (q: QueueKey) => void;
  type?: InquiryType; setType: (t?: InquiryType) => void;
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
    <div className="queue-tabs" aria-label="행동 Queue">
      {queues.map(item => <button key={item.key} className={queue === item.key ? "active" : ""} onClick={() => setQueue(item.key)}>
        <span>{item.label}</span><b>{data?.queueCounts?.[item.key] ?? 0}</b>
      </button>)}
    </div>
    <div className="filter-chips" aria-label="보조 필터">
      {listFilters.map(item => <button key={item.key} className={queue === item.key ? "active" : ""} onClick={() => setQueue(item.key)}>
        {item.label} {data?.queueCounts?.[item.key] ?? 0}
      </button>)}
    </div>
    <div className="filter-chips" aria-label="문의 유형">
      {inquiryTypes.map(item => <button key={item.key} className={type === item.key ? "active" : ""}
        onClick={() => setType(type === item.key ? undefined : item.key)}>{item.label}</button>)}
    </div>
    <label className="search-box"><Search size={16} /><input value={query} onChange={e => setQuery(e.target.value)} placeholder="고객 또는 상담 검색" /></label>
    <div className="case-list">
      {cases.map(item => <button key={item.id} onClick={() => setSelected(item.id)} className={`case-row ${selected === item.id ? "selected" : ""}`}>
        <span className="case-top"><strong>{item.customerName}</strong><time>{time(item.updatedAt)}</time></span>
        <span className="case-subject">{item.subject}</span>
        <span className="case-meta"><StatusPill status={item.status} />{item.responseOverdue && <i className="overdue">기한 초과</i>}{item.refundOverdue && <i className="overdue">환급 기한 초과</i>}{item.refundDueOn && !item.refundOverdue && <i className="refund">환급 {dateLabel(item.refundDueOn)}까지</i>}{item.responseRequired && <i>응답 필요</i>}{item.approvalAuthority && <i>{item.approvalAuthority === "AGENT" ? "상담사 실행 확인" : "팀장 예외 승인"}</i>}{item.unread && <em aria-label="안 읽음" />}</span>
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
      <strong>{message.senderType === "CUSTOMER" ? "고객" : message.generatedBy === "AI" ? "AI 답변" : message.senderType === "SYSTEM" ? "시스템" : "상담사"}</strong>
      <time>{time(message.createdAt)}</time>{message.editedAt && <span>수정됨</span>}
      {mine && <button title="메시지 수정" onClick={() => setEditing(true)}><Pencil size={14} /></button>}
      {canDelete && <button title="메시지 삭제" onClick={async () => { if (confirm("메시지를 삭제할까요? 이력은 감사 로그에 남습니다.")) onChanged(await api.deleteMessage(message.id)); }}><Trash2 size={14} /></button>}
    </div>
    {editing ? <div className="edit-row"><input value={body} onChange={e => setBody(e.target.value)} /><button onClick={save}><Check size={16} /></button><button onClick={() => setEditing(false)}><X size={16} /></button></div>
      : <div className="bubble">{message.body}</div>}
  </article>;
}

// 고객 화면 작성자 표시는 용어집 6절 대응표를 따른다. AI가 쓴 답변을 사람이 쓴 것처럼 보이게 하지 않는다.
function CustomerMessageBubble({ message }: { message: CustomerMessage }) {
  const author = message.senderType === "CUSTOMER" ? "나" : message.generatedBy === "AI" ? "AI 답변" : "상담 담당";
  return <article className={`message ${message.senderType.toLowerCase()}`}>
    <div className="message-label"><strong>{author}</strong><time>{time(message.createdAt)}</time>{message.editedAt && <span>수정됨</span>}</div>
    <div className="bubble">{message.body}</div>
  </article>;
}

function ConversationPanel({ detail, actorId, onChanged, insert, className = "" }: {
  detail: ConversationDetail | null; actorId: number; onChanged: (d: ConversationDetail) => void;
  insert?: { text: string; nonce: number }; className?: string;
}) {
  const [body, setBody] = useState("");
  const [internal, setInternal] = useState(false);
  // 초안 넣기는 입력창만 채운다. 전송은 상담사가 고친 뒤 직접 한다 (FR-105)
  useEffect(() => { if (insert) { setBody(insert.text); setInternal(false); } }, [insert]);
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

// 용어집 3절 이관 사유 코드. 코드는 그대로 두고 상황을 옆에 적는다.
const reasonLabel: Record<string, string> = {
  NO_POLICY_EVIDENCE: "승인·시행 중 정책 근거 없음", LOW_CONFIDENCE: "확신도 임계값 미달",
  UNCLASSIFIED: "의도가 기타이거나 분류 불가", MISSING_CONTEXT: "고객·주문 특정 실패",
  INVALID_AI_OUTPUT: "AI 응답 계약 위반", PROVIDER_FAILURE: "AI 서비스 오류·시간 초과",
  TOOL_FAILURE: "Tool 영구 실패 또는 결과 미확인", APPROVAL_EXPIRED: "승인 유효기간 경과",
  PERMISSION_DENIED: "행위자 권한 없음", CUSTOMER_REJECTED_RESOLUTION: "고객이 해결되지 않음 선택",
  AUTO_REPLY_LIMIT_REACHED: "자동 답변 상한 초과", AUTO_REPLY_SEND_FAILED: "자동 답변 전송 실패",
  HUMAN_REQUESTED: "고객이 상담사 연결을 요청", REPEATED_WITHOUT_PROGRESS: "같은 의도 반복, 새 정보 없음",
  AUTO_REPLY_NOT_LANDING: "자동 답변 뒤 고객 회신 반복", NEGATIVE_SENTIMENT: "모욕·위협 또는 회복 뒤 부정 반응 지속",
  LEGAL_REVIEW_REQUIRED: "기관·절차 표현과 법적 행동 의사", AUTOMATION_EXCLUDED_CUSTOMER: "자동 전송 제외 고객",
  HUMAN_JUDGMENT_REQUIRED: "유형상 사람 판정 필요", CONTEXT_CHANGED: "분석 뒤 맥락 변경",
};
const failureStageLabel: Record<string, string> = {
  PROVIDER: "AI 서비스 오류", SCHEMA: "응답 형식 오류", CONTENT: "답변 내용 검사 실패", CALL_CONTRACT: "호출 계약 오류",
};
const targetLabel: Record<string, string> = { ORDER: "주문", PAYMENT: "결제", FULFILLMENT: "출고" };
const factLabel: Record<string, string> = {
  PAID: "결제 완료", REFUNDED: "환불", CANCELED: "취소됨", READY: "출고 준비", SHIPPED: "출고됨", DELIVERED: "배송 완료",
};

// 다음 행동은 답변·실행 확인·예외 승인 요청·고객 대기 중 하나로 보여준다 (설계서 v4 5절). 실제 권한은 Java가 정한 값이다.
function nextActionLabel(assist: AgentAssist) {
  const authority = assist.pendingTransactions[0]?.requiredAuthority;
  switch (assist.recommendedAction) {
    case "ANSWER_WITH_ORDER_STATUS": return "답변: 확인된 주문 상태 안내";
    case "ANSWER_WITH_POLICY": return "답변: 정책 안내";
    case "ASK_CUSTOMER_INFO": return "고객 대기: 식별 정보 요청";
    case "REQUEST_CANCELLATION_APPROVAL":
      return authority === "MANAGER" ? "예외 승인 요청: 팀장 결정" : authority === "AGENT" ? "실행 확인: 표준 전체 취소" : "실행 확인 또는 예외 승인 요청";
    case "ESCALATE": return "답변: 사람 판단 뒤 안내";
    default: return assist.recommendedAction ?? "";
  }
}

function AssistBlock({ title, children }: { title: string; children: ReactNode }) {
  return <li><h3>{title}</h3>{children}</li>;
}

// 표시 순서: 이관 사유 → 근거 → 변경될 거래 상태 → 불확실한 지점 → 요약 → 다음 행동 추천 → 참고 지식 → 답변 초안
// 긴 생성문보다 판단에 필요한 사실을 먼저 둔다 (DOMAIN 7절 원칙 6). R4는 확인된 맥락과 실패 사유만 온다.
function AgentAssistSection({ assist, canInsert, onInsertDraft }: { assist: AgentAssist; canInsert: boolean; onInsertDraft: (text: string) => void }) {
  const order = assist.orderFacts;
  const reason = assist.reasonCode
    ? `${assist.reasonCode} · ${reasonLabel[assist.reasonCode] ?? ""}`
    : assist.route === "R3_APPROVAL" ? "거래 변경: 사람 결정 필요" : assist.route;
  return <section className="context-section assist" aria-label="AI 상담 보조"><h2><Bot size={16} /> AI 상담 보조</h2>
    <ol className="assist-list">
      <AssistBlock title="이관 사유">
        <p className="assist-reason">{reason}</p>
        {assist.failureStage && <p className="muted">실패 단계: {failureStageLabel[assist.failureStage] ?? assist.failureStage}</p>}
        {assist.csType && <p className="muted">문의 유형 제안: {assist.csType}{assist.csTypeName ? ` ${assist.csTypeName}` : ""}</p>}
      </AssistBlock>
      <AssistBlock title="근거">
        {order ? <dl className="assist-facts">
          <dt>주문</dt><dd>{order.orderNumber} · {Number(order.amount).toLocaleString()}원 · {factLabel[order.orderStatus] ?? order.orderStatus}</dd>
          {order.paymentStatus && <><dt>결제</dt><dd>{factLabel[order.paymentStatus] ?? order.paymentStatus}</dd></>}
          {order.fulfillmentStatus && <><dt>출고</dt><dd>{factLabel[order.fulfillmentStatus] ?? order.fulfillmentStatus}{order.expectedShipDate ? ` · 발송 예정 ${order.expectedShipDate}` : ""}{order.carrier ? ` · ${order.carrier}` : ""}{order.trackingNumber ? ` ${order.trackingNumber}` : ""}</dd></>}
        </dl> : <p className="muted">확인된 주문 사실 없음</p>}
        {assist.evidence.map(item => <div className="assist-evidence" key={`${item.policyVersionId}-${item.sourceRef}`}>
          <strong>{item.policyCode ?? `정책 #${item.policyId}`} v{item.version} · {item.title}</strong>
          {!item.currentlyValid && <em>현재 원본과 다름</em>}
          <blockquote>{item.excerpt}</blockquote>
        </div>)}
        {assist.route !== "R4_FAILURE" && !assist.evidence.length && <p className="muted">인용한 정책 없음</p>}
      </AssistBlock>
      <AssistBlock title="변경될 거래 상태">
        {assist.pendingTransactions.length ? assist.pendingTransactions.map(tx => <div key={tx.approvalId} className="assist-transaction">
          <strong>전체 주문 취소 · {tx.orderNumber} · {Number(tx.amount).toLocaleString()}원</strong>
          <span>{tx.requiredAuthority === "MANAGER" ? "팀장 예외 승인" : "담당 상담사 실행 확인"} · {tx.approvalStatus === "PENDING" ? "결정 대기" : "실행 대기"}</span>
          <ul>{tx.changes.map(change => <li key={change.target}>{targetLabel[change.target]}: {factLabel[change.from ?? ""] ?? change.from ?? "없음"} → {factLabel[change.to] ?? change.to}</li>)}</ul>
        </div>) : <p className="muted">대기 중인 거래 변경 없음</p>}
      </AssistBlock>
      <AssistBlock title="불확실한 지점">
        {assist.uncertainties.length ? <ul className="assist-uncertain">{assist.uncertainties.map(item => <li key={item.code}>{item.detail}</li>)}</ul>
          : <p className="muted">원장에서 확인하지 못한 값 없음</p>}
      </AssistBlock>
      {assist.summary && <AssistBlock title="상담 요약"><p>{assist.summary}</p><p className="muted">요약은 원문을 대신하지 않음. 대화 창의 고객 메시지와 대조</p></AssistBlock>}
      {assist.recommendedAction && <AssistBlock title="다음 행동 추천"><p className="assist-next">{nextActionLabel(assist)}</p></AssistBlock>}
      {assist.referenceKnowledge.length > 0 && <AssistBlock title="상담사 참고 지식">
        {assist.referenceKnowledge.map(item => <dl key={item.id} className="assist-facts">
          <dt>유형 묶음</dt><dd>{item.name}{item.csTypes.length ? ` (${item.csTypes.join("·")})` : ""}</dd>
          <dt>확인할 증빙</dt><dd>{item.evidence}</dd>
          <dt>기준</dt><dd>{item.standard}</dd>
          <dt>다음 절차</dt><dd>{item.nextSteps}</dd>
        </dl>)}
        <p className="muted">고객에게 보내지 않음. 조항 번호·권리 판정을 답변에 넣지 않음</p>
      </AssistBlock>}
      <AssistBlock title="답변 초안">
        {assist.draftResponse ? <>
          <p className="assist-draft">{assist.draftResponse}</p>
          {canInsert && <button type="button" onClick={() => onInsertDraft(assist.draftResponse ?? "")}>초안 넣기</button>}
          <p className="muted">입력창만 채움. 고쳐서 직접 전송</p>
        </> : <p className="muted">{assist.draftUnavailableReason ?? "초안 없음"}</p>}
      </AssistBlock>
    </ol>
  </section>;
}

function ContextPanel({ detail, data, changed, reload, onInsertDraft, className = "" }: {
  detail: ConversationDetail | null; data: ConsoleBootstrap | null;
  changed: (d: ConversationDetail) => void; reload: () => void; onInsertDraft: (text: string) => void; className?: string;
}) {
  if (!detail) return <aside className={`context-panel empty ${className}`}><ShieldCheck /><strong>업무 맥락</strong><span>주문, 정책과 승인 업무가 여기에 표시됩니다.</span></aside>;
  const c = detail.conversation;
  const commerce = detail.commerce;
  const pending = commerce?.cancellations?.find(item => item.approvalStatus === "PENDING");
  // 승인 만료·Tool 실패로 넘어간 Case에도 환급 기한을 보여 준다(ADR-049). 거절된 요청은 환급 의무 대상이 아니다
  const lastRefund = [...(commerce?.cancellations ?? [])].reverse().find(item => item.approvalStatus !== "REJECTED" && item.refundDueOn);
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
    {detail.agentAssist
      ? <AgentAssistSection assist={detail.agentAssist} canInsert={c.status !== "CLOSED"} onInsertDraft={onInsertDraft} />
      : c.handoffReason && <section className="context-section warning"><h2>사람 이관</h2><p>{c.handoffReason} · {reasonLabel[c.handoffReason] ?? ""}</p></section>}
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

// ADR-049: 거절은 법정 문서 기준 사유로만 한다. 위임 한도 초과는 결정자를 정할 뿐 거절 사유가 아니다
const rejectionReasons: Array<{ code: RejectionReasonCode; label: string }> = [
  { code: "ALREADY_SHIPPED", label: "이미 출고됨 (반품 안내로)" },
  { code: "ORDER_NOT_MATCHED", label: "본인 주문 아님·주문 미식별" },
  { code: "DUPLICATE_REQUEST", label: "중복 요청" },
  { code: "EXCLUSION_APPLIES", label: "법정 배제 사유 해당 (근거 메모 필수)" },
];

function dateLabel(value?: string) {
  if (!value) return "";
  const [, month, day] = value.split("-");
  return `${Number(month)}월 ${Number(day)}일`;
}

// LEGAL L-17: 출고 전 취소는 취소 의사를 보낸 날부터 3영업일 안에 환급한다. 계산은 Java가 한다
function RefundDue({ cancellation }: { cancellation: Cancellation }) {
  if (!cancellation.refundDueOn) return null;
  return <p className={`refund-due ${cancellation.refundOverdue ? "overdue" : ""}`}>
    환급 기한 {dateLabel(cancellation.refundDueOn)}{cancellation.refundOverdue ? " · 기한 초과" : ""}
    <span> (취소 의사 {dateLabel(cancellation.withdrawalDeclaredOn)} 기준 3영업일)</span>
  </p>;
}

function ApprovalBox({ approval, canDecide, onDone }: { approval: Cancellation; canDecide: boolean; onDone: () => void }) {
  const [reasonCode, setReasonCode] = useState<RejectionReasonCode | "">("");
  const [memo, setMemo] = useState("");
  const [error, setError] = useState("");
  const manager = approval.requiredAuthority === "MANAGER";
  const title = manager ? "팀장 예외 승인 필요" : "담당 상담사 실행 확인 필요";
  const guide = manager ? "상담사 위임 한도를 넘는 거래입니다. 팀장이 결정합니다." : "표준 전체 취소입니다. 이 Case의 담당 상담사가 주문 상태와 정책을 확인한 뒤 실행합니다.";
  async function decide(decision: "APPROVED" | "REJECTED") {
    try {
      await api.decide(approval.approvalId, decision, decision === "REJECTED" && reasonCode ? { reasonCode, memo } : undefined);
      onDone();
    } catch (e) { setError((e as Error).message); }
  }
  return <section className="context-section approval"><h2>{title}</h2><p>{guide}</p>
    <RefundDue cancellation={approval} />
    {canDecide
      ? <>
        <div><button className="primary" onClick={() => decide("APPROVED")}>{manager ? "승인 후 실행" : "확인 후 실행"}</button></div>
        <div className="reject-form">
          <label>거절 사유<select value={reasonCode} onChange={e => setReasonCode(e.target.value as RejectionReasonCode | "")}>
            <option value="">선택</option>
            {rejectionReasons.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select></label>
          <label>메모<input value={memo} onChange={e => setMemo(e.target.value)} placeholder={reasonCode === "EXCLUSION_APPLIES" ? "배제 근거(고지·동의 기록 등)" : "고객 안내에 쓸 사유"} /></label>
          <button className="danger" disabled={!reasonCode || !memo.trim()} onClick={() => decide("REJECTED")}>거절</button>
        </div>
        {error && <p className="muted">{error}</p>}
      </>
      : <p className="muted">{manager ? "팀장 권한이 필요합니다." : "담당 상담사를 배정하면 그 상담사가 결정할 수 있습니다."}</p>}
  </section>;
}

function ConsoleView({ onError }: { onError: (e: string) => void }) {
  const [queue, setQueue] = useState<QueueKey>("ALL");
  const [type, setType] = useState<InquiryType>();
  const [data, setData] = useState<ConsoleBootstrap | null>(null);
  const [selected, setSelected] = useState<number>();
  const [detail, setDetail] = useState<ConversationDetail | null>(null);
  const [draftInsert, setDraftInsert] = useState<{ text: string; nonce: number }>();
  const [mobilePane, setMobilePane] = useState<"list" | "conversation" | "context">("list");
  const [actorId, setActorId] = useState(1);
  const loadList = useCallback(async () => {
    setConsoleActor(actorId);
    try { const next = await api.consoleBootstrap(queue, type); setData(next); setSelected(current => current ?? next.conversations[0]?.id); }
    catch (e) { onError((e as Error).message); }
  }, [queue, type, actorId, onError]);
  const loadDetail = useCallback(async () => {
    if (!selected) { setDetail(null); return; }
    try { setDetail(await api.consoleDetail(selected)); } catch (e) { onError((e as Error).message); }
  }, [selected, actorId, onError]);
  useEffect(() => { void loadList(); }, [loadList]);
  useEffect(() => { void loadDetail(); }, [loadDetail]);
  return <div className="workspace console-grid">
    <div className="mobile-switcher"><button className={mobilePane === "list" ? "active" : ""} onClick={() => setMobilePane("list")}>목록</button><button className={mobilePane === "conversation" ? "active" : ""} onClick={() => setMobilePane("conversation")}>대화</button><button className={mobilePane === "context" ? "active" : ""} onClick={() => setMobilePane("context")}>업무</button></div>
    <QueuePanel className={mobilePane !== "list" ? "mobile-hidden" : ""} data={data} queue={queue} setQueue={setQueue} type={type} setType={setType} selected={selected} setSelected={id => { setSelected(id); setMobilePane("conversation"); }} reload={loadList} actorId={actorId} setActorId={id => { setConsoleActor(id); setActorId(id); }} />
    <ConversationPanel className={mobilePane !== "conversation" ? "mobile-hidden" : ""} detail={detail} actorId={data?.currentUser.id ?? 1} insert={draftInsert} onChanged={d => { setDetail({ ...d, commerce: detail?.commerce, agentAssist: detail?.agentAssist }); void loadList(); }} />
    <ContextPanel className={mobilePane !== "context" ? "mobile-hidden" : ""} detail={detail} data={data} changed={d => setDetail({ ...d, commerce: detail?.commerce, agentAssist: detail?.agentAssist })} reload={async () => { await loadList(); await loadDetail(); }} onInsertDraft={text => { setDraftInsert({ text, nonce: Date.now() }); setMobilePane("conversation"); }} />
  </div>;
}

function CustomerView({ onError }: { onError: (e: string) => void }) {
  const [data, setData] = useState<CustomerBootstrap | null>(null);
  const [selected, setSelected] = useState<number>();
  const [detail, setDetail] = useState<CustomerDetail | null>(null);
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
        <div className="customer-messages">{detail.messages.map(m => <CustomerMessageBubble key={m.id} message={m} />)}</div>
        {detail.conversation.status === "IN_PROGRESS" || detail.conversation.status === "SNOOZED" ? <form className="customer-reply" onSubmit={async e => { e.preventDefault(); if (!reply.trim()) return; try { const next = await api.customerMessage(detail.conversation.id, reply); setDetail(next); setReply(""); } catch (error) { onError((error as Error).message); } }}><input value={reply} onChange={e => setReply(e.target.value)} placeholder="추가 내용을 입력하세요" /><button aria-label="메시지 보내기"><Send size={18} /></button></form> : null}
        {detail.conversation.status === "RESOLVED" && <div className="resolution-box"><strong>문의가 해결되었나요?</strong><p>해결 여부를 알려주시면 상담을 정확하게 마무리할 수 있습니다.</p><div><button onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, false, "추가 확인이 필요합니다.")); await load(); } catch (e) { onError((e as Error).message); } }}>아직 해결되지 않았어요</button><button className="primary" onClick={async () => { try { setDetail(await api.resolve(detail.conversation.id, true)); await load(); } catch (e) { onError((e as Error).message); } }}>해결됐어요</button></div></div>}
        {detail.conversation.status === "CLOSED" && !sent && <div className="satisfaction"><strong>이번 상담은 어떠셨나요?</strong><div>{[1,2,3,4,5].map(value => <button key={value} onClick={() => setScore(value)} className={value <= score ? "active" : ""} aria-label={`${value}점`}><Star size={24} /></button>)}</div><button disabled={!score} onClick={async () => { try { await api.satisfaction(detail.conversation.id, score, ""); setSent(true); } catch (e) { onError((e as Error).message); } }}>평가 보내기</button></div>}
      </>}
    </main>
  </div>;
}

export default function Home() {
  const [mode, setMode] = useState<Mode>("console");
  const [error, setError] = useState("");
  const report = useCallback((message: string) => setError(message), []);
  return <div className="app-shell"><AppRail mode={mode} setMode={setMode} /><ErrorBar error={error} clear={() => setError("")} />{mode === "console" ? <ConsoleView onError={report} /> : mode === "voc" ? <VocView onError={report} /> : <CustomerView onError={report} />}</div>;
}
