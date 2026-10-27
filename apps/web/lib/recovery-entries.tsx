"use client";

// 회복 진입 목록과 한 진입의 근거 판·작업·고객 확인·보상. 추가된 근거를 고객에게 다시 확인받는 요청은 서버가 판·동의·시간 창을 검사한다(FAKE 메시지).
import Link from "next/link";
import { useState } from "react";
import { compensationLabel, crm, type RecoveryEntry, taskLabel, timelineLabel } from "@/lib/crm-api";
import { Pill } from "@/lib/crm-ui";
import { useSession } from "@/lib/session";
import { formatDate, formatDateTime } from "@/lib/shell";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const stepLabel: Record<string, string> = { WAITING: "해결 기다림", READY: "처리 준비", EXPIRED: "기한 지남" };
const messageLabel: Record<string, string> = {
  WAITING_READY: "준비 기다림", SCHEDULED: "보낼 시간 기다림", ACCEPTED: "접수됨(FAKE)", SKIPPED: "보내지 않음", EXPIRED: "기한 지남", UNKNOWN: "결과 미상",
  FAILED: "다시 시도", NOT_APPLICABLE_CONTROL: "비교군(메시지 없음)", CHANNEL_NOT_ENABLED: "채널 연결 전",
};

export function RecoveryEntries() {
  const [open, setOpen] = useState(true);
  const [picked, setPicked] = useState<string | null>(null);
  const list = useLoad(() => crm.recoveryEntries(open), [open]);
  const items = list.data?.items ?? [];
  return (
    <section className="card rise">
      <div className="card-head">
        <h2>회복 진입</h2>
        <div className="tabs inline-tabs" role="tablist" aria-label="진입 범위">
          <button role="tab" aria-selected={open} onClick={() => setOpen(true)}>진행 중</button>
          <button role="tab" aria-selected={!open} onClick={() => setOpen(false)}>전체</button>
        </div>
      </div>
      {list.loading && !list.data ? <Loading lines={3} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !items.length ? <Empty title="회복 진입이 없어요" mascot={false} /> : (
          <div className="rows">
            {items.map((entry) => <EntryRow key={entry.id} entry={entry} picked={picked === entry.id} onPick={() => setPicked(picked === entry.id ? null : entry.id)} />)}
          </div>
        )}
      {picked && <EntryDetail key={picked} id={picked} onChanged={list.reload} />}
    </section>
  );
}

function EntryRow({ entry, picked, onPick }: { entry: RecoveryEntry; picked: boolean; onPick: () => void }) {
  return (
    <button className={`row row-button ${picked ? "picked" : ""}`} aria-expanded={picked} onClick={onPick}>
      <span><span className="name">고객 {entry.customerId}</span><span className="meta" style={{ display: "block" }}>{formatDate(entry.enteredAt)} 시작 · 근거 {entry.basisRevision}판</span></span>
      <span className="meta">{stepLabel[entry.autoStepStatus] ?? "확인 필요"} · {messageLabel[entry.messageStatus] ?? "확인 필요"}</span>
      <span className="meta">{entry.firstConfirmedAt ? "고객 해결 확인" : "확인 전"}{entry.openTaskCount ? ` · 작업 ${entry.openTaskCount}` : ""}</span>
      <span className="meta num">관측 {formatDate(entry.observationEndsAt)}까지</span>
    </button>
  );
}

function EntryDetail({ id, onChanged }: { id: string; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const detail = useLoad(() => crm.recoveryEntry(id), [id]);
  const request = useAction();
  const [sent, setSent] = useState<string | null>(null);
  if (detail.loading && !detail.data) return <Loading lines={3} />;
  if (detail.error && !detail.data) return <Problem error={detail.error} retry={detail.reload} />;
  const entry = detail.data!;
  return (
    <div className="inline-panel entry-detail" style={{ display: "block" }}>
      <p className="note" style={{ marginTop: 0 }}><Link className="more-link" href={`/customers/${entry.customerId}`}>고객 {entry.customerId} 보기</Link>
        {entry.experimentGroup && <> · {entry.experimentGroup === "CONTROL" ? "비교군(메시지 없이 같은 절차)" : "메시지 받는 군"}</>}</p>
      <h3 className="sub-head">근거 판</h3>
      <ul className="rule-list">
        {entry.basisRevisions.map((revision) => (
          <li key={revision.revision}><span className="pill lav">{revision.revision}판</span>상담 {revision.conversationIds.join(", ")}
            {revision.revision > 1 && ` · 더해진 상담 ${revision.addedConversationIds.join(", ")}`} · {formatDateTime(revision.createdAt)}</li>
        ))}
      </ul>
      <h3 className="sub-head">고객 확인</h3>
      {entry.confirmations.length === 0 ? <p className="note">아직 고객 응답이 없어요. 링크를 열어 보기만 한 것은 응답이 아니에요.</p> : (
        <ul className="rule-list">
          {entry.confirmations.map((c, i) => <li key={i}><span className="pill mint">{c.basisRevision}판</span>{timelineLabel[c.answer] ?? "응답"} · {formatDateTime(c.occurredAt)}</li>)}
        </ul>
      )}
      <h3 className="sub-head">작업·보상</h3>
      <ul className="rule-list">
        {entry.tasks.map((t) => <li key={t.id}><Pill code={t.status} labels={taskLabel} />{taskLabel[t.kind] ?? "작업"} · {taskLabel[t.reasonCode] ?? "사유 확인"}</li>)}
        {entry.compensations.map((c) => <li key={c.id}><Pill code={c.status} labels={compensationLabel} />{compensationLabel[c.kind] ?? "보상"} {c.amountKrw.toLocaleString("ko-KR")}원</li>)}
        {!entry.tasks.length && !entry.compensations.length && <li className="muted">작업·보상 요청이 없어요.</li>}
      </ul>
      {can("RECOVERY_CONFIRMATION_REQUEST") && entry.basisRevision > 1 && (
        <div style={{ marginTop: 10 }}>
          <button className="btn small" disabled={request.busy} onClick={() => void request.run(async () => {
            const result = await crm.requestRecoveryConfirmation(id);
            setSent(`근거 ${result.basisRevision}판 확인 요청을 보냈어요(FAKE, ${result.messageStatus === "ACCEPTED" ? "접수" : "결과 확인 필요"})`);
            await detail.reload();
            await onChanged();
          })}>{request.busy ? "보내는 중" : "추가된 근거 확인 요청"}</button>
          {sent && <p className="note" role="status">{sent}</p>}
          <InlineProblem error={request.error} />
        </div>
      )}
    </div>
  );
}
