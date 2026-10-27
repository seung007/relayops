"use client";

// 흐름 기간 보고(설계서 부록 B-10). 기준 기간은 회사 시간대의 진입 날짜, 결과는 진입마다 귀속 기간이 닫힌 뒤의 최신 판정 판.
// 구매·다른 상품 구매·문의·수신 거부는 서로 겹칠 수 있고, 관측 매출은 흐름 때문이라고 단정하지 않는다.
import { FormEvent, useState } from "react";
import { crm, type FlowPeriodGroup, type FlowPeriodReport } from "@/lib/crm-api";
import { formatDate, formatDateTime } from "@/lib/shell";
import { InlineProblem } from "@/lib/states";
import { useAction } from "@/lib/use-load";

const comparisonLabel: Record<FlowPeriodReport["comparison"]["status"], string> = {
  INSUFFICIENT_SAMPLE: "표본 부족(군마다 판정된 고객 30명 미만)",
  NO_CLEAR_DIFFERENCE: "차이 확인 안 됨(95% 구간이 0을 포함)",
  INCREASE_OBSERVED: "증가 관측",
  DECREASE_OBSERVED: "감소 관측",
};
const iso = (d: Date) => d.toISOString().slice(0, 10);
const cell = (g: FlowPeriodGroup, value: number | null) => (g.hidden ? "5명 미만 숨김" : value == null ? "—" : value.toLocaleString("ko-KR"));

export function PeriodReportCard() {
  const today = new Date();
  const [from, setFrom] = useState(iso(new Date(today.getTime() - 30 * 86400000)));
  const [to, setTo] = useState(iso(today));
  const [report, setReport] = useState<FlowPeriodReport | null>(null);
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    await action.run(async () => setReport(await crm.flowPeriodReport(from, to)));
  }
  return (
    <section className="card rise">
      <div className="card-head"><h2>기간 보고</h2><span className="pill dev">FAKE 발송</span><span className="sub">소모품 재구매 흐름</span></div>
      <form className="chip-row" onSubmit={submit} aria-label="기간 보고 조회">
        <label className="field">진입 시작일<input type="date" required value={from} onChange={(e) => setFrom(e.target.value)} /></label>
        <label className="field">진입 끝일<input type="date" required value={to} onChange={(e) => setTo(e.target.value)} /></label>
        <button className="btn small primary" style={{ alignSelf: "end" }} disabled={action.busy}>{action.busy ? "불러오는 중" : "보고 보기"}</button>
      </form>
      <InlineProblem error={action.error} />
      {report && (
        <div className="stack">
          <p className="note" style={{ margin: 0 }}>
            {formatDate(report.basisPeriod.from)}~{formatDate(report.basisPeriod.to)}에 들어온 고객({report.timeZone}) · 분모는 고객별 첫 진입 ·
            측정은 진입마다 {report.measurementWindow.replace("진입마다 ", "")} · {formatDateTime(report.asOfAt)} 기준
          </p>
          <div className="tbl-wrap">
            <table className="tbl">
              <thead><tr><th scope="col">항목</th><th scope="col">흐름 받은 고객</th><th scope="col">비교군</th></tr></thead>
              <tbody>
                {([
                  ["배정", (g: FlowPeriodGroup) => g.assigned.toLocaleString("ko-KR")],
                  ["관측 중", (g: FlowPeriodGroup) => g.observing.toLocaleString("ko-KR")],
                  ["판정 대기", (g: FlowPeriodGroup) => g.pendingJudgement.toLocaleString("ko-KR")],
                  ["판정됨", (g: FlowPeriodGroup) => g.judged.toLocaleString("ko-KR")],
                  ["같은 상품 재구매", (g: FlowPeriodGroup) => cell(g, g.targetPurchase)],
                  ["다른 상품 구매", (g: FlowPeriodGroup) => cell(g, g.otherPurchase)],
                  ["문의", (g: FlowPeriodGroup) => cell(g, g.inquiry)],
                  ["수신 거부", (g: FlowPeriodGroup) => cell(g, g.unsubscribe)],
                  ["재구매율", (g: FlowPeriodGroup) => (g.hidden ? "5명 미만 숨김" : g.targetRate == null ? "—" : `${(g.targetRate * 100).toFixed(1)}%`)],
                  ["관측 매출(원)", (g: FlowPeriodGroup) => cell(g, g.observedRevenueWon)],
                  ["판정 정정된 고객", (g: FlowPeriodGroup) => cell(g, g.corrected)],
                ] as [string, (g: FlowPeriodGroup) => string][]).map(([label, value]) => (
                  <tr key={label}><th scope="row">{label}</th><td className="num">{value(report.groups.TREATMENT)}</td><td className="num">{value(report.groups.CONTROL)}</td></tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="note" style={{ margin: 0 }}>
            재구매율 차이: {comparisonLabel[report.comparison.status]}
            {report.comparison.differencePoints != null && ` · ${report.comparison.differencePoints.toFixed(1)}%p (95% 구간 ${report.comparison.ci95LowPoints!.toFixed(1)}~${report.comparison.ci95HighPoints!.toFixed(1)})`}
          </p>
          {report.corrections.length > 0 && (
            <details>
              <summary>판정 정정 이력 {report.corrections.length}건</summary>
              <ul className="note">
                {report.corrections.map((c) => (
                  <li key={c.enrollmentId}>진입 {c.enrollmentId}: {c.revisions.map((r) => `판 ${r.revision} ${r.targetPurchase ? "재구매" : "재구매 없음"} ${r.observedRevenueWon.toLocaleString("ko-KR")}원`).join(" → ")}</li>
                ))}
              </ul>
            </details>
          )}
          <ul className="note muted" style={{ margin: 0 }}>{report.notes.map((n) => <li key={n}>{n}</li>)}</ul>
        </div>
      )}
    </section>
  );
}
