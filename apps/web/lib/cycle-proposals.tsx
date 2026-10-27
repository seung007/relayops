"use client";

// 상품 주기 조정 제안(설계서 2부 5장 "일수 조정"). 서버가 지난 90일 실제 구매 간격으로 제안하고, 마케팅 담당자가 승인해야 새 주기 판이 된다.
// 90일·30명·20%는 운영 시작 가설이며 수요 예측 정확도를 보증하지 않는다.
import { useState } from "react";
import { crm, type CycleProposal, type CycleProposalOutcome } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { formatDate } from "@/lib/shell";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const outcomeLabel: Record<string, string> = {
  PROPOSED: "새 제안을 만들었어요",
  ALREADY_PROPOSED: "이미 열린 제안이 있어요",
  ALREADY_DECIDED_TODAY: "오늘 같은 판으로 이미 결정했어요",
  NO_CURRENT_CYCLE: "이 상품에 정한 주기가 없어요",
  HISTORY_SHORTER_THAN_90_DAYS: "원천 주문 이력이 90일보다 짧아 제안하지 않아요",
  SOURCE_SYNC_NOT_CONFIRMED: "오늘 시작 뒤 끝난 주문 수집 기록이 없어 제안하지 않아요",
  FEWER_THAN_30_CUSTOMERS: "구매 간격이 있는 고객이 30명 미만이라 지금 주기를 유지해요",
  CHANGE_BELOW_20_PERCENT: "실제 간격이 지금 주기와 20% 넘게 다르지 않아 유지해요",
};
const statusLabel: Record<CycleProposal["status"], string> = { PROPOSED: "결정 대기", APPROVED: "승인", REJECTED: "반려", STALE: "주기가 바뀌어 무효" };

export function CycleProposalCard() {
  const { can } = useSession();
  const list = useLoad(() => crm.cycleProposals(), []);
  const products = useLoad(can("PRODUCT_READ") && can("CYCLE_PROPOSAL_COMPUTE") ? () => crm.products() : null, []);
  const [productId, setProductId] = useState("");
  const [outcome, setOutcome] = useState<CycleProposalOutcome | null>(null);
  const compute = useAction();
  const items = list.data?.items ?? [];
  return (
    <section className="card tint-butter rise">
      <div className="card-head"><h2>상품 주기 조정 제안</h2><span className="sub">지난 90일 실제 구매 간격</span></div>
      <p className="note" style={{ marginTop: 0 }}>
        같은 상품을 두 번 이상 산 고객이 30명 이상이고 지금 주기와 20% 넘게 다를 때만, 한 번에 20% 안에서 제안해요. 승인하면 새 진입부터 써요.
      </p>
      {can("CYCLE_PROPOSAL_COMPUTE") && products.data && (
        <div className="inline-panel">
          <label className="field grow">상품<select value={productId} onChange={(e) => setProductId(e.target.value)}>
            <option value="">상품 고르기</option>
            {products.data.items.map((p) => <option key={p.productId} value={p.productId}>{p.name}{p.cycle ? ` · 지금 ${p.cycle.cycleDays}일` : " · 주기 없음"}</option>)}
          </select></label>
          <button className="btn small" disabled={compute.busy || !productId} onClick={() => void compute.run(async () => {
            const result = await crm.computeCycleProposal(productId);
            await list.reload();
            setOutcome(result);
          })}>{compute.busy ? "계산 중" : "지금 계산"}</button>
        </div>
      )}
      {outcome && <p className="note" role="status">{outcomeLabel[outcome.status] ?? "계산했어요"}</p>}
      <InlineProblem error={compute.error} />
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !items.length ? <Empty title="아직 제안이 없어요" mascot={false} /> : (
          <div className="stack">{items.slice(0, 6).map((p) => <ProposalRow key={p.id} proposal={p} onDone={list.reload} />)}</div>
        )}
    </section>
  );
}

function ProposalRow({ proposal, onDone }: { proposal: CycleProposal; onDone: () => Promise<void> }) {
  const { can } = useSession();
  const [reason, setReason] = useState("");
  const action = useAction();
  const e = proposal.evidence;
  const decide = (decision: "APPROVE" | "REJECT") => void action.run(async () => {
    await crm.decideCycleProposal(proposal.id, decision, reason.trim());
    await onDone();
  });
  return (
    <article className="approval-item">
      <header>
        <span className={`pill ${proposal.status === "PROPOSED" ? "sky" : proposal.status === "APPROVED" ? "mint" : ""}`}>{statusLabel[proposal.status]}</span>
        <b>{proposal.productName}</b>
        <span className="muted" style={{ fontSize: 12.5 }}>{formatDate(proposal.basisDate)} 계산</span>
      </header>
      <div className="context-section">
        <p className="note" style={{ marginTop: 0 }}>
          지금 <b>{proposal.currentDays}일</b>(판 {proposal.baseVersion}) → 제안 <b>{proposal.proposedDays}일</b> · 실제 간격 목표 {proposal.targetDays}일
        </p>
        <p className="note muted" style={{ margin: 0 }}>
          고객 {e.customersWithInterval ?? 0}명 · 간격 {e.intervals ?? 0}개 · 관측 {formatDate(e.windowFrom)}~{formatDate(e.windowUntil)}(90일) ·
          취소·환불로 뺀 품목 {e.excludedCanceledOrRefundedLines ?? 0}개 · 흐름 귀속 기간 안 재구매 {e.intervalsEndingInFlowWindow ?? 0}개 · 계산 판 {proposal.calcVersion}
        </p>
        {proposal.status === "PROPOSED" && can("CYCLE_PROPOSAL_DECIDE") && (
          <div className="inline-panel">
            <label className="field grow">사유<input value={reason} maxLength={300} onChange={(ev) => setReason(ev.target.value)} /></label>
            <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => decide("APPROVE")}>승인</button>
            <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => decide("REJECT")}>반려</button>
          </div>
        )}
        {proposal.decisionReason && proposal.status !== "PROPOSED" && <p className="note muted">결정 사유: {proposal.decisionReason === "CYCLE_CHANGED_SINCE_PROPOSAL" ? "제안 뒤 주기가 바뀜" : proposal.decisionReason}</p>}
        <InlineProblem error={action.error} />
      </div>
    </article>
  );
}
