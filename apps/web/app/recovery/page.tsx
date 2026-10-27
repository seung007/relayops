"use client";

// 관계 회복(설계서 2부 회복 흐름): 회복 확인 작업을 가져가고 끝내고, 필요하면 보상 승인을 요청한다. 결과는 실험군·대조군 비교로만 본다.
import { useState } from "react";
import { RunCard, TaskList } from "@/lib/crm-ui";
import { RecoveryEntries } from "@/lib/recovery-entries";
import { RecoveryResultsCard } from "@/lib/results";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Forbidden } from "@/lib/states";

type Scope = "mine" | "queue" | "all";
const scopeLabel: Record<Scope, string> = { mine: "내 작업", queue: "대기열", all: "전체" };

export default function RecoveryPage() {
  const { me, can } = useSession();
  const agent = me?.role === "AGENT";
  const scopes: Scope[] = agent ? ["mine", "queue"] : ["all", "queue"];
  const [scope, setScope] = useState<Scope>(scopes[0]);
  const [version, setVersion] = useState(0);
  const allowed = can("TASK_READ") || can("RECOVERY_RESULTS_READ") || can("RECOVERY_EVALUATE") || can("RECOVERY_ENTRY_READ");

  return (
    <div className="page">
      <PageHead crumb="관계 회복" title="불만이 남은 고객 다시 챙기기"
        desc="해결 안 됨·낮은 만족도·같은 문제 재문의가 쌓인 고객에게 확인 작업을 만들고, 사람이 연락해 끝내요. 금전 보상은 승인 아래에서만 실행돼요." />
      {!allowed && <Forbidden />}
      <div className="grid-2">
        <div className="stack">
          {can("RECOVERY_ENTRY_READ") && <RecoveryEntries />}
          {can("TASK_READ") && (
            <section className="card rise">
              <div className="card-head">
                <h2>회복 확인 작업</h2>
                <div className="tabs inline-tabs" role="tablist" aria-label="작업 범위">
                  {scopes.map((key) => <button key={key} role="tab" aria-selected={scope === key} onClick={() => setScope(key)}>{scopeLabel[key]}</button>)}
                </div>
              </div>
              {agent && scope === "queue" && <p className="note" style={{ marginTop: 0 }}>대기열은 요약만 보여요. 가져가면 고객 정보를 볼 수 있어요.</p>}
              <TaskList key={`${scope}:${version}`} scope={scope} onChanged={() => setVersion((n) => n + 1)} />
            </section>
          )}
        </div>
        <aside className="stack">
          <RunCard />
          {can("RECOVERY_RESULTS_READ") && <RecoveryResultsCard />}
        </aside>
      </div>
    </div>
  );
}
