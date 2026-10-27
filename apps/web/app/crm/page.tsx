"use client";

// 세션 신원 업무 화면(최소 연결). 시각 디자인은 별도 작업이 정한다. 여기서는 실제 API·역할·상태·실패를 그대로 보인다.
import { FormEvent, useCallback, useEffect, useState } from "react";
import {
  ApiError, Compensation, Lineage, compensationLabel, conditionLabel, crm, CustomerRisk, CustomerState, LoginResult, Me, reasonLabel, RunResult, stageLabel, stateRunStatusLabel, Task,
  taskLabel, Timeline, timelineLabel, TypeSuggestion,
} from "@/lib/crm-api";

function message(error: unknown): string {
  const known = error as ApiError;
  return known?.message ? `${known.message} (${known.code})` : "요청을 처리하지 못했어요.";
}

export default function CrmPage() {
  const [me, setMe] = useState<Me | null>(null);
  const [login, setLogin] = useState<LoginResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [changes, setChanges] = useState(0); // 한 패널의 변경을 다른 패널이 다시 불러오게 한다

  useEffect(() => {
    crm.me().then(setMe).catch(() => setMe(null));
  }, []);

  async function submitLogin(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    setError(null);
    try {
      const result = await crm.login(String(form.get("email")), String(form.get("password")));
      setLogin(result);
      setMe(await crm.me());
    } catch (failure) {
      setError(message(failure));
    }
  }

  async function choose(organizationId: string) {
    setError(null);
    try {
      setMe(await crm.selectOrganization(organizationId));
    } catch (failure) {
      setError(message(failure));
    }
  }

  async function logout() {
    await crm.logout().catch(() => undefined);
    setMe(null);
    setLogin(null);
  }

  return (
    <main className="mx-auto max-w-5xl space-y-6 p-6 text-sm text-slate-900">
      <header className="flex items-center justify-between">
        <h1 className="text-lg font-semibold">고객 관계 업무</h1>
        {me && (
          <div className="flex items-center gap-3 text-slate-600">
            <span>{me.user.displayName} · {me.organization ? `${me.organization.name} (${me.role})` : "회사 미선택"}</span>
            <button className="rounded border px-2 py-1" onClick={logout}>로그아웃</button>
          </div>
        )}
      </header>
      {error && <p role="alert" className="rounded border border-red-300 bg-red-50 p-3 text-red-800">{error}</p>}

      {!me && (
        <form onSubmit={submitLogin} className="max-w-sm space-y-3 rounded border p-4">
          <h2 className="font-medium">직원 로그인</h2>
          <label className="block">이메일<input name="email" type="email" required className="mt-1 w-full rounded border px-2 py-1" /></label>
          <label className="block">비밀번호<input name="password" type="password" required className="mt-1 w-full rounded border px-2 py-1" /></label>
          <button className="rounded bg-slate-900 px-3 py-1.5 text-white">로그인</button>
        </form>
      )}

      {me && !me.organization && (
        <section className="space-y-2 rounded border p-4">
          <h2 className="font-medium">회사 선택</h2>
          {(login?.organizations ?? []).length === 0 && <p className="text-slate-600">고를 수 있는 회사가 없어요. 다시 로그인해 주세요.</p>}
          {(login?.organizations ?? []).map((organization) => (
            <button key={organization.id} className="mr-2 rounded border px-3 py-1" onClick={() => choose(organization.id)}>
              {organization.name} · {organization.role}
            </button>
          ))}
        </section>
      )}

      {me?.organization && (
        <>
          <p className="text-slate-600">이 역할이 쓸 수 있는 기능: {me.capabilities.length ? me.capabilities.join(", ") : "없음"}</p>
          {me.capabilities.includes("CUSTOMER_STATE_READ") && <CustomerPanel canRisk={me.capabilities.includes("CUSTOMER_RISK_READ")} />}
          {me.capabilities.includes("TASK_READ") && <TaskPanel role={me.role ?? ""} canClaim={me.capabilities.includes("TASK_CLAIM")}
            canRequestCompensation={me.capabilities.includes("COMPENSATION_REQUEST")} onChange={() => setChanges((n) => n + 1)} />}
          {me.capabilities.includes("COMPENSATION_READ") && <CompensationPanel canDecide={me.capabilities.includes("COMPENSATION_DECIDE")}
            canSetLimit={me.capabilities.includes("COMPENSATION_LIMIT_SET")} changes={changes} />}
          {me.capabilities.includes("CONVERSATION_TYPE_READ") && <ConversationTypePanel />}
          {me.capabilities.includes("LINEAGE_READ") && <LineagePanel />}
          {(me.capabilities.includes("RECOVERY_EVALUATE") || me.capabilities.includes("FLOW_EVALUATE") || me.capabilities.includes("STATE_RUN")) && (
            <RunPanel recovery={me.capabilities.includes("RECOVERY_EVALUATE")} flow={me.capabilities.includes("FLOW_EVALUATE")}
              state={me.capabilities.includes("STATE_RUN")} />
          )}
        </>
      )}
    </main>
  );
}

function CustomerPanel({ canRisk }: { canRisk: boolean }) {
  const [customerId, setCustomerId] = useState("");
  const [state, setState] = useState<CustomerState | null>(null);
  const [risk, setRisk] = useState<CustomerRisk | null>(null);
  const [timeline, setTimeline] = useState<Timeline | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function lookup(event: FormEvent) {
    event.preventDefault();
    setLoading(true);
    setError(null);
    setState(null);
    setRisk(null);
    setTimeline(null);
    try {
      const [nextState, nextTimeline] = await Promise.all([crm.state(customerId), crm.timeline(customerId)]);
      setState(nextState);
      setTimeline(nextTimeline);
      if (canRisk) setRisk(await crm.risk(customerId));
    } catch (failure) {
      setError(message(failure));
    } finally {
      setLoading(false);
    }
  }

  return (
    <section className="space-y-4 rounded border p-4">
      <form onSubmit={lookup} className="flex gap-2">
        <input value={customerId} onChange={(event) => setCustomerId(event.target.value)} placeholder="고객 번호" required
          className="w-40 rounded border px-2 py-1" />
        <button className="rounded border px-3 py-1" disabled={loading}>{loading ? "불러오는 중…" : "고객 보기"}</button>
      </form>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {state && (
        <div className="grid gap-4 md:grid-cols-2">
          <StateCard state={state} />
          {risk && (
            <article className="space-y-2 rounded bg-slate-50 p-3">
              <h3 className="font-medium">관계 위험 점수 {risk.score} (기준 {risk.threshold})</h3>
              {risk.episodeStart && <p>위험 구간 시작 {risk.episodeStart}</p>}
              <ul className="list-inside list-disc text-slate-700">
                {(risk.evidence ?? risk.conditions.map((condition) => ({ condition, conversationId: "", experiencedAt: "" }))).map((item, index) => (
                  <li key={index}>{conditionLabel[item.condition] ?? item.condition}{item.conversationId && ` · 상담 ${item.conversationId}`}</li>
                ))}
              </ul>
              {risk.severeReview && risk.severeReview.length > 0 && <p className="text-red-700">즉시 검토가 필요한 의견이 있어요</p>}
              <p className="text-xs text-slate-500">원천 상태: {Object.entries(risk.coverage).map(([key, value]) => `${conditionLabel[key] ?? key} ${value === "DERIVED" ? "연결됨" : "기록된 것만"}`).join(" · ")}</p>
            </article>
          )}
        </div>
      )}
      {timeline && (
        <article>
          <h3 className="mb-2 font-medium">고객 기록</h3>
          {timeline.items.length === 0 ? <p className="text-slate-600">기록이 없어요.</p> : (
            <ol className="space-y-1">
              {timeline.items.map((item, index) => (
                <li key={index} className="flex gap-3">
                  <time className="w-44 text-slate-500">{new Date(item.occurredAt).toLocaleString("ko-KR", { timeZone: "Asia/Seoul" })}</time>
                  <span>{timelineLabel[item.type] ?? item.type}{item.orderId && ` · 주문 ${item.orderId}`}{item.conversationId && ` · 상담 ${item.conversationId}`}
                    {item.messagePurpose && ` · ${timelineLabel[item.messagePurpose] ?? item.messagePurpose} ${item.messageStep ?? ""}차`}
                    {item.status && ` · ${timelineLabel[item.status] ?? item.status}`}{item.score !== undefined && ` · ${item.score}점`}{item.validOrder === false && " · 유효 주문 아님"}</span>
                </li>
              ))}
            </ol>
          )}
        </article>
      )}
    </section>
  );
}

function TaskPanel({ role, canClaim, canRequestCompensation, onChange }: { role: string; canClaim: boolean; canRequestCompensation: boolean; onChange: () => void }) {
  const [scope, setScope] = useState<"queue" | "mine" | "all">(role === "AGENT" ? "mine" : "all");
  const [tasks, setTasks] = useState<Task[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      setTasks((await crm.tasks(scope)).items);
    } catch (failure) {
      setError(message(failure));
    }
  }, [scope]);

  useEffect(() => {
    load();
  }, [load]);

  async function act(action: () => Promise<unknown>) {
    let failed: string | null = null;
    try {
      await action();
    } catch (failure) {
      failed = message(failure); // 동시에 다른 사람이 가져가면 409로 알려 준다
    }
    await load(); // 목록을 새로 고친 뒤에 오류를 보여야 새로 고침이 오류를 지우지 않는다
    if (failed) setError(failed);
    else onChange();
  }

  return (
    <section className="space-y-3 rounded border p-4">
      <div className="flex items-center gap-2">
        <h2 className="font-medium">CS 팀 확인 작업</h2>
        {(role === "AGENT" ? ["mine", "queue"] : ["all", "queue"]).map((key) => (
          <button key={key} onClick={() => setScope(key as typeof scope)} className={`rounded border px-2 py-0.5 ${scope === key ? "bg-slate-900 text-white" : ""}`}>
            {key === "mine" ? "내 작업" : key === "queue" ? "대기열" : "전체"}
          </button>
        ))}
      </div>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {tasks === null ? <p className="text-slate-600">불러오는 중…</p> : tasks.length === 0 ? <p className="text-slate-600">작업이 없어요.</p> : (
        <table className="w-full text-left">
          <thead><tr className="text-slate-500"><th>종류</th><th>이유</th><th>기한</th><th>상태</th><th>고객</th><th /></tr></thead>
          <tbody>
            {tasks.map((task) => (
              <tr key={task.id} className="border-t">
                <td>{taskLabel[task.kind] ?? task.kind}</td>
                <td>{taskLabel[task.reasonCode] ?? task.reasonCode}</td>
                <td>{new Date(task.dueAt).toLocaleString("ko-KR", { timeZone: "Asia/Seoul" })}</td>
                <td>{taskLabel[task.status] ?? task.status}</td>
                <td>{task.customerId ?? "가림"}</td>
                <td className="space-x-1 text-right">
                  {canClaim && task.status === "OPEN" && <button className="rounded border px-2" onClick={() => act(() => crm.claim(task))}>가져가기</button>}
                  {task.status === "IN_PROGRESS" && (
                    <button className="rounded border px-2" onClick={() => {
                      const note = window.prompt("처리 메모");
                      if (note) act(() => crm.complete(task, "CONTACTED", note));
                    }}>끝내기</button>
                  )}
                  {canRequestCompensation && task.kind === "RECOVERY_CHECK" && task.status === "IN_PROGRESS" && (
                    <button className="rounded border px-2" onClick={() => {
                      const amount = Number(window.prompt("보상 금액(원, 쿠폰)") ?? "");
                      const reason = amount > 0 ? window.prompt("요청 사유") : null;
                      if (amount > 0 && reason) act(() => crm.requestCompensation(task, "COUPON", amount, reason));
                    }}>보상 요청</button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}

function CompensationPanel({ canDecide, canSetLimit, changes }: { canDecide: boolean; canSetLimit: boolean; changes: number }) {
  const [limit, setLimit] = useState<{ version: number; managerLimitKrw: number } | null>(null);
  const [items, setItems] = useState<Compensation[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const result = await crm.compensations();
      setItems(result.items);
      setLimit(result.limit);
    } catch (failure) {
      setError(message(failure));
    }
  }, []);

  useEffect(() => {
    load();
  }, [load, changes]);

  async function decide(item: Compensation, decision: "APPROVED" | "REJECTED") {
    const reason = window.prompt(decision === "APPROVED" ? "승인 사유" : "기각 사유");
    if (!reason) return;
    let failed: string | null = null;
    try {
      await crm.decideCompensation(item, decision, reason);
    } catch (failure) {
      failed = message(failure); // 본인 요청·한도 미설정·판 충돌은 서버가 거절한다
    }
    await load();
    if (failed) setError(failed);
  }

  return (
    <section className="space-y-3 rounded border p-4">
      <h2 className="font-medium">회복 보상 요청</h2>
      <p className="text-xs text-slate-500">팀장은 대표가 정한 위임 한도 안에서만 승인해요. 한도가 없거나 넘으면 실행하지 않고 대기해요. 실행은 FAKE예요.</p>
      {canSetLimit && (
        <button className="rounded border px-2 py-0.5" onClick={async () => {
          const amount = Number(window.prompt("팀장 위임 한도(원)") ?? "");
          const reason = Number.isFinite(amount) && amount >= 0 ? window.prompt("정한 이유") : null;
          if (!reason) return;
          try {
            await crm.setCompensationLimit(amount, reason, limit?.version ?? 0);
          } catch (failure) {
            await load();
            setError(message(failure)); // 다른 사람이 먼저 바꾸면 판 충돌로 알려 준다
            return;
          }
          await load();
        }}>위임 한도 정하기</button>
      )}
      <p>팀장 위임 한도: {limit ? `${limit.managerLimitKrw.toLocaleString("ko-KR")}원 (판 ${limit.version})` : "미설정"}</p>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {items === null ? <p className="text-slate-600">불러오는 중…</p> : items.length === 0 ? <p className="text-slate-600">요청이 없어요.</p> : (
        <table className="w-full text-left">
          <thead><tr className="text-slate-500"><th>종류</th><th>금액</th><th>사유</th><th>상태</th><th>고객</th><th /></tr></thead>
          <tbody>
            {items.map((item) => (
              <tr key={item.id} className="border-t">
                <td>{compensationLabel[item.kind] ?? item.kind}</td>
                <td>{item.amountKrw.toLocaleString("ko-KR")}원</td>
                <td>{item.reason}</td>
                <td>{compensationLabel[item.status] ?? item.status}</td>
                <td>{item.customerId}</td>
                <td className="space-x-1 text-right">
                  {canDecide && item.status === "REQUESTED" && (
                    <>
                      <button className="rounded border px-2" onClick={() => decide(item, "APPROVED")}>승인</button>
                      <button className="rounded border px-2" onClick={() => decide(item, "REJECTED")}>기각</button>
                    </>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}

function ConversationTypePanel() {
  const [conversationId, setConversationId] = useState("");
  const [view, setView] = useState<TypeSuggestion | null>(null);
  const [choice, setChoice] = useState("");
  const [error, setError] = useState<string | null>(null);

  async function lookup(event?: FormEvent) {
    event?.preventDefault();
    setError(null);
    try {
      const next = await crm.typeSuggestion(conversationId);
      setView(next);
      setChoice(next.suggestion?.suggestedType ?? next.lastDecision?.type ?? "");
    } catch (failure) {
      setView(null);
      setError(message(failure));
    }
  }

  async function confirm() {
    if (!view || !choice) return;
    const changed = view.suggestion && choice !== view.suggestion.suggestedType;
    const reason = changed ? window.prompt("제안과 다르게 고른 이유") ?? undefined : undefined;
    try {
      await crm.decideType(conversationId, { type: choice, sourceRevision: view.sourceRevision, predictionId: view.suggestion?.predictionId, reason });
    } catch (failure) {
      setError(message(failure)); // 새 고객 글이 오면 409로 다시 보게 한다
    }
    await lookup();
  }

  const name = (code: string) => view?.types.find((type) => type.code === code)?.name ?? code;
  return (
    <section className="space-y-3 rounded border p-4">
      <h2 className="font-medium">상담 유형 확인</h2>
      <p className="text-xs text-slate-500">모델 제안은 참고용이에요. 고른 유형은 처리 경로·권한·자동 발송을 바꾸지 않아요.</p>
      <form onSubmit={lookup} className="flex gap-2">
        <input value={conversationId} onChange={(event) => setConversationId(event.target.value)} placeholder="상담 번호" required
          className="w-40 rounded border px-2 py-1" />
        <button className="rounded border px-3 py-1">보기</button>
      </form>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {view && (
        <div className="space-y-2">
          <p>{view.suggestion
            ? `모델 제안: ${name(view.suggestion.suggestedType)}${view.suggestion.rejected ? " (확신 낮음, 직접 골라 주세요)" : ""}`
            : "지금 글에 대한 모델 제안이 없어요."}</p>
          {view.lastDecision && <p className="text-slate-600">마지막 확정: {name(view.lastDecision.type)} · {compensationLabel[view.lastDecision.decision] ?? view.lastDecision.decision}</p>}
          <div className="flex gap-2">
            <select value={choice} onChange={(event) => setChoice(event.target.value)} className="rounded border px-2 py-1">
              <option value="">유형 고르기</option>
              {view.types.map((type) => <option key={type.code} value={type.code}>{type.code} {type.name}</option>)}
            </select>
            <button className="rounded bg-slate-900 px-3 py-1 text-white" onClick={confirm} disabled={!choice}>확정</button>
          </div>
        </div>
      )}
    </section>
  );
}

function RunPanel({ recovery, flow, state }: { recovery: boolean; flow: boolean; state: boolean }) {
  const [result, setResult] = useState<RunResult | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function run(action: () => Promise<RunResult>) {
    setError(null);
    try {
      setResult(await action());
    } catch (failure) {
      setError(message(failure));
    }
  }

  return (
    <section className="space-y-2 rounded border p-4">
      <h2 className="font-medium">하루 실행</h2>
      <p className="text-xs text-slate-500">자동 예약은 꺼져 있어요. 같은 날 두 번 누르면 이미 끝난 실행을 보여 줘요. 재구매 흐름은 오늘 고객 상태 계산이 끝난 뒤에 돌아요.</p>
      <div className="flex gap-2">
        {state && <button className="rounded border px-3 py-1" onClick={() => run(crm.runStateCalculation)}>오늘 상태 계산</button>}
        {recovery && <button className="rounded border px-3 py-1" onClick={() => run(crm.runRecoveryEvaluation)}>회복 평가 실행</button>}
        {flow && <button className="rounded border px-3 py-1" onClick={() => run(crm.runFlowEvaluation)}>재구매 흐름 평가 실행</button>}
      </div>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {result && (
        <p>기준일 {result.basisDate} · {result.skipped ? "오늘 이미 끝남" : result.status} · 처리 {result.processedCount}명 · 시도 {result.attemptNo}번째
          {result.errorCode && ` · 오류 ${result.errorCode}`}</p>
      )}
    </section>
  );
}

function LineagePanel() {
  const [conversationId, setConversationId] = useState("");
  const [lineage, setLineage] = useState<Lineage | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function lookup(event: FormEvent) {
    event.preventDefault();
    setError(null);
    setLineage(null);
    try {
      setLineage(await crm.lineage("CONVERSATION", conversationId));
    } catch (failure) {
      setError(message(failure));
    }
  }

  const label = (code: string) => timelineLabel[code] ?? code;
  return (
    <section className="space-y-3 rounded border p-4">
      <h2 className="font-medium">개선 계보</h2>
      <p className="text-xs text-slate-500">흐름 메시지 뒤 문의에서 반복 문제·개선 과제·결과까지 따라가요. 결과는 전후 비교만이에요.</p>
      <form onSubmit={lookup} className="flex gap-2">
        <input value={conversationId} onChange={(event) => setConversationId(event.target.value)} placeholder="상담 번호" required
          className="w-40 rounded border px-2 py-1" />
        <button className="rounded border px-3 py-1">따라가기</button>
      </form>
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {lineage && (
        <ol className="list-inside list-decimal space-y-1">
          <li>문의 {lineage.inquiries.length}건{lineage.inquiries.map((item) => ` · ${item.conversationId ? `상담 ${item.conversationId}` : "상담 가림"} (${item.flowStep}차 메시지 뒤, ${label(item.basis)})`).join("")}</li>
          <li>반복 문제 {lineage.issues.map((issue) => `${issue.title}(${label(issue.status)})`).join(", ") || "없음"}</li>
          <li>개선 제안 {lineage.proposals.map((proposal) => label(proposal.status)).join(", ") || "없음"}</li>
          <li>과제 {lineage.actions.map((action) => label(action.status)).join(", ") || "없음"}</li>
          <li>결과 기록 {lineage.outcomes.length}건</li>
        </ol>
      )}
    </section>
  );
}

// 발행된 상태 결과만 보여 준다. 오늘 결과가 없으면 그 사실과 오늘 계산 상태를 먼저 알린다(조회 때 계산하지 않음).
function StateCard({ state }: { state: CustomerState }) {
  const { publication, versions, allowedFacts: facts } = state;
  const today = stateRunStatusLabel[publication.requestedRunStatus] ?? publication.requestedRunStatus;
  if (publication.status === "NOT_PUBLISHED") {
    return (
      <article className="space-y-2 rounded bg-slate-50 p-3">
        <h3 className="font-medium">아직 발행된 상태 결과가 없어요</h3>
        <p>{state.requestedBasisDate} 상태 계산: {today}</p>
      </article>
    );
  }
  return (
    <article className="space-y-2 rounded bg-slate-50 p-3">
      {publication.status === "PREVIOUS" && versions &&
        <p className="text-amber-800">요청한 {state.requestedBasisDate} 결과가 없어 그 이전 최신 결과를 보여 줘요: 기준일 {state.basisDate} ·
          실행 {versions.stateRunId}({versions.purpose === "CORRECTION" ? "정정" : "정기"}, revision {versions.revision}) ·
          {state.requestedBasisDate} 정기 상태 계산: {today}</p>}
      {publication.status === "NOT_IN_RUN"
        ? <h3 className="font-medium">{state.basisDate} 상태 계산 뒤에 생긴 고객이라 아직 상태가 없어요</h3>
        : <>
          <h3 className="font-medium">생애 단계: {state.stage ? stageLabel[state.stage] : "단계 계산 대상 아님"}</h3>
          {state.reasonCode && <p>{reasonLabel[state.reasonCode] ?? state.reasonCode}</p>}
          {facts && <ul className="list-inside list-disc text-slate-700">
            <li>유효 주문 {facts.orderCount}건, 마지막 구매 {facts.lastPurchaseDate ?? "없음"}
              {facts.daysSinceLastPurchase !== null && ` (${facts.daysSinceLastPurchase}일 경과)`}</li>
            <li>개인 주기 {facts.personalCycleDays ?? "-"}일{facts.personalCycleFromStore ? "(상점 주기 사용)" : ""},
              상점 주기 {facts.storeCycleDays}일({state.cycleSource === "DEFAULT" ? "표본 부족 기본값" : "실제 계산"}),
              이탈 경계 {facts.churnBoundaryDays}일</li>
            {facts.returnUntil && <li>복귀 기간 {facts.returnStartDate} ~ {facts.returnUntil}</li>}
            {(state.quarantinedFutureOrderCount ?? 0) > 0 && <li>미래 시각 주문 {state.quarantinedFutureOrderCount}건은 계산에서 뺐어요</li>}
          </ul>}
          {publication.evidenceStatus === "NOT_RETAINED"
            ? <p className="text-amber-800">이 결과의 근거는 보존되지 않았어요(근거 저장 전에 만든 결과). 지금 기록으로 다시 채우지 않아요.</p>
            : <p className="text-xs text-slate-500">근거 주문 {state.sourceOrders.map((o) => o.orderId).join(", ") || "없음"}</p>}
        </>}
      {versions && <p className="text-xs text-slate-500">
        기준일 {state.basisDate} · 기준 시각 {state.calculatedAt} · 실행 {versions.stateRunId}
        ({versions.purpose === "CORRECTION" ? `정정 ${versions.revision}판` : "정기"}) · 계산 {versions.calcVersion ?? "-"} · 설정 판 {versions.settingsVersion}
      </p>}
    </article>
  );
}
