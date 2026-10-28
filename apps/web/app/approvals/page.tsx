"use client";

// 승인함: 금전 보상·개선 제안·정책 초안처럼 사람이 결정해야 하는 것만 모은다. 자기 승인 금지는 유형마다 다르다(설계서 3부 1장, 서버가 막음):
// 보상은 요청자, 정책은 작성자, 개선 제안은 승인을 요청한 사람. 실행은 FAKE다.
import { useState } from "react";
import Link from "next/link";
import { crm, type MyRequest } from "@/lib/crm-api";
import { CompensationList } from "@/lib/crm-ui";
import { ProposalDecision } from "@/lib/improve";
import { PolicyApprovalQueue } from "@/lib/policies";
import { useSession } from "@/lib/session";
import { formatDateTime, PageHead } from "@/lib/shell";
import { Empty, Forbidden, Loading, Problem } from "@/lib/states";
import { useLoad } from "@/lib/use-load";

export default function ApprovalsPage() {
  const { can } = useSession();
  const [status, setStatus] = useState<"REQUESTED" | "ALL">("REQUESTED");
  const proposals = can("PROPOSAL_DECIDE") && can("ISSUE_READ") && can("IMPROVEMENT_READ");
  if (!can("COMPENSATION_READ") && !proposals && !can("MY_REQUESTS_READ") && !can("POLICY_DECIDE")) return <div className="page"><PageHead crumb="승인함" title="승인함" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="승인함" title="사람이 결정할 일"
        desc="금전 보상·개선 제안·회사 정책은 사람이 승인해야 실행돼요. 보상은 요청한 사람이, 회사 정책은 작성한 사람이, 개선 제안은 승인을 요청한 사람이 직접 승인할 수 없어요." />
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
          {can("POLICY_DECIDE") && <PolicyApprovalQueue />}
        </div>
        <aside className="stack">
          {can("MY_REQUESTS_READ") && <MyRequests />}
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
                <ProposalDecision proposal={proposal} onChanged={drafts.reload} />
              </div>
            ))}
          </div>
        )}
    </section>
  );
}

const requestTypeLabel: Record<MyRequest["type"], string> = {
  COMPENSATION: "회복 보상", TRANSACTION_APPROVAL: "거래 승인", IMPROVEMENT_PROPOSAL: "개선 제안", FLOW_ADJUSTMENT: "흐름 기준 조정",
};
const requestStatusLabel: Record<string, string> = {
  REQUESTED: "결정 대기", PENDING: "결정 대기", DRAFT: "결정 대기", PROPOSED: "결정 대기", APPROVED: "승인", REJECTED: "거절",
  EXECUTED: "실행됨(FAKE)", EXECUTION_UNKNOWN: "실행 결과 확인 필요", EXPIRED: "기한 지남", STALE: "이미 반영돼 닫힘",
};

function MyRequests() {
  const [state, setState] = useState<"OPEN" | "DECIDED">("OPEN");
  const list = useLoad(() => crm.myRequests(state), [state]);
  return (
    <section className="card rise">
      <div className="card-head">
        <h2>내가 낸 요청</h2>
        <div className="tabs inline-tabs" role="tablist" aria-label="요청 상태">
          <button role="tab" aria-selected={state === "OPEN"} onClick={() => setState("OPEN")}>결정 대기</button>
          <button role="tab" aria-selected={state === "DECIDED"} onClick={() => setState("DECIDED")}>결정됨</button>
        </div>
      </div>
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !list.data?.items.length ? <Empty title={state === "OPEN" ? "결정을 기다리는 내 요청이 없어요" : "결정된 내 요청이 없어요"} mascot={false} /> : (
          <ul className="rule-list">
            {list.data.items.map((r) => (
              <li key={`${r.type}-${r.id}`}>
                <span className="pill">{requestTypeLabel[r.type]}</span> <Link href={r.href}>{r.summary}</Link>
                <div className="note muted" style={{ margin: 0 }}>
                  {r.requestedAt ? formatDateTime(r.requestedAt) : "—"} 요청 · {requestStatusLabel[r.status] ?? r.status}
                  {r.decidedAt && <> · {formatDateTime(r.decidedAt)} {r.decider ?? ""}</>}{r.decisionReason && <> · {r.decisionReason}</>}
                </div>
              </li>
            ))}
          </ul>
        )}
    </section>
  );
}
