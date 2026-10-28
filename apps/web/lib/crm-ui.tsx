"use client";

// 여러 화면이 함께 쓰는 고객 관계 업무 칸. 모두 세션 주소(lib/crm-api)만 부르고, 버튼은 GET /me가 허용한 기능일 때만 보인다.
import Link from "next/link";
import { FormEvent, useState } from "react";
import {
  compensationLabel, crm, type Compensation, type Comparison, type RunResult, type Task, taskLabel,
} from "@/lib/crm-api";
import { formatDateTime } from "@/lib/shell";
import { useSession } from "@/lib/session";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";
import { useLongRun } from "@/lib/long-run";

export const resolutionLabel: Record<string, string> = {
  CONTACTED: "고객과 연락함", NO_ACTION_NEEDED: "조치가 필요 없음", UNREACHABLE: "연락이 닿지 않음",
};

export function dueText(value: string): { text: string; late: boolean } {
  const minutes = Math.round((+new Date(value) - Date.now()) / 60000);
  if (minutes < 0) return { text: minutes > -1440 ? `${Math.round(-minutes / 60)}시간 지남` : `${Math.round(-minutes / 1440)}일 지남`, late: true };
  if (minutes < 120) return { text: `${minutes}분 남음`, late: false };
  if (minutes < 2880) return { text: `${Math.round(minutes / 60)}시간 남음`, late: false };
  return { text: `${Math.round(minutes / 1440)}일 남음`, late: false };
}

const statusPill: Record<string, string> = { OPEN: "sky", IN_PROGRESS: "lav", DONE: "mint", CANCELLED: "", REQUESTED: "butter", APPROVED: "mint", REJECTED: "rose", EXECUTED: "mint" };

export function Pill({ code, labels }: { code: string; labels: Record<string, string> }) {
  return <span className={`pill ${statusPill[code] ?? ""}`}>{labels[code] ?? "기타"}</span>;
}

/** 회복 확인 작업 목록. 가져가기·끝내기·보상 요청·취소를 줄 안에서 펼쳐 처리한다(창 띄우기 없음). */
export function TaskList({ scope, status, limit, onChanged }: {
  scope: "queue" | "mine" | "all"; status?: "OPEN" | "IN_PROGRESS" | "DONE" | "CANCELLED"; limit?: number; onChanged?: () => void;
}) {
  const tasks = useLoad(() => crm.tasks(scope, status), [scope, status]);
  if (tasks.loading && !tasks.data) return <Loading lines={3} />;
  if (tasks.error && !tasks.data) return <Problem error={tasks.error} retry={tasks.reload} />;
  const items = [...(tasks.data?.items ?? [])].sort((a, b) => +new Date(a.dueAt) - +new Date(b.dueAt));
  if (!items.length) return <Empty title={scope === "mine" ? "가져간 작업이 없어요" : "확인할 작업이 없어요"} mascot={false} />;
  return (
    <div className="rows">
      {items.slice(0, limit ?? items.length).map((task) => (
        <TaskRow key={task.id} task={task} onChanged={async () => { await tasks.reload(); onChanged?.(); }} />
      ))}
    </div>
  );
}

function TaskRow({ task, onChanged }: { task: Task; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const [open, setOpen] = useState<"complete" | "compensation" | "cancel" | "assign" | null>(null);
  const action = useAction();
  const due = dueText(task.dueAt);

  async function claim() {
    await action.run(() => crm.claim(task));
    await onChanged(); // 다른 사람이 먼저 가져갔어도 목록을 새로 고치고, 오류는 이 줄에 남긴다
  }

  return (
    <div className="task-row">
      <div className="row">
        <span>
          <span className="name">{taskLabel[task.kind] ?? "확인 작업"}</span>
          <span className="meta" style={{ display: "block" }}>{taskLabel[task.reasonCode] ?? "사유 확인 필요"}</span>
        </span>
        <span className="meta">
          {task.customerId ? <Link className="more-link" href={`/customers/${task.customerId}`}>고객 {task.customerId}</Link> : "고객 정보 가림"}
        </span>
        <span className="meta num">{due.late && task.status !== "DONE" ? <b style={{ color: "var(--red)" }}>{due.text}</b> : due.text}</span>
        <span className="row-acts">
          <Pill code={task.status} labels={taskLabel} />
          {can("TASK_CLAIM") && task.status === "OPEN" && <button className="btn small" disabled={action.busy} onClick={() => void claim()}>가져가기</button>}
          {can("TASK_COMPLETE") && task.status === "IN_PROGRESS" &&
            <button className="btn small" aria-expanded={open === "complete"} onClick={() => setOpen(open === "complete" ? null : "complete")}>끝내기</button>}
          {can("COMPENSATION_REQUEST") && task.kind === "RECOVERY_CHECK" && task.status === "IN_PROGRESS" &&
            <button className="btn small" aria-expanded={open === "compensation"} onClick={() => setOpen(open === "compensation" ? null : "compensation")}>보상 요청</button>}
          {can("TASK_ASSIGN") && (task.status === "OPEN" || task.status === "IN_PROGRESS") &&
            <button className="btn small" aria-expanded={open === "assign"} onClick={() => setOpen(open === "assign" ? null : "assign")}>배정</button>}
          {can("TASK_CANCEL") && (task.status === "OPEN" || task.status === "IN_PROGRESS") &&
            <button className="btn small" aria-expanded={open === "cancel"} onClick={() => setOpen(open === "cancel" ? null : "cancel")}>취소</button>}
        </span>
      </div>
      <InlineProblem error={action.error} />
      {open === "complete" && <CompleteForm task={task} onDone={async () => { setOpen(null); await onChanged(); }} />}
      {open === "compensation" && <CompensationForm task={task} onDone={async () => { setOpen(null); await onChanged(); }} />}
      {open === "cancel" && <CancelForm task={task} onDone={async () => { setOpen(null); await onChanged(); }} />}
      {open === "assign" && <AssignTaskForm task={task} onDone={async () => { setOpen(null); await onChanged(); }} />}
    </div>
  );
}

function CompleteForm({ task, onDone }: { task: Task; onDone: () => Promise<void> }) {
  const [code, setCode] = useState("CONTACTED");
  const [note, setNote] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.complete(task, code, note.trim()))) await onDone();
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field">결과<select value={code} onChange={(event) => setCode(event.target.value)}>
        {Object.entries(resolutionLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
      </select></label>
      <label className="field grow">처리 메모<input required value={note} onChange={(event) => setNote(event.target.value)} placeholder="고객과 무엇을 했는지" /></label>
      <button className="btn small primary" disabled={action.busy || !note.trim()}>{action.busy ? "저장 중" : "끝내기"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

function CompensationForm({ task, onDone }: { task: Task; onDone: () => Promise<void> }) {
  const [kind, setKind] = useState("COUPON");
  const [amount, setAmount] = useState("");
  const [reason, setReason] = useState("");
  const action = useAction();
  const value = Number(amount);
  const valid = Number.isInteger(value) && value > 0 && reason.trim().length > 0;
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!valid) return;
    if (await action.run(() => crm.requestCompensation(task, kind, value, reason.trim()))) await onDone();
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field">종류<select value={kind} onChange={(event) => setKind(event.target.value)}>
        <option value="COUPON">쿠폰</option><option value="GOODWILL_REFUND">호의 환불</option>
      </select></label>
      <label className="field">금액(원)<input inputMode="numeric" required value={amount} onChange={(event) => setAmount(event.target.value.replace(/[^0-9]/g, ""))} /></label>
      <label className="field grow">요청 사유<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
      <button className="btn small primary" disabled={action.busy || !valid}>{action.busy ? "요청 중" : "승인 요청"}</button>
      <p className="note" style={{ flexBasis: "100%" }}>요청만 남겨요. 팀장·대표가 승인해야 하고, 지금 환경의 실행은 FAKE예요.</p>
      <InlineProblem error={action.error} />
    </form>
  );
}

function AssignTaskForm({ task, onDone }: { task: Task; onDone: () => Promise<void> }) {
  const candidates = useLoad(() => crm.assigneeCandidates(), []);
  const [assignee, setAssignee] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (assignee && await action.run(() => crm.assign(task, assignee))) await onDone();
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field grow">담당<select value={assignee} onChange={(event) => setAssignee(event.target.value)}>
        <option value="">담당 고르기</option>
        {(candidates.data?.items ?? []).map((m) => <option key={m.userId} value={m.userId}>{m.displayName}{m.availableForAssignment ? "" : " (배정 쉼)"}</option>)}
      </select></label>
      <button className="btn small primary" disabled={action.busy || !assignee}>{action.busy ? "배정 중" : "배정"}</button>
      <InlineProblem error={action.error ?? candidates.error} />
    </form>
  );
}

function CancelForm({ task, onDone }: { task: Task; onDone: () => Promise<void> }) {
  const [reason, setReason] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.cancel(task, reason.trim()))) await onDone();
  }
  return (
    <form className="inline-panel" onSubmit={submit}>
      <label className="field grow">취소 사유<input required value={reason} onChange={(event) => setReason(event.target.value)} /></label>
      <button className="btn small" disabled={action.busy || !reason.trim()}>{action.busy ? "취소 중" : "작업 취소"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}

/** 보상 요청 목록과 결정. 본인 요청·한도 미설정·판 충돌은 서버가 거절하고 그 이유를 그대로 보인다. */
export function CompensationList({ status, onChanged }: { status?: string; onChanged?: () => void }) {
  const list = useLoad(() => crm.compensations(status), [status]);
  if (list.loading && !list.data) return <Loading lines={3} />;
  if (list.error && !list.data) return <Problem error={list.error} retry={list.reload} />;
  const items = list.data?.items ?? [];
  return (
    <>
      <p className="note">팀장 위임 한도: {list.data?.limit ? <b className="num">{list.data.limit.managerLimitKrw.toLocaleString("ko-KR")}원</b> : <b>아직 정하지 않음</b>}
        {" "}· 한도가 없거나 넘으면 대표 승인을 기다려요. 실행은 FAKE예요.</p>
      {!items.length ? <Empty title="결정을 기다리는 보상 요청이 없어요" mascot={false} /> : (
        <div className="stack" style={{ marginTop: 10 }}>
          {items.map((item) => <CompensationItem key={item.id} item={item} onChanged={async () => { await list.reload(); onChanged?.(); }} />)}
        </div>
      )}
    </>
  );
}

function CompensationItem({ item, onChanged }: { item: Compensation; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const [reason, setReason] = useState("");
  const action = useAction();
  async function decide(decision: "APPROVED" | "REJECTED") {
    const ok = await action.run(() => crm.decideCompensation(item, decision, reason.trim()));
    if (ok) setReason("");
    await onChanged();
  }
  return (
    <article className="approval-item">
      <header>
        <span className="pill butter">보상</span>
        <b className="num">{compensationLabel[item.kind] ?? "보상"} {item.amountKrw.toLocaleString("ko-KR")}원</b>
        <Pill code={item.status} labels={compensationLabel} />
        {item.decisionReason && <span className="pill">{compensationLabel[item.decisionReason] ?? "결정 사유 있음"}</span>}
        <Link className="more" href={`/customers/${item.customerId}`}>고객 {item.customerId}</Link>
      </header>
      <div className="context-section">
        <p className="note" style={{ marginTop: 0 }}>요청 사유: {item.reason}</p>
        <p className="note muted">요청 {formatDateTime(item.createdAt)}</p>
        {can("COMPENSATION_DECIDE") && item.status === "REQUESTED" && (
          <div className="inline-panel" style={{ marginTop: 8 }}>
            <label className="field grow">결정 사유<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>
            <button className="btn small primary" disabled={action.busy || !reason.trim()} onClick={() => void decide("APPROVED")}>승인</button>
            <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void decide("REJECTED")}>기각</button>
          </div>
        )}
        <InlineProblem error={action.error} />
      </div>
    </article>
  );
}

/** 하루 실행 버튼. 서버는 접수만 하고(202) 실행은 서버에서 돈다. 진행은 상태 주소로 보고, 새로 고침·연결 끊김 뒤에도 같은 실행을 이어 본다. */
export function RunCard() {
  const { can } = useSession();
  const runs = [
    { capability: "STATE_RUN", key: "state", label: "오늘 고객 상태 계산", call: crm.runStateCalculation },
    { capability: "RECOVERY_EVALUATE", key: "recovery", label: "관계 회복 평가", call: crm.runRecoveryEvaluation },
    { capability: "FLOW_EVALUATE", key: "flow", label: "재구매 흐름 평가", call: crm.runFlowEvaluation },
  ].filter((run) => can(run.capability));
  if (!runs.length) return null;
  return (
    <section className="card tint-lav rise">
      <div className="k">하루 실행</div>
      <p className="note">자동 예약은 꺼져 있어요. 재구매 흐름은 오늘 상태 계산이 끝난 뒤에 돌아요. 누르면 접수하고, 진행은 아래에 보여요.</p>
      {runs.map((run) => <RunRow key={run.key} runKey={run.key} label={run.label} call={run.call} />)}
      {can("JOB_RUN_RESUME") && <EarlierRuns />}
    </section>
  );
}

const jobLabel = (key: string) => key.startsWith("crm.customer-state") ? "고객 상태 계산" : key.startsWith("crm.recovery") ? "관계 회복 평가"
  : key.startsWith("crm.flow-evaluation") ? "재구매 흐름 평가" : key;

/** 자정을 넘겨 끊긴 지난 실행. 오늘 실행과 섞지 않고 그 실행의 기준일 그대로 이어 간다. */
function EarlierRuns() {
  const list = useLoad(() => crm.unfinishedRuns(), []);
  if (!list.data?.items.length) return null;
  return (
    <div className="stack" style={{ marginTop: 8 }}>
      <p className="note" style={{ margin: 0 }}>끝나지 않은 지난 실행이 있어요. 그날 기준으로 이어 가요.</p>
      {list.data.items.map((item) => <EarlierRun key={item.runId} item={item} onDone={list.reload} />)}
    </div>
  );
}

function EarlierRun({ item, onDone }: { item: { runId: string; jobKey: string; basisDate: string; processedCount: number }; onDone: () => Promise<void> }) {
  const job = useLongRun<RunResult>(`resume.${item.runId}`);
  return (
    <div className="inline-panel">
      <button className="btn small" disabled={job.running} onClick={() => void job.start(() => crm.resumeRun(item.runId)).then(onDone)}>
        {job.running ? "이어 가는 중" : `${item.basisDate} ${jobLabel(item.jobKey)} 이어 가기`}</button>
      {job.view && <span className="note" role="status">처리 <span className="num">{job.view.processedCount}</span>명 · {runStatus[job.view.status] ?? job.view.status}</span>}
      <InlineProblem error={job.error} />
    </div>
  );
}

function RunRow({ runKey, label, call }: { runKey: string; label: string; call: () => Promise<RunResult> }) {
  const job = useLongRun<RunResult>(`daily.${runKey}`);
  const run = job.view;
  return (
    <div className="inline-panel" style={{ marginTop: 8 }}>
      <button className="btn small" disabled={job.running} onClick={() => void job.start(call)}>{job.running ? `${label} 진행 중` : label}</button>
      {run && (
        <span className="note" role="status">기준일 {run.basisDate} · {run.skipped ? "오늘 이미 끝남" : run.resumable ? "멈춤(다시 누르면 이어서 계산)" : runStatus[run.status] ?? "확인 필요"}
          {" "}· 처리 <span className="num">{run.processedCount}</span>명{run.errorCode && !run.resumable ? " · 실패(다시 누르면 이어서 계산)" : ""}
          {job.offline ? " · 서버 연결이 끊겼어요. 다시 연결되면 이어서 보여요" : ""}</span>
      )}
      <InlineProblem error={job.error} />
    </div>
  );
}

const runStatus: Record<string, string> = { SUCCEEDED: "끝남", FAILED: "실패", RUNNING: "계산 중", READY: "시작 전" };

const pct = (value: number | null | undefined) => (value === null || value === undefined ? "-" : `${(value * 100).toFixed(1)}%`);

/** 실험군·대조군 비교. 표본이 모자라면 차이를 말하지 않는다. 데이터 종류(FAKE)를 함께 보인다. */
export function ComparisonNote({ comparison }: { comparison: Comparison }) {
  if (comparison.status === "INSUFFICIENT_SAMPLE") {
    return <p className="note">표본이 모자라 아직 비교하지 않아요(군마다 끝난 고객 {comparison.minimumClosedPerGroup}명 이상 필요).</p>;
  }
  return (
    <p className="note">차이 {pct(comparison.difference)} (95% 구간 {pct(comparison.ci95Low)} ~ {pct(comparison.ci95High)}) ·{" "}
      {comparison.status === "DIFFERENCE" ? "구간이 0을 넘지 않아 차이가 있다고 봐요" : "뚜렷한 차이가 없어요"}</p>
  );
}

export { pct };
