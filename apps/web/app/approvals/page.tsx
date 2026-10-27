"use client";

// 승인함: 금전 보상과 개선 제안처럼 사람이 결정해야 하는 것만 모은다. 본인 요청은 본인이 승인하지 못하고(서버가 막음), 실행은 FAKE다.
import { useState } from "react";
import { crm } from "@/lib/crm-api";
import { CompensationList } from "@/lib/crm-ui";
import { ProposalDecision } from "@/lib/improve";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Empty, Forbidden, Loading, Problem, Unavailable } from "@/lib/states";
import { useLoad } from "@/lib/use-load";

export default function ApprovalsPage() {
  const { can } = useSession();
  const [status, setStatus] = useState<"REQUESTED" | "ALL">("REQUESTED");
  const proposals = can("PROPOSAL_DECIDE") && can("ISSUE_READ") && can("IMPROVEMENT_READ");
  if (!can("COMPENSATION_READ") && !proposals) return <div className="page"><PageHead crumb="승인함" title="승인함" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="승인함" title="사람이 결정할 일"
        desc="금전 보상과 개선 제안은 사람이 승인해야 실행돼요. 자기가 요청한 건은 승인할 수 없어요." />
      <div className="grid-2">
        <div className="stack">
          {can("COMPENSATION_READ") && (
            <section className="card tint-butter rise">
              <div className="card-head">
                <h2>회복 보상</h2>
                <div className="tabs inline-tabs" role="tablist" aria-label="보상 상태">
                  <button role="tab" aria-selected={status === "REQUESTED"} onClick={() => setStatus("REQUESTED")}>결정 대기</button>
                  <button role="tab" aria-selected={status === "ALL"} onClick={() => setStatus("ALL")}>전체</button>
                </div>
              </div>
              <CompensationList key={status} status={status === "REQUESTED" ? "REQUESTED" : undefined} />
            </section>
          )}
          {proposals && <ProposalQueue />}
        </div>
        <aside className="stack">
          <section className="card rise">
            <div className="k">내가 낸 요청</div>
            <div style={{ marginTop: 8 }}><Unavailable title="요청자 기준 목록은 아직 연결 전이에요">보상 요청은 관계 회복 화면의 작업 줄에서, 거래 승인은 상담 작업대에서 볼 수 있어요.</Unavailable></div>
          </section>
        </aside>
      </div>
    </div>
  );
}

function ProposalQueue() {
  const drafts = useLoad(async () => {
    const issues = await crm.issues("OPEN");
    const lists = await Promise.all(issues.items.map((issue) => crm.issueProposals(issue.issueId).then((list) => ({ issue, list }))));
    return lists.flatMap(({ issue, list }) => list.items.filter((proposal) => proposal.status === "DRAFT").map((proposal) => ({ issue, proposal })));
  }, []);
  return (
    <section className="card tint-lav rise">
      <div className="card-head"><h2>개선 제안</h2><span className="sub">열린 반복 문제의 작성 중 제안</span></div>
      {drafts.loading && !drafts.data ? <Loading lines={2} /> : drafts.error && !drafts.data ? <Problem error={drafts.error} retry={drafts.reload} /> :
        !drafts.data?.length ? <Empty title="결정을 기다리는 제안이 없어요" mascot={false} /> : (
          <div className="stack">
            {drafts.data.map(({ issue, proposal }) => (
              <div key={proposal.proposalId}>
                <p className="note" style={{ margin: "0 0 4px" }}>반복 문제: {issue.title} · {proposal.approvalRequested ? "승인 요청됨" : "작성 중"}</p>
                <p className="note" style={{ margin: "0 0 4px" }}>{proposal.problem}</p>
                <ProposalDecision proposalId={proposal.proposalId} onChanged={drafts.reload} />
              </div>
            ))}
          </div>
        )}
    </section>
  );
}
