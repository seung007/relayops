"use client";

// 메시지 흐름: 소모품 재구매 흐름 하나(설계서 7부 1장 첫 한 바퀴). 켜고 끄기·상품 주기는 사유와 함께 남기고, 결과는 비교군과 함께 본다.
// 범용 흐름 편집기는 없다. 발송은 FAKE이며 실제 메시지를 보내지 않는다.
import { FormEvent, useState } from "react";
import { crm, type FlowSwitch } from "@/lib/crm-api";
import { formatDateTime } from "@/lib/shell";
import { useLoad } from "@/lib/use-load";
import { RunCard } from "@/lib/crm-ui";
import { CycleProposalCard } from "@/lib/cycle-proposals";
import { ExperimentCard } from "@/lib/experiments";
import { FlowAdjustmentCard } from "@/lib/flow-adjustments";
import { FlowResultsCard } from "@/lib/results";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Forbidden, InlineProblem } from "@/lib/states";
import { useAction } from "@/lib/use-load";

export default function FlowsPage() {
  const { can } = useSession();
  const allowed = ["FLOW_RESULTS_READ", "FLOW_TOGGLE", "FLOW_EVALUATE", "PRODUCT_CYCLE_WRITE", "FLOW_ADJUSTMENT_READ"].some(can);
  return (
    <div className="page">
      <PageHead crumb="메시지 흐름" title="소모품 재구매 흐름"
        desc="고객마다 다 쓸 때쯤 1차·2차 안내를 보내고, 같은 상품을 다시 샀는지 비교군과 견줘요. 지금 환경의 발송은 FAKE예요." />
      {!allowed && <Forbidden />}
      <div className="grid-2">
        <div className="stack">{can("FLOW_RESULTS_READ") && <FlowResultsCard />}{can("AB_EXPERIMENT_READ") && <ExperimentCard />}{can("FLOW_ADJUSTMENT_READ") && <FlowAdjustmentCard />}{can("CYCLE_PROPOSAL_READ") && <CycleProposalCard />}</div>
        <aside className="stack">
          {can("FLOW_TOGGLE") && <FlowToggleCard />}
          {can("PRODUCT_CYCLE_WRITE") && <ProductCycleCard />}
          <RunCard />
        </aside>
      </div>
    </div>
  );
}

function FlowToggleCard() {
  const { can } = useSession();
  const [reason, setReason] = useState("");
  const [last, setLast] = useState<FlowSwitch | null>(null);
  const action = useAction();
  const state = useLoad(can("FLOW_STATE_READ") ? () => crm.flowState() : null, [last]);
  async function toggle(enable: boolean) {
    if (await action.run(async () => setLast(await crm.toggleFlow(enable, reason.trim())))) setReason("");
  }
  return (
    <section className="card tint-lav rise">
      <div className="k">흐름 켜고 끄기</div>
      <p className="note">켜도 매일 실행이 돌아야 고객이 들어가요. 사유는 감사 기록에 남아요.</p>
      {state.data && (
        <p className="note" role="status"><b>지금 {state.data.enabled ? "켜짐" : "꺼짐"}</b>{state.data.activatedAt ? ` · ${formatDateTime(state.data.activatedAt)}부터` : ""}
          {" "}· 비교군 {state.data.controlPercent}%{state.data.emergencyPaused ? " · 긴급 멈춤 중" : ""}</p>
      )}
      <label className="field" style={{ marginTop: 8 }}>사유<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>
      <div className="chip-row" style={{ marginTop: 8, marginBottom: 0 }}>
        <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => void toggle(true)}>켜기</button>
        <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void toggle(false)}>끄기</button>
      </div>
      {last && !state.data && <p className="note" role="status">지금 {last.enabled ? "켜짐" : "꺼짐"}{last.emergency_paused ? " · 긴급 멈춤 중" : ""} · 비교군 {last.control_percent}%</p>}
      <InlineProblem error={action.error} />
    </section>
  );
}

function ProductCycleCard() {
  const { can } = useSession();
  const products = useLoad(can("PRODUCT_READ") ? () => crm.products() : null, []);
  const [productId, setProductId] = useState("");
  const [days, setDays] = useState("30");
  const [enabled, setEnabled] = useState(true);
  const [expected, setExpected] = useState("0");
  const [reason, setReason] = useState("");
  const [saved, setSaved] = useState<string | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    setSaved(null);
    const ok = await action.run(async () => {
      const result = await crm.setProductCycle(productId, { cycleDays: Number(days), enabled, expectedVersion: Number(expected), reason: reason.trim() });
      setSaved(`상품 ${result.productId} 주기 ${result.cycleDays}일(판 ${result.version})로 저장했어요`);
      setExpected(String(result.version));
      await products.reload();
    });
    if (ok) setReason("");
  }
  return (
    <section className="card tint-butter rise">
      <div className="k">상품 사용 주기</div>
      <p className="note">7~365일. 그사이 다른 사람이 바꿨으면 판이 맞지 않아 저장하지 않아요.</p>
      <form className="stack-form" onSubmit={submit}>
        {products.data ? (
          <label className="field">상품<select required value={productId} onChange={(event) => {
            const picked = products.data!.items.find((p) => p.productId === event.target.value);
            setProductId(event.target.value);
            setExpected(String(picked?.cycle?.version ?? 0));
            if (picked?.cycle) { setDays(String(picked.cycle.cycleDays)); setEnabled(picked.cycle.enabled); }
          }}>
            <option value="">상품 고르기</option>
            {products.data.items.map((p) => <option key={p.productId} value={p.productId}>{p.name}{p.cycle ? ` · 지금 ${p.cycle.cycleDays}일(판 ${p.cycle.version})` : " · 주기 없음"}</option>)}
          </select></label>
        ) : (
          <label className="field">상품 번호<input inputMode="numeric" required value={productId} onChange={(event) => setProductId(event.target.value.replace(/[^0-9]/g, ""))} /></label>
        )}
        <label className="field">주기(일)<input type="number" min={7} max={365} required value={days} onChange={(event) => setDays(event.target.value)} /></label>
        <label className="field">지금 판<input type="number" min={0} required value={expected} onChange={(event) => setExpected(event.target.value)} /></label>
        <label className="check"><input type="checkbox" checked={enabled} onChange={(event) => setEnabled(event.target.checked)} />이 상품에 흐름 쓰기</label>
        <label className="field">사유<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
        <button className="btn small primary" disabled={action.busy || !productId || !reason.trim()}>{action.busy ? "저장 중" : "주기 저장"}</button>
      </form>
      {saved && <p className="note" role="status">{saved}</p>}
      <InlineProblem error={action.error} />
    </section>
  );
}
