"use client";

// 고객 상세(설계서 4부 2장): 발행된 생애 단계와 이유, 관계 위험, 하나로 합친 고객 기록(관계 줄 + 목록).
// 상태는 발행된 결과만 읽는다(조회 때 계산하지 않음). 결과가 없거나 이전 결과면 그 사실을 먼저 알린다.
import { HeartHandshake, Mail, MessageSquareText, Package, RotateCcw, type LucideIcon } from "lucide-react";
import Link from "next/link";
import { useParams } from "next/navigation";
import { useEffect, useMemo, useRef, useState } from "react";
import {
  cautionReasonLabel, compensationLabel, conditionLabel, crm, type CustomerRisk, type CustomerState, reasonLabel, stageLabel, stateRunStatusLabel, taskLabel, type Timeline,
  type TimelineItem, timelineLabel,
} from "@/lib/crm-api";
import type { CustomerProfile } from "@/lib/contracts";
import { formatDate, formatDateTime } from "@/lib/shell";
import { useSession } from "@/lib/session";
import { Empty, Forbidden, InlineProblem, Loading, Problem, Waiting } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";
import { CautionCard } from "@/lib/caution";

type Kind = "order" | "back" | "cs" | "message" | "care";
type Event = { id: string; at: Date; kind: Kind; title: string; meta: string; hot: boolean };

const icon: Record<Kind, LucideIcon> = { order: Package, back: RotateCcw, cs: MessageSquareText, message: Mail, care: HeartHandshake };
const lane: Record<Kind, number> = { order: 34, back: 82, cs: 128, message: 174, care: 220 };
const day = 86_400_000;
const fmt = (d: Date, options: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", ...options }).format(d);

function toEvent(item: TimelineItem, index: number): Event {
  const kind: Kind = item.type === "ORDER_PLACED" ? "order"
    : item.type === "ORDER_CANCELED" || item.type.startsWith("RETURN_") ? "back"
      : item.type === "MESSAGE_SENT" || item.type === "CONVERSATION_LINKED_TO_MESSAGE" ? "message"
        : item.type.startsWith("RECOVERY_") || item.type.startsWith("COMPENSATION_") ? "care" : "cs";
  const meta = [
    item.orderId && `주문 ${item.orderId}`, item.conversationId && `상담 ${item.conversationId}`,
    item.messagePurpose && `${timelineLabel[item.messagePurpose] ?? "메시지"}${item.messageStep ? ` ${item.messageStep}차` : ""}`,
    item.status && !item.type.startsWith("CAUTION_") && (timelineLabel[item.status] ?? taskLabel[item.status] ?? "상태 변경"), item.score !== undefined && `${item.score}점`,
    item.validOrder === false && "유효 주문 아님", item.detail && (taskLabel[item.detail] ?? compensationLabel[item.detail] ?? cautionReasonLabel[item.detail] ?? null),
    item.amountKrw !== undefined && `${item.amountKrw.toLocaleString("ko-KR")}원`, item.basisRevision && item.type !== "RECOVERY_ENTERED" && `근거 ${item.basisRevision}판`,
    item.outcome && (timelineLabel[item.outcome] ?? "결과 확인"),
  ].filter(Boolean).join(" · ");
  return {
    id: `${item.type}-${item.occurredAt}-${index}`, at: new Date(item.occurredAt), kind, title: timelineLabel[item.type] ?? "기록", meta,
    hot: (item.score !== undefined && item.score <= 2) || item.type === "ORDER_CANCELED" || item.status === "NOT_RESOLVED",
  };
}

export default function CustomerDetailPage() {
  const { id } = useParams<{ id: string }>();
  const { can } = useSession();
  const [basis, setBasis] = useState("");
  const state = useLoad(can("CUSTOMER_STATE_READ") ? () => crm.state(id, basis || undefined) : null, [id, basis]);
  const risk = useLoad(can("CUSTOMER_RISK_READ") ? () => crm.risk(id) : null, [id]);
  const profile = useLoad(can("CUSTOMER_PROFILE_READ") ? () => crm.profile(id) : null, [id]);

  if (!can("CUSTOMER_STATE_READ")) return <div className="page"><Forbidden /></div>;
  if (state.loading && !state.data) return <div className="page"><Loading lines={4} /></div>;
  if (state.error && !state.data) return <div className="page"><Problem error={state.error} retry={state.reload} /></div>;
  const view = state.data;
  if (!view) return null;
  const facts = view.allowedFacts;

  return (
    <div className="page">
      <header className="page-head rise" style={{ alignItems: "center" }}>
        <span className="avatar" aria-hidden="true">{(profile.data?.customer.maskedName ?? id).slice(0, 1)}</span>
        <div>
          <div className="crumb"><Link href="/customers" style={{ color: "inherit" }}>고객</Link> / 고객 상세</div>
          <h1>{profile.data?.customer.maskedName ?? `고객 ${id}`}</h1>
          <p>{[`고객 ${id}`, profile.data?.customer.maskedPhone, profile.data?.customer.maskedEmail].filter(Boolean).join(" · ")}
            {profile.data?.syntheticData && <span className="pill dev" style={{ marginLeft: 8 }}>합성 데이터</span>}</p>
          <p>생애 단계 기준일 {view.basisDate ?? "없음"}{view.versions?.purpose === "CORRECTION" && <span className="pill butter" style={{ marginLeft: 8 }}>정정 결과</span>}</p>
        </div>
        <div className="acts">
          <label className="field">기준일<input type="date" value={basis} max={new Date().toISOString().slice(0, 10)} onChange={(event) => setBasis(event.target.value)} /></label>
        </div>
      </header>

      <div className="facts rise">
        <div className="fact ok"><div className="k">생애 단계</div><div className="v">{view.stage ? stageLabel[view.stage] ?? "확인 필요" : "결과 없음"}</div></div>
        <div className="fact order"><div className="k">유효 주문</div><div className="v num">{facts ? `${facts.orderCount}회` : "-"}</div></div>
        <div className="fact cs"><div className="k">마지막 구매</div><div className="v num">{facts?.lastPurchaseDate ?? "없음"}{facts?.daysSinceLastPurchase != null && <small>{facts.daysSinceLastPurchase}일 전</small>}</div></div>
        <div className="fact risk"><div className="k">관계 위험</div><div className="v num">{!can("CUSTOMER_RISK_READ") ? "볼 수 없음" : risk.data ? `${risk.data.score}점` : risk.error ? "불러오지 못함" : "…"}{risk.data && <small>기준 {risk.data.threshold}점</small>}</div></div>
      </div>

      <TimelineSection customerId={id} />

      <div className="grid-2">
        <StateCard state={view} />
        <aside className="stack">
          {can("CAUTION_READ") && <CautionCard customerId={id} />}
          {can("CUSTOMER_RISK_READ") && <RiskCard customerId={id} risk={risk.data} error={risk.error} retry={risk.reload} />}
          {profile.data?.value !== undefined && <ValueCard value={profile.data.value} />}
          {can("FLOW_EVALUATE") && <FlowEvaluateCard customerId={id} />}
        </aside>
      </div>
    </div>
  );
}

function StateCard({ state }: { state: CustomerState }) {
  const { publication, versions, allowedFacts: facts } = state;
  const today = stateRunStatusLabel[publication.requestedRunStatus] ?? "확인 필요";
  if (publication.status === "NOT_PUBLISHED") {
    return <section className="card rise"><Waiting title="아직 발행된 상태 결과가 없어요">{state.requestedBasisDate} 상태 계산: {today}. 조회할 때 새로 계산하지 않아요.</Waiting></section>;
  }
  return (
    <section className="card tint-mint rise">
      <div className="card-head"><h2>생애 단계와 이유</h2><span className="sub">발행된 결과만 보여요</span></div>
      {publication.status === "PREVIOUS" && versions && (
        <p className="notice">요청한 {state.requestedBasisDate} 결과가 없어 이전 최신 결과(기준일 {state.basisDate}, {versions.purpose === "CORRECTION" ? `정정 ${versions.revision}판` : "정기"})를 보여 줘요. {state.requestedBasisDate} 정기 계산: {today}</p>
      )}
      {publication.status === "NOT_IN_RUN" ? <Waiting title={`${state.basisDate} 상태 계산 뒤에 생긴 고객이라 아직 상태가 없어요`} /> : (
        <>
          <div className="big">{state.stage ? stageLabel[state.stage] : "단계 계산 대상 아님"}</div>
          {state.reasonCode && <p className="note">{reasonLabel[state.reasonCode] ?? "이유 확인 필요"}</p>}
          {facts && (
            <ul className="rule-list">
              <li><span className="pill kraft">주문</span>유효 주문 {facts.orderCount}건, 마지막 구매 {facts.lastPurchaseDate ?? "없음"}</li>
              <li><span className="pill lav">주기</span>개인 주기 {facts.personalCycleDays ?? "-"}일{facts.personalCycleFromStore ? "(상점 주기 사용)" : ""} · 상점 주기 {facts.storeCycleDays}일({state.cycleSource === "DEFAULT" ? "표본 부족 기본값" : "실제 계산"}) · 이탈 경계 {facts.churnBoundaryDays}일</li>
              {facts.returnUntil && <li><span className="pill mint">복귀</span>{facts.returnStartDate} ~ {facts.returnUntil}</li>}
              {(state.quarantinedFutureOrderCount ?? 0) > 0 && <li><span className="pill rose">제외</span>미래 시각 주문 {state.quarantinedFutureOrderCount}건은 계산에서 뺐어요</li>}
            </ul>
          )}
          {publication.evidenceStatus === "NOT_RETAINED"
            ? <p className="notice">이 결과의 근거는 보존되지 않았어요(근거 저장 전에 만든 결과). 지금 기록으로 다시 채우지 않아요.</p>
            : <p className="note muted">근거 주문 {state.sourceOrders.map((order) => `${order.orderId}${order.estimated ? "(날짜 추정)" : ""}`).join(", ") || "없음"}</p>}
        </>
      )}
      {versions && (
        <p className="note muted">기준 시각 {state.calculatedAt ? formatDateTime(state.calculatedAt) : "-"} · 실행 {versions.stateRunId} · 계산 {versions.calcVersion ?? "-"} · 설정 판 {versions.settingsVersion}</p>
      )}
    </section>
  );
}

function RiskCard({ customerId, risk, error, retry }: { customerId: string; risk: CustomerRisk | null; error: unknown; retry: () => Promise<void> | void }) {
  const { can } = useSession();
  const [cancelling, setCancelling] = useState<string | null>(null);
  const [reason, setReason] = useState("");
  const cancel = useAction();
  return (
    <section className="card tint-rose rise">
      <div className="k">관계 위험</div>
      {error ? <Problem error={error} retry={retry} /> : !risk ? <Loading lines={2} /> : (
        <>
          <div className="big num">{risk.score}점<small>기준 {risk.threshold}점{risk.episodeStart ? ` · ${risk.episodeStart}부터` : ""}</small></div>
          {(risk.evidence ?? risk.conditions.map((condition) => ({ condition, conversationId: "", experiencedAt: "" }))).length === 0
            ? <p className="note">지금 걸린 조건이 없어요.</p>
            : (
              <ul className="rule-list">
                {(risk.evidence ?? risk.conditions.map((condition) => ({ condition, conversationId: "", experiencedAt: "", sourceRef: "" }))).map((item, index) => (
                  <li key={index}><span className="pill rose">{conditionLabel[item.condition] ?? "조건"}</span>{item.conversationId && `상담 ${item.conversationId}`}{item.experiencedAt && ` · ${formatDate(item.experiencedAt)}`}
                    {can("RISK_EVIDENCE_CANCEL") && item.sourceRef && cancelling !== item.sourceRef &&
                      <button className="btn small" style={{ marginLeft: 6 }} onClick={() => { setCancelling(item.sourceRef); setReason(""); }}>오류로 취소</button>}
                    {cancelling === item.sourceRef && (
                      <span className="inline-panel" style={{ display: "flex", marginTop: 6 }}>
                        <label className="field grow">취소 사유(입력 오류일 때만)<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>
                        <button className="btn small" disabled={cancel.busy || !reason.trim()} onClick={() => void cancel.run(async () => {
                          await crm.cancelRiskEvidence(customerId, item.condition, item.sourceRef, reason.trim());
                          setCancelling(null);
                          await retry();
                        })}>근거 취소</button>
                        <button className="btn small" onClick={() => setCancelling(null)}>그만두기</button>
                      </span>
                    )}
                  </li>
                ))}
              </ul>
            )}
          {risk.severeReview && risk.severeReview.length > 0 && <p className="notice">즉시 검토가 필요한 의견이 있어요</p>}
          <InlineProblem error={cancel.error} />
          <p className="note muted">원천 상태: {Object.entries(risk.coverage).map(([key, value]) => `${conditionLabel[key] ?? "조건"} ${value === "DERIVED" ? "연결됨" : "기록된 것만"}`).join(" · ")}</p>
        </>
      )}
    </section>
  );
}

/** 고객 가치: 서버가 허용 역할(대표·운영 관리자·마케팅 담당자)에게만 싣는다. 화면은 받은 대로 보이고 권리 판단에 쓰지 않는다. */
function ValueCard({ value }: { value: CustomerProfile["value"] }) {
  const snapshot = value?.latestSnapshot;
  return (
    <section className="card tint-butter rise">
      <div className="k">고객 가치</div>
      {!snapshot ? <p className="note">아직 계산한 가치 결과가 없어요.</p> : (
        <>
          <div className="value-grid">
            <div className="fact value"><div className="k">누적 매출</div><div className="v num">{snapshot.revenue.toLocaleString("ko-KR")}원</div></div>
            <div className="fact value"><div className="k">공헌이익(12개월)</div><div className="v num">{snapshot.contribution12m.toLocaleString("ko-KR")}원</div></div>
            <div className="fact value"><div className="k">완료 주문</div><div className="v num">{snapshot.completedOrders}회</div></div>
          </div>
          <p className="note muted">기준 {formatDate(snapshot.asOf)}{value?.vipCriteriaMet ? " · VIP 기준 충족" : ""}. 보상·환불 권리 판단에는 쓰지 않아요.</p>
        </>
      )}
    </section>
  );
}

function FlowEvaluateCard({ customerId }: { customerId: string }) {
  const action = useAction();
  const [result, setResult] = useState<string | null>(null);
  return (
    <section className="card tint-mint rise">
      <div className="k">재구매 흐름 평가</div>
      <p className="note">오늘 상태 계산이 끝난 뒤에만 평가해요. 실제 메시지는 보내지 않아요(FAKE).</p>
      <button className="btn small" style={{ marginTop: 8 }} disabled={action.busy} onClick={() => void action.run(async () => {
        const evaluation = await crm.evaluateFlow(customerId);
        setResult(evaluation.enrolledIds.length ? `흐름에 ${evaluation.enrolledIds.length}건 들어갔어요` : "이번에는 흐름에 들어가지 않았어요");
      })}>{action.busy ? "평가 중" : "이 고객 평가"}</button>
      {result && <p className="note" role="status">{result}</p>}
      <InlineProblem error={action.error} />
    </section>
  );
}

function TimelineSection({ customerId }: { customerId: string }) {
  const [pages, setPages] = useState<Timeline[]>([]);
  const first = useLoad(async () => {
    const page = await crm.timeline(customerId);
    setPages([page]);
    return page;
  }, [customerId]);
  const more = useAction();
  const events = useMemo(() => pages.flatMap((page) => page.items).map(toEvent), [pages]);
  const [picked, setPicked] = useState<string>();
  const next = pages[pages.length - 1]?.nextCursor;

  if (first.loading && !first.data) return <section className="card thread rise"><Loading lines={3} /></section>;
  if (first.error) return <section className="card thread rise"><Problem error={first.error} retry={first.reload} /></section>;
  if (!events.length) return <section className="card thread rise"><Empty title="이 고객의 기록이 아직 없어요" mascot={false} /></section>;
  return (
    <>
      <RelationThread events={events} picked={picked} onPick={setPicked} />
      <Log events={events} picked={picked} />
      {next && (
        <div style={{ margin: "-8px 0 20px" }}>
          <button className="btn small" disabled={more.busy} onClick={() => void more.run(async () => {
            const page = await crm.timeline(customerId, next);
            setPages((current) => [...current, page]);
          })}>{more.busy ? "불러오는 중" : "이전 기록 더 보기"}</button>
          <InlineProblem error={more.error} />
        </div>
      )}
    </>
  );
}

function RelationThread({ events, onPick, picked }: { events: Event[]; onPick: (id: string) => void; picked?: string }) {
  const [hover, setHover] = useState<Event | null>(null);
  const now = useMemo(() => new Date(), []);
  const first = Math.min(...events.map((event) => +event.at));
  const start = new Date(first - 20 * day);
  const end = new Date(+now + 25 * day);
  const span = +end - +start;
  const x = (d: Date) => `${(((+d - +start) / span) * 100).toFixed(2)}%`;
  const ticks: Date[] = [];
  const tick = new Date(start.getFullYear(), start.getMonth() + 1, 1);
  const step = span / day > 400 ? 3 : 1;
  while (+tick < +end) { ticks.push(new Date(tick)); tick.setMonth(tick.getMonth() + step); }
  return (
    <section className="card thread rise" aria-label="관계 줄">
      <div className="card-head">
        <h2>관계 줄</h2><span className="sub">주문·반품·상담·메시지를 한 줄로</span>
        <div className="legend" aria-hidden="true">
          <span><i style={{ background: "var(--kraft)" }} />주문</span><span><i style={{ background: "#E06A2B", borderRadius: 3 }} />반품·취소</span>
          <span><i style={{ background: "#fff", boxShadow: "0 0 0 2px var(--sky)", borderRadius: 3 }} />상담</span><span><i style={{ background: "var(--mint)" }} />메시지</span><span><i style={{ background: "var(--red)" }} />회복</span>
        </div>
      </div>
      <div className="track" style={{ height: 242 }}>
        <span className="lane-label" style={{ top: lane.order }}>주문</span>
        <span className="lane-label" style={{ top: lane.back }}>반품·취소</span>
        <span className="lane-label" style={{ top: lane.cs }}>상담</span>
        <span className="lane-label" style={{ top: lane.message }}>메시지</span>
        <span className="lane-label" style={{ top: lane.care }}>회복</span>
        {Object.values(lane).map((top) => <div key={top} className="lane" style={{ top }} />)}
        <div className="today-line" style={{ left: x(now) }}><span>오늘</span></div>
        {[...events].reverse().map((event, i) => (
          <button key={event.id} type="button"
            className={`mk ${event.kind === "order" ? "order" : event.kind === "cs" ? (event.hot ? "cs-bad" : "cs") : event.kind === "message" ? "msg" : event.kind === "care" ? "care" : "cancel"}`}
            style={{ left: x(event.at), top: lane[event.kind], animationDelay: `${0.3 + Math.min(i, 30) * 0.03}s`, outline: picked === event.id ? "3px solid #B9A8F5" : undefined }}
            aria-label={`${fmt(event.at, { year: "numeric", month: "long", day: "numeric" })} ${event.title}`}
            onMouseEnter={() => setHover(event)} onMouseLeave={() => setHover(null)} onFocus={() => setHover(event)} onBlur={() => setHover(null)}
            onClick={() => onPick(event.id)} />
        ))}
        {hover && <div className="tip" style={{ left: x(hover.at), top: lane[hover.kind] }}>{fmt(hover.at, { year: "2-digit", month: "short", day: "numeric" })} {hover.title}</div>}
      </div>
      <div className="axis">{ticks.map((t, i) => <span key={+t} style={{ left: x(t) }}>{t.getMonth() === 0 || i === 0 ? `${String(t.getFullYear()).slice(2)}년 ` : ""}{t.getMonth() + 1}월</span>)}</div>
    </section>
  );
}

function Log({ events, picked }: { events: Event[]; picked?: string }) {
  const [tab, setTab] = useState<"all" | Kind>("all");
  const refs = useRef<Record<string, HTMLDivElement | null>>({});
  useEffect(() => {
    if (!picked) return;
    setTab("all");
    const timer = setTimeout(() => refs.current[picked]?.scrollIntoView({ behavior: "smooth", block: "center" }), 30);
    return () => clearTimeout(timer);
  }, [picked]);
  const shown = events.filter((event) => tab === "all" || event.kind === tab);
  let lastMonth = "";
  return (
    <section className="card log rise" aria-label="고객 기록" style={{ marginBottom: 20 }}>
      <div className="tabs" role="tablist">
        {([["all", "전체"], ["order", "주문"], ["cs", "상담"], ["back", "반품·취소"], ["message", "메시지"], ["care", "회복"]] as const).map(([key, label]) => (
          <button key={key} role="tab" aria-selected={tab === key} onClick={() => setTab(key)}>{label}</button>
        ))}
      </div>
      {!shown.length && <div style={{ padding: "12px 0" }}><Empty title="이 종류의 기록이 없어요" mascot={false} /></div>}
      {shown.map((event) => {
        const month = fmt(event.at, { year: "numeric", month: "long" });
        const head = month !== lastMonth ? <div className="month">{month}</div> : null;
        lastMonth = month;
        const Icon = icon[event.kind];
        return (
          <div key={event.id}>{head}
            <div ref={(el) => { refs.current[event.id] = el; }} className={`ev ${event.hot ? "hot" : ""}`} style={picked === event.id ? { background: "var(--clay-soft)", borderRadius: 10 } : undefined}>
              <span className="d num">{fmt(event.at, { day: "numeric" })}</span>
              <span className={`i ${event.kind === "cs" ? (event.hot ? "bad" : "cs") : event.kind === "order" ? "order" : event.kind === "message" ? "msg" : event.kind === "care" ? "care" : "cancel"}`}><Icon aria-hidden="true" /></span>
              <div><div className="t">{event.title}</div><div className="m">{event.meta || " "}</div></div>
              <span />
            </div>
          </div>
        );
      })}
    </section>
  );
}

