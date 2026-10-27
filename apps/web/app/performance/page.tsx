"use client";

// 성과: 흐름과 회복의 결과를 비교군과 함께 본다. 표본이 모자라면 차이를 말하지 않는다. 지금 데이터는 FAKE 발송 기준이라 운영 성과로 쓰지 않는다.
import { crm } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { useLoad } from "@/lib/use-load";
import { FlowResultsCard, RecoveryResultsCard } from "@/lib/results";
import { PeriodReportCard } from "@/lib/period-report";
import { PageHead } from "@/lib/shell";
import { Forbidden, Loading, Problem, Unavailable } from "@/lib/states";

export default function PerformancePage() {
  const { can } = useSession();
  if (!can("FLOW_RESULTS_READ") && !can("RECOVERY_RESULTS_READ") && !can("KPI_READ")) return <div className="page"><PageHead crumb="성과" title="성과" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="성과" title="한 일이 관계를 바꿨나"
        desc="받은 고객과 받지 않은 비교군을 나란히 봐요. 지금 숫자는 FAKE 발송 기준이라 운영 성과로 쓰지 않아요." />
      <div className="grid-2">
        <div className="stack">{can("FLOW_RESULTS_READ") && <FlowResultsCard />}{can("FLOW_PERIOD_REPORT_READ") && <PeriodReportCard />}{can("KPI_READ") && <KpiCard />}</div>
        <aside className="stack">
          {can("RECOVERY_RESULTS_READ") && <RecoveryResultsCard />}
          <section className="card rise">
            <div className="k">생애 단계 이동표</div>
            <div style={{ marginTop: 8 }}><Unavailable title="단계 이동표는 아직 연결 전이에요" /></div>
          </section>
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
