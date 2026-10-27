"use client";

// 성과: 흐름과 회복의 결과를 비교군과 함께 본다. 표본이 모자라면 차이를 말하지 않는다. 지금 데이터는 FAKE 발송 기준이라 운영 성과로 쓰지 않는다.
import { useSession } from "@/lib/session";
import { FlowResultsCard, RecoveryResultsCard } from "@/lib/results";
import { PageHead } from "@/lib/shell";
import { Forbidden, Unavailable } from "@/lib/states";

export default function PerformancePage() {
  const { can } = useSession();
  if (!can("FLOW_RESULTS_READ") && !can("RECOVERY_RESULTS_READ")) return <div className="page"><PageHead crumb="성과" title="성과" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="성과" title="한 일이 관계를 바꿨나"
        desc="받은 고객과 받지 않은 비교군을 나란히 봐요. 지금 숫자는 FAKE 발송 기준이라 운영 성과로 쓰지 않아요." />
      <div className="grid-2">
        <div className="stack">{can("FLOW_RESULTS_READ") && <FlowResultsCard />}</div>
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
