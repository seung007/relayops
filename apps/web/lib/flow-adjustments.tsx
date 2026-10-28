"use client";

// 흐름 기준 조정(흐름 파일 ⑨ 문의 층·흐름 효과 층). CS 팀장은 흐름 메시지 뒤 문의 비율을 보고 의견을 붙여 제안하고,
// 마케팅 담당자는 대조군 비교로 시스템 제안을 만들거나 제안을 승인·반려한다. 승인은 새 진입부터만 바뀐다.
import { FormEvent, useState } from "react";
import { crm, type FlowAdjustment, type FlowAdjustmentReview } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { formatDateTime } from "@/lib/shell";
import { InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const changeLabel: Record<FlowAdjustment["changeKind"], string> = {
  REDUCE_TO_ONE_STEP: "보내는 횟수를 1번으로 줄이기",
  START_COPY_TEST: "다른 문구로 A/B 시작",
};
const layerLabel: Record<FlowAdjustment["layer"], string> = { INQUIRY: "문의 층(CS 팀장 의견)", EFFECT: "흐름 효과 층(대조군 비교)" };
const statusLabel: Record<FlowAdjustment["status"], string> = { PROPOSED: "결정 대기", APPROVED: "승인", REJECTED: "반려", STALE: "이미 반영돼 닫힘" };
const outcomeLabel: Record<string, string> = {
  OBSERVING: "대조군 표본이 아직 모자라 관측 중이에요.",
  NO_PROPOSAL: "대조군보다 나았고 수신 거부도 늘지 않아 제안할 것이 없어요.",
  ALREADY_ONE_STEP: "이미 1번만 보내고 있어요.",
};
const percent = (value: number | null | undefined) => (value == null ? "—" : `${(value * 100).toFixed(1)}%`);

export function FlowAdjustmentCard() {
  const { can, me } = useSession();
  const [last, setLast] = useState(0);
  const review = useLoad(() => crm.flowAdjustmentReview(), [last]);
  const history = useLoad(() => crm.flowAdjustments(), [last]);
  const reload = async () => setLast((n) => n + 1);
  const data = review.data;
  return (
    <section className="card rise">
      <div className="card-head"><h2>흐름 기준 조정</h2><span className="pill dev">FAKE 발송</span><span className="sub">승인하면 새 진입부터</span></div>
      {review.loading && !data ? <Loading lines={2} /> : review.error && !data ? <Problem error={review.error} retry={review.reload} /> : data && (
        <div className="stack">
          <p className="note" style={{ marginTop: 0 }}>
            지금 판 {data.stepSetting.version} · {data.stepSetting.stepCount}번 보냄. 단계마다 접수 고객이 {data.minimumAcceptedPerStep}명 이상이어야 제안할 수 있어요.
            이미 진입한 고객과 대조군은 바뀌지 않아요.
          </p>
          <InquiryTable review={data} />
          {data.comparison && <p className="note" style={{ margin: 0 }}>대조군 비교: {data.comparison.status === "INSUFFICIENT_SAMPLE" ? "표본 부족(관측 중)"
            : data.comparison.status === "DIFFERENCE" ? "차이 있음" : "뚜렷한 차이 없음"}</p>}
          {data.open ? <OpenProposal proposal={data.open} canDecide={can("FLOW_ADJUSTMENT_DECIDE")} myId={me?.user.id ?? null} onDone={reload} />
            : <p className="note muted" style={{ margin: 0 }}>결정을 기다리는 제안이 없어요.</p>}
          {!data.open && can("FLOW_ADJUSTMENT_PROPOSE") && <InquiryForm review={data} onDone={reload} />}
          {!data.open && can("FLOW_ADJUSTMENT_DECIDE") && <EffectReview onDone={reload} />}
          {history.data && history.data.items.some((a) => a.status !== "PROPOSED") && (
            <details>
              <summary>지난 결정</summary>
              <ul className="rule-list">
                {history.data.items.filter((a) => a.status !== "PROPOSED").map((a) => (
                  <li key={a.id}>{formatDateTime(a.decidedAt ?? a.createdAt)} · {changeLabel[a.changeKind]} · {statusLabel[a.status]}
                    {a.decider && <> · {a.decider}</>}{a.decisionReason && <> · {a.decisionReason}</>}</li>
                ))}
              </ul>
            </details>
          )}
        </div>
      )}
    </section>
  );
}

function InquiryTable({ review }: { review: FlowAdjustmentReview }) {
  if (!review.inquiryRates.length) return <p className="note muted" style={{ margin: 0 }}>아직 접수된 흐름 메시지가 없어요.</p>;
  return (
    <div className="tbl-wrap">
      <table className="tbl">
        <thead><tr><th scope="col">단계</th><th scope="col">접수 고객</th><th scope="col">문의한 고객</th><th scope="col">문의 비율</th><th scope="col">표본</th></tr></thead>
        <tbody>
          {review.inquiryRates.map((r) => (
            <tr key={r.step}>
              <th scope="row">{r.step}단계</th>
              <td className="num">{r.acceptedCustomers}</td>
              <td className="num">{r.inquiredCustomers}</td>
              <td className="num">{percent(r.inquiryRate)}</td>
              <td>{r.sampleEnough ? "충분" : "관측 중"}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function OpenProposal({ proposal, canDecide, myId, onDone }: { proposal: FlowAdjustment; canDecide: boolean; myId: string | null; onDone: () => Promise<void> }) {
  const [reason, setReason] = useState("");
  const action = useAction();
  const mine = proposal.requestedBy != null && proposal.requestedBy === myId;
  async function decide(decision: "APPROVE" | "REJECT") {
    if (await action.run(() => crm.decideFlowAdjustment(proposal.id, decision, reason.trim()))) {
      setReason("");
      await onDone();
    }
  }
  return (
    <div className="stack" aria-label="결정 대기 제안">
      <p className="note" style={{ margin: 0 }}>
        <span className="pill sky">{statusLabel[proposal.status]}</span> {layerLabel[proposal.layer]} · {changeLabel[proposal.changeKind]}
        {proposal.variantTemplate && <> · {proposal.variantTemplate}</>} · 제안 {proposal.requester} · {formatDateTime(proposal.createdAt)}
      </p>
      {proposal.requesterNote && <p className="note" style={{ margin: 0 }}>CS 팀장 의견: {proposal.requesterNote}</p>}
      {canDecide && (mine ? <p className="note muted" style={{ margin: 0 }}>자기가 낸 제안은 다른 담당자가 결정해요.</p> : (
        <div className="stack-form">
          <label className="field">결정 사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          <div style={{ display: "flex", gap: 8 }}>
            <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => decide("APPROVE")}>승인</button>
            <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => decide("REJECT")}>반려</button>
          </div>
          <InlineProblem error={action.error} />
        </div>
      ))}
    </div>
  );
}

function InquiryForm({ review, onDone }: { review: FlowAdjustmentReview; onDone: () => Promise<void> }) {
  const [kind, setKind] = useState<FlowAdjustment["changeKind"]>(review.stepSetting.stepCount === 2 ? "REDUCE_TO_ONE_STEP" : "START_COPY_TEST");
  const templates = Object.entries(review.templates);
  const [variant, setVariant] = useState(templates[0]?.[0] ?? "");
  const [note, setNote] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.proposeFlowInquiry(kind, note.trim(), kind === "START_COPY_TEST" ? variant : undefined))) {
      setNote("");
      await onDone();
    }
  }
  return (
    <form className="stack-form" onSubmit={submit} aria-label="문의 층 제안">
      <label className="field">바꿀 것<select value={kind} onChange={(e) => setKind(e.target.value as FlowAdjustment["changeKind"])}>
        {review.stepSetting.stepCount === 2 && <option value="REDUCE_TO_ONE_STEP">{changeLabel.REDUCE_TO_ONE_STEP}</option>}
        <option value="START_COPY_TEST">{changeLabel.START_COPY_TEST}</option>
      </select></label>
      {kind === "START_COPY_TEST" && <label className="field">B 문구<select value={variant} onChange={(e) => setVariant(e.target.value)}>
        {templates.map(([key, text]) => <option key={key} value={key}>{text}</option>)}
      </select></label>}
      <label className="field">CS 팀장 의견<textarea required maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} /></label>
      <button className="btn small primary" disabled={action.busy || !note.trim()}>{action.busy ? "보내는 중" : "마케팅 담당자에게 제안"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

function EffectReview({ onDone }: { onDone: () => Promise<void> }) {
  const [message, setMessage] = useState<string | null>(null);
  const action = useAction();
  async function run() {
    let status = "";
    if (await action.run(async () => { status = (await crm.reviewFlowEffect()).status; })) {
      setMessage(status === "PROPOSED" ? null : outcomeLabel[status] ?? status);
      await onDone();
    }
  }
  return (
    <div className="stack-form">
      <button className="btn small" disabled={action.busy} onClick={run}>{action.busy ? "검토 중" : "대조군 비교로 검토"}</button>
      {message && <p className="note" style={{ margin: 0 }}>{message}</p>}
      <InlineProblem error={action.error} />
    </div>
  );
}
