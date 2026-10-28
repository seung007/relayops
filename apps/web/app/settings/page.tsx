"use client";

// 설정: 새 로그인 방식에 연결된 것은 보상 위임 한도·상태 정정·회사 정책이다. 단계 기준·채널·직원 관리는 연결 전으로 보인다.
import { FormEvent, useState } from "react";
import { crm, type CorrectionBatch } from "@/lib/crm-api";
import { RunCard } from "@/lib/crm-ui";
import { PolicyPanel } from "@/lib/policies";
import { SuggestScopeCard } from "@/lib/suggest-scope";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Forbidden, InlineProblem, Loading, Problem, Unavailable } from "@/lib/states";
import { useLongRun } from "@/lib/long-run";
import { useAction, useLoad } from "@/lib/use-load";

const correctionStatus: Record<string, string> = { RUNNING: "진행 중", SUCCEEDED: "끝남", FAILED: "실패(이어서 다시 실행 가능)" };

export default function SettingsPage() {
  const { can } = useSession();
  const allowed = ["COMPENSATION_READ", "COMPENSATION_LIMIT_SET", "STATE_RUN", "STATE_CORRECTION_RUN", "POLICY_READ", "ML_SCOPE_READ"].some(can);
  if (!allowed) return <div className="page"><PageHead crumb="설정" title="설정" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="설정" title="회사 기준" desc="바꾼 값은 판으로 남고, 바꾼 사람과 이유가 기록돼요." />
      <div className="grid-2">
        <div className="stack">
          {can("COMPENSATION_READ") && <LimitCard />}
          {can("STATE_CORRECTION_RUN") && <CorrectionCard />}
          {can("POLICY_READ") && <PolicyPanel />}
        </div>
        <aside className="stack">
          <RunCard />
          {can("ML_SCOPE_READ") && <SuggestScopeCard />}
          <section className="card rise">
            <div className="k">단계 기준·채널·직원 관리</div>
            <div style={{ marginTop: 8 }}><Unavailable title="이 설정들은 아직 연결 전이에요" /></div>
          </section>
        </aside>
      </div>
    </div>
  );
}

function LimitCard() {
  const { can } = useSession();
  const current = useLoad(() => crm.compensations("REQUESTED"), []);
  const [amount, setAmount] = useState("");
  const [reason, setReason] = useState("");
  const action = useAction();
  const limit = current.data?.limit ?? null;
  async function submit(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() => crm.setCompensationLimit(Number(amount), reason.trim(), limit?.version ?? 0));
    if (ok) { setAmount(""); setReason(""); }
    await current.reload(); // 판이 어긋나 거절되어도 지금 값을 다시 읽는다
  }
  return (
    <section className="card tint-butter rise">
      <div className="card-head"><h2>팀장 보상 위임 한도</h2><span className="sub">대표가 정해요</span></div>
      {current.loading && !current.data ? <Loading lines={1} /> : current.error && !current.data ? <Problem error={current.error} retry={current.reload} /> : (
        <div className="big num">{limit ? `${limit.managerLimitKrw.toLocaleString("ko-KR")}원` : "아직 정하지 않음"}<small>{limit ? `판 ${limit.version}` : "정하기 전에는 모든 보상이 대표 승인을 기다려요"}</small></div>
      )}
      {can("COMPENSATION_LIMIT_SET") && (
        <form className="inline-panel" style={{ marginTop: 10 }} onSubmit={submit}>
          <label className="field">새 한도(원)<input inputMode="numeric" required value={amount} onChange={(event) => setAmount(event.target.value.replace(/[^0-9]/g, ""))} /></label>
          <label className="field grow">정한 이유<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
          <button className="btn small primary" disabled={action.busy || !amount || !reason.trim()}>{action.busy ? "저장 중" : "한도 저장"}</button>
        </form>
      )}
      <InlineProblem error={action.error} />
    </section>
  );
}

function CorrectionCard() {
  const [from, setFrom] = useState("");
  const [reason, setReason] = useState("");
  const [long, setLong] = useState(false);
  const job = useLongRun<CorrectionBatch>("correction");
  const batch = job.view;
  async function submit(event: FormEvent) {
    event.preventDefault();
    await job.start(() => crm.startCorrection(from, reason.trim(), long));
  }
  return (
    <section className="card tint-mint rise">
      <div className="card-head"><h2>고객 상태 정정</h2><span className="sub">지난 날짜를 같은 입력 경계로 다시 계산</span></div>
      <p className="note" style={{ marginTop: 0 }}>원래 실행의 기준 시각과 설정 판을 그대로 써요. 30일이 넘으면 한 번 더 확인해요. 시작하면 서버에서 돌고 진행을 여기서 봐요.</p>
      <form className="inline-panel" onSubmit={submit}>
        <label className="field">시작일<input type="date" required value={from} max={new Date().toISOString().slice(0, 10)} onChange={(event) => setFrom(event.target.value)} /></label>
        <label className="field grow">정정 이유<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
        <label className="check"><input type="checkbox" checked={long} onChange={(event) => setLong(event.target.checked)} />30일 넘는 기간 확인</label>
        <button className="btn small primary" disabled={job.running || !from || !reason.trim()}>{job.running ? "정정 진행 중" : "정정 시작"}</button>
      </form>
      {batch && (
        <p className="note" role="status">정정 {batch.id}: {batch.fromDate} ~ {batch.toDate} · {batch.resumable && batch.status === "RUNNING" ? "멈춤(서버가 다시 시작됨)" : correctionStatus[batch.status] ?? "확인 필요"} · 끝난 날 {batch.datesDone}일
          {job.offline ? " · 서버 연결이 끊겼어요. 다시 연결되면 이어서 보여요" : ""}
          {batch.resumable && <> · <button className="btn small" onClick={() => void job.start(() => crm.resumeCorrection(batch.id))}>이어서 실행</button></>}</p>
      )}
      <InlineProblem error={job.error} />
    </section>
  );
}
