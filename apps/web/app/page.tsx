"use client";

// 내 업무(설계서 4부 2장): 직책이 지금 할 일을 먼저 보이고 해당 업무 화면으로 보낸다. 칸마다 GET /me가 허용한 기능일 때만 부른다.
import Link from "next/link";
import { crm } from "@/lib/crm-api";
import { CompensationList, RunCard, TaskList } from "@/lib/crm-ui";
import { roleLabel, useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Empty, Loading, Problem } from "@/lib/states";
import { useLoad } from "@/lib/use-load";

const roleMascot: Record<string, string> = {
  OWNER: "fam_owner", ADMIN: "fam_lead", MANAGER: "fam_lead", AGENT: "fam_agent", MARKETER: "fam_marketer", PLANNER: "fam_owner",
};

export default function WorkPage() {
  const { me, can } = useSession();
  if (!me?.organization) return null;
  const role = me.role ?? "";
  const nothing = !["CONVERSATION_READ", "TASK_READ", "COMPENSATION_READ", "ISSUE_READ", "FLOW_RESULTS_READ", "RECOVERY_RESULTS_READ", "CUSTOMER_STATE_READ"].some(can);

  return (
    <div className="page">
      <section className="work-hero rise" style={{ marginBottom: 18 }}>
        <img src={`/brand/${roleMascot[role] ?? "fam_agent"}.webp`} alt="" />
        <PageHead crumb="내 업무" title={`${me.user.displayName}님의 오늘 할 일`}
          desc={`${me.organization.name}에서 ${roleLabel[role] ?? "직원"} 직책으로 보고 있어요. 고르면 그 업무 화면으로 바로 이동해요.`} />
      </section>

      {nothing && <Empty title="이 직책에 열린 업무가 아직 없어요">새 로그인 방식에 연결된 기능이 늘어나면 여기에 보여요.</Empty>}

      <div className="grid-2">
        <div className="stack">
          {can("CONVERSATION_READ") && role !== "OWNER" && role !== "ADMIN" && <MyConversations />}
          {can("TASK_READ") && (
            <section className="card rise">
              <div className="card-head">
                <h2>{role === "AGENT" ? "내가 가져간 회복 확인 작업" : "회복 확인 작업"}</h2>
                <span className="sub">기한이 가까운 순서</span>
                <Link className="more" href="/recovery">관계 회복 열기</Link>
              </div>
              <TaskList scope={role === "AGENT" ? "mine" : "all"} limit={6} />
            </section>
          )}
          {can("COMPENSATION_READ") && (
            <section className="card tint-butter rise">
              <div className="card-head"><h2>결정을 기다리는 보상</h2><Link className="more" href="/approvals">승인함 열기</Link></div>
              <CompensationList status="REQUESTED" />
            </section>
          )}
          {can("FLOW_RESULTS_READ") && <FlowSummary />}
        </div>
        <aside className="stack">
          <RunCard />
          {role === "AGENT" && can("TASK_READ") && <QueueSummary />}
          {can("ISSUE_READ") && <IssueSummary />}
          {can("CUSTOMER_STATE_READ") && (
            <section className="card tint-sky rise">
              <div className="k">고객 한 명 보기</div>
              <p className="note">고객 번호로 생애 단계·관계 위험·고객 기록을 한 화면에서 봐요.</p>
              <Link className="btn small" style={{ marginTop: 10 }} href="/customers">고객 찾기</Link>
            </section>
          )}
        </aside>
      </div>
    </div>
  );
}

function QueueSummary() {
  const queue = useLoad(() => crm.tasks("queue", "OPEN"), []);
  return (
    <section className="card tint-rose rise">
      <div className="k">팀 대기열</div>
      {queue.loading && !queue.data ? <Loading lines={1} /> : queue.error ? <Problem error={queue.error} retry={queue.reload} /> : (
        <><div className="big num">{queue.data?.items.length ?? 0}건<small>아직 아무도 가져가지 않은 작업</small></div>
          <Link className="more-link" href="/recovery">대기열에서 가져가기</Link></>
      )}
    </section>
  );
}

function IssueSummary() {
  const issues = useLoad(() => crm.issues("OPEN"), []);
  const candidates = issues.data?.items.filter((issue) => issue.status === "CANDIDATE").length ?? 0;
  return (
    <section className="card tint-lav rise">
      <div className="k">반복 문제 확인 대기</div>
      {issues.loading && !issues.data ? <Loading lines={1} /> : issues.error ? <Problem error={issues.error} retry={issues.reload} /> : (
        <><div className="big num">{candidates}건<small>후보 · 열린 문제 {issues.data?.items.length ?? 0}건</small></div>
          <Link className="more-link" href="/issues">반복 문제 보기</Link></>
      )}
    </section>
  );
}

function FlowSummary() {
  const results = useLoad(() => crm.flowResults(), []);
  return (
    <section className="card tint-mint rise">
      <div className="card-head"><h2>소모품 재구매 흐름</h2><span className="pill dev">FAKE 발송</span><Link className="more" href="/flows">메시지 흐름 열기</Link></div>
      {results.loading && !results.data ? <Loading lines={2} /> : results.error ? <Problem error={results.error} retry={results.reload} /> : results.data && (
        <div className="facts" style={{ marginBottom: 0 }}>
          <div className="fact ok"><div className="k">흐름 받은 고객</div><div className="v num">{results.data.groups.TREATMENT.assigned}명<small>관찰 중 {results.data.groups.TREATMENT.observing}</small></div></div>
          <div className="fact"><div className="k">비교군</div><div className="v num">{results.data.groups.CONTROL.assigned}명</div></div>
          <div className="fact cs"><div className="k">1차 메시지 뒤 문의</div><div className="v num">{results.data.inquiryRates.find((row) => row.step === 1)?.inquiredCustomers ?? 0}명</div></div>
        </div>
      )}
    </section>
  );
}

function MyConversations() {
  // 목록은 쪽으로만 온다. 응답 필요·실행 확인·예외 승인·실행 실패 큐의 앞 쪽(각 큐는 기한 넘김이 먼저)을 모아 기한 순으로 다섯 건만 보인다
  const list = useLoad(async () => {
    const pages = await Promise.all(["HUMAN_RESPONSE_REQUIRED", "EXECUTION_CONFIRMATION", "EXCEPTION_APPROVAL", "EXECUTION_FAILED"]
      .map((queue) => crm.conversations({ queue, size: 20 })));
    const byId = new Map(pages.flatMap((page) => page.conversations).map((c) => [c.id, c]));
    return { conversations: [...byId.values()] };
  }, []);
  const urgent = (list.data?.conversations ?? []).filter((c) => c.status !== "CLOSED" && (c.responseRequired || c.approvalPending || c.executionFailed))
    .sort((a, b) => +new Date(a.nextResponseDueAt ?? a.updatedAt) - +new Date(b.nextResponseDueAt ?? b.updatedAt)).slice(0, 5);
  return (
    <section className="card tint-sky rise">
      <div className="card-head"><h2>응답이 필요한 상담</h2><span className="sub">기한 순서</span><Link className="more" href="/console">상담 작업대 열기</Link></div>
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
        !urgent.length ? <Empty title="지금 응답이 필요한 상담이 없어요" mascot={false} /> : (
          <div className="rows">
            {urgent.map((c) => (
              <Link key={c.id} className="row" href="/console">
                <span><span className="name">{c.customerName}</span><span className="meta" style={{ display: "block" }}>{c.subject}</span></span>
                <span className="meta">{c.approvalPending ? <span className="pill rose">승인 대기</span> : <span className="pill sky">응답 필요</span>}</span>
                <span className="meta">{c.assigneeName ?? "미배정"}</span>
                <span className="more-link">열기</span>
              </Link>
            ))}
          </div>
        )}
    </section>
  );
}
