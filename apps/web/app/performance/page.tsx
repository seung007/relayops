"use client";

// 성과: 흐름과 회복의 결과를 비교군과 함께 본다. 표본이 모자라면 차이를 말하지 않는다. 지금 데이터는 FAKE 발송 기준이라 운영 성과로 쓰지 않는다.
import { crm } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { useLoad } from "@/lib/use-load";
import { FlowResultsCard, RecoveryResultsCard } from "@/lib/results";
import { PeriodReportCard } from "@/lib/period-report";
import { PageHead } from "@/lib/shell";
import { Empty, Forbidden, InlineProblem, Loading, Problem } from "@/lib/states";
import { FormEvent, useState } from "react";
import { stageLabel, type StageTransitions } from "@/lib/crm-api";

export default function PerformancePage() {
  const { can } = useSession();
  if (!can("FLOW_RESULTS_READ") && !can("RECOVERY_RESULTS_READ") && !can("KPI_READ") && !can("STAGE_TRANSITIONS_READ")) return <div className="page"><PageHead crumb="성과" title="성과" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="성과" title="한 일이 관계를 바꿨나"
        desc="받은 고객과 받지 않은 비교군을 나란히 봐요. 지금 숫자는 FAKE 발송 기준이라 운영 성과로 쓰지 않아요." />
      <div className="grid-2">
        <div className="stack">{can("FLOW_RESULTS_READ") && <FlowResultsCard />}{can("FLOW_PERIOD_REPORT_READ") && <PeriodReportCard />}{can("KPI_READ") && <KpiCard />}</div>
        <aside className="stack">
          {can("RECOVERY_RESULTS_READ") && <RecoveryResultsCard />}
          {can("STAGE_TRANSITIONS_READ") && <StageTransitionCard />}
        </aside>
      </div>
    </div>
  );
}

/** 운영 안전 지표(상담 처리·자동 처리 보류·실행 실패). 표본이 없으면 값을 만들지 않는다. */
function KpiCard() {
  const report = useLoad(() => crm.kpis(), []);
  return (
    <section className="card tint-sky rise">
      <div className="card-head"><h2>운영 안전 지표</h2><span className="sub">상담 처리 상태</span></div>
      {report.loading && !report.data ? <Loading lines={2} /> : report.error && !report.data ? <Problem error={report.error} retry={report.reload} /> : (
        <div className="tbl-wrap">
          <table className="tbl">
            <thead><tr><th scope="col">지표</th><th scope="col">값</th><th scope="col">표본</th></tr></thead>
            <tbody>
              {report.data!.metrics.map((m) => (
                <tr key={m.id}><th scope="row">{m.name}</th><td className="num">{m.sampleCount === 0 || m.value === null ? "표본 없음" : `${m.unit === "%" ? m.value.toFixed(1) : m.value}${m.unit}`}</td>
                  <td className="num">{m.sampleCount}</td></tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

const stageName = (code: string) => code === "NONE" ? "그 결과에 없음" : code === "NO_STAGE" ? "주문 없음(연락처만)" : stageLabel[code] ?? "기타";
const snapshotText = (s: StageTransitions["from"]) => s ? `${s.basisDate} 결과(${s.purpose === "CORRECTION" ? `정정 ${s.revision}판` : "정기"})` : "발행 없음";

/**
 * 생애 단계 이동표: 기간 시작일과 끝날의 발행 결과에서 고객별 단계를 맞댄 합계. 정정이 있으면 높은 판을 읽는다.
 * 그날 발행이 없으면 그 전 가장 가까운 결과를 쓰고 실제 날짜를 보인다. 같은 결과를 맞대면 이동을 말하지 않는다.
 */
function StageTransitionCard() {
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const [query, setQuery] = useState<{ from?: string; to?: string }>({});
  const report = useLoad(() => crm.stageTransitions(query.from, query.to), [query.from, query.to]);
  function submit(event: FormEvent) { event.preventDefault(); setQuery({ from: from || undefined, to: to || undefined }); }
  const data = report.data;
  const stages = data ? Array.from(new Set(data.rows.flatMap((r) => [r.fromStage, r.toStage]))) : [];
  const fromStages = data ? Array.from(new Set(data.rows.map((r) => r.fromStage))) : [];
  const toStages = data ? Array.from(new Set(data.rows.map((r) => r.toStage))) : [];
  const cell = (f: string, t: string) => data?.rows.find((r) => r.fromStage === f && r.toStage === t)?.customers ?? 0;
  return (
    <section className="card rise" aria-label="생애 단계 이동표">
      <div className="card-head"><h2>생애 단계 이동표</h2><span className="sub">지난 단계 → 이번 단계, 고객 수</span></div>
      <form className="inline-panel" onSubmit={submit}>
        <label className="field">시작일<input type="date" value={from} onChange={(e) => setFrom(e.target.value)} /></label>
        <label className="field">끝날<input type="date" value={to} onChange={(e) => setTo(e.target.value)} /></label>
        <button className="btn small">기간 보기</button>
      </form>
      {report.loading && !data ? <Loading lines={3} /> : report.error && !data ? <Problem error={report.error} retry={report.reload} /> : !data ? null
        : data.status === "NOT_PUBLISHED" ? <Empty title="이 기간 끝날까지 발행된 단계 결과가 없어요" mascot={false}>하루 실행의 상태 계산이 끝나면 보여요.</Empty> : (
          <>
            <p className="note">{snapshotText(data.from)} → {snapshotText(data.to)} · 고객 {data.customers ?? 0}명 · 시간대 {data.timezone}
              {data.status === "SAME_SNAPSHOT" ? " · 두 날짜가 같은 결과라 이동을 말하지 않아요" : data.status === "NO_START_SNAPSHOT" ? " · 시작일 전 결과가 없어 모두 '그 결과에 없음'에서 시작해요" : ""}</p>
            {stages.length > 0 && (
              <div className="tbl-wrap">
                <table className="tbl">
                  <thead><tr><th scope="col">지난 단계 \ 이번 단계</th>{toStages.map((t) => <th key={t} scope="col">{stageName(t)}</th>)}</tr></thead>
                  <tbody>
                    {fromStages.map((f) => (
                      <tr key={f}><th scope="row">{stageName(f)}</th>{toStages.map((t) => <td key={t} className="num">{cell(f, t) || ""}</td>)}</tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            <p className="note muted">같은 칸(대각선)은 단계가 그대로인 고객이에요. 합계만 보이고 고객 가치·원문은 싣지 않아요.</p>
          </>
        )}
    </section>
  );
}
