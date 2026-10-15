"use client";

import { AlertTriangle, RefreshCw, Search, ShieldAlert, UserRound } from "lucide-react";
import { FormEvent, useCallback, useEffect, useState } from "react";
import { api, getConsoleActor, setConsoleActor } from "@/lib/api";
import type {
  CustomerProfile, CustomerSearchItem, IngestionRun, LastRun, MemberView, ReviewGroup, SafetyFlag, SummaryView,
} from "@/lib/contracts";
import { memberLabel, segmentLabel, sourceTypeLabel } from "@/lib/contracts";

// MVP 2~3 단계 1·2 콘솔 화면 (출력물 설계 S1·S2·S3 앞 단계, CONTRACTS 10.8). 권한은 Java가 검사하고 화면은 결과만 보인다.
type Tab = "customers" | "reviews" | "safety" | "ingestions";

const evidenceLabel: Record<string, string> = {
  VERIFIED_ID: "검증 ID", EMAIL_ONLY: "이메일만", PHONE_ONLY: "전화만", EMAIL_AND_PHONE: "이메일·전화 둘 다", MANUAL: "사람 결정",
};
const conflictLabel: Record<string, string> = {
  a: "(a) 한 식별자가 여러 고객을 가리킴", b: "(b) 이메일과 전화가 다른 고객을 가리킴", c: "(c) 같은 원천에 회원이 둘",
  d: "(d) 이메일은 같고 전화가 다름", e: "(e) 전화는 같고 이메일이 다름",
};
const summaryFields: Array<[keyof NonNullable<SummaryView["summary"]>, string]> = [
  ["situation", "상황"], ["needs", "니즈"], ["problems", "문제"], ["actions", "대처"], ["outcomes", "결과"],
];

function when(value?: string | null) {
  if (!value) return "";
  return new Intl.DateTimeFormat("ko-KR", { dateStyle: "medium", timeStyle: "short", timeZone: "Asia/Seoul" }).format(new Date(value));
}

function RunState({ lastRun }: { lastRun: LastRun }) {
  if (!lastRun) return null;
  return lastRun.status === "FAILED"
    ? <p className="muted">마지막 시도 실패({lastRun.failureReason}) · {when(lastRun.finishedAt)}</p>
    : <p className="muted">마지막 실행 {when(lastRun.finishedAt)}</p>;
}

export function SummaryCard({ customerId, onError }: { customerId: number; onError: (e: string) => void }) {
  const [view, setView] = useState<SummaryView | null>(null);
  const [busy, setBusy] = useState(false);
  const load = useCallback(async () => { try { setView(await api.summary(customerId)); } catch (e) { onError((e as Error).message); setView(null); } }, [customerId, onError]);
  useEffect(() => { void load(); }, [load]);
  async function make() {
    setBusy(true);
    try { await api.makeSummary(customerId, new Date().toISOString()); await load(); } catch (e) { onError((e as Error).message); } finally { setBusy(false); }
  }
  if (!view) return null;
  return <section className="context-section"><h2>고객 누적 요약</h2>
    <p className="muted">참고용. 고객에게 보내지 않고 처리 경로·승인에 쓰지 않음</p>
    <RunState lastRun={view.lastRun} />
    {view.result.state === "NONE" ? <p>요약 없음</p> : <>
      <p className="muted">기준 {when(view.result.asOf)}{view.result.state === "EMPTY" ? " · 결과 없음(요약할 종료 상담·의견이 없음)" : ""}</p>
      {view.inputChanged && <p className="refund-due overdue">새 상담·의견이 생겼습니다 · 다시 만들기</p>}
      {view.summary && summaryFields.map(([field, label]) => view.summary![field].length > 0 && <div key={field}>
        <strong>{label}</strong>
        <ul>{view.summary![field].map((line, i) => <li key={i}>{line.text} <span className="muted">[{line.citations.join(", ")}]</span></li>)}</ul>
      </div>)}
    </>}
    <button disabled={busy} onClick={make}>{view.result.state === "NONE" ? "만들기" : "다시 만들기"}</button>
  </section>;
}

function Customer360({ id, onError }: { id: number; onError: (e: string) => void }) {
  const [profile, setProfile] = useState<CustomerProfile | null>(null);
  useEffect(() => { void (async () => { try { setProfile(await api.profile(id)); } catch (e) { onError((e as Error).message); setProfile(null); } })(); }, [id, onError]);
  if (!profile) return <div className="empty-small">Customer 360을 볼 수 없습니다.</div>;
  const own = profile.cases.filter(c => c.origin === "RELAYOPS");
  const imported = profile.cases.filter(c => c.origin === "IMPORTED");
  return <div className="intel-360">
    {profile.syntheticData && <p className="refund-due overdue">모의 결과 · 합성 데이터 조직</p>}
    <header className="panel-title"><div><span>Customer 360 · 고객 #{profile.customer.id}{profile.redirectedFrom ? ` (별칭 #${profile.redirectedFrom}에서 이동)` : ""}</span>
      <strong>{profile.customer.maskedName ?? "이름 없음"}</strong></div></header>
    <p className="muted intel-contact">{profile.customer.maskedEmail ?? "이메일 없음"} · {profile.customer.maskedPhone ?? "전화 없음"} · 가린 값</p>
    <section className="context-section"><h2>원천 레코드와 연결 근거</h2>
      <ul>{profile.sourceRecords.map(r => <li key={r.recordId}>{r.sourceSystem} {r.sourceCustomerId} · {r.recordKind} · {r.linkStatus === "REVIEW_REQUIRED" ? "검토 대기" : `${r.linkRule}${r.linkEvidence ? ` · ${evidenceLabel[r.linkEvidence] ?? r.linkEvidence}` : ""}`}</li>)}</ul>
      {!profile.sourceRecords.length && <p className="muted">원천 레코드 없음(RelayOps에서 직접 만든 고객)</p>}
    </section>
    <section className="context-section"><h2>주문</h2>
      <ul>{profile.orders.map(o => <li key={o.orderId}>{when(o.orderedAt)} · {o.status} · {o.items.map(i => `${i.productName}×${i.quantity}`).join(", ")}{o.return ? ` · 반품 ${o.return.reasonCode ?? ""}` : ""}</li>)}</ul>
      {!profile.orders.length && <p className="muted">주문 없음</p>}
    </section>
    <section className="context-section"><h2>RelayOps에서 처리한 상담</h2>
      <ul>{own.map(c => <li key={`r${c.caseId}`}>Case #{c.caseId} · {c.csType ?? "유형 없음"} · {c.resolution ?? "진행 중"}</li>)}</ul>
      {!own.length && <p className="muted">없음</p>}
      <h2>수집 원천(과거 시각)</h2>
      <ul>{imported.map(c => <li key={`i${c.sourceId}`}>원천 #{c.sourceId} · {when(c.closedAt)} · {c.csType ?? ""}</li>)}</ul>
      {!imported.length && <p className="muted">없음</p>}
    </section>
    <section className="context-section"><h2>고객 의견 원천</h2>
      <p>{profile.vocSources.count}건 {Object.entries(profile.vocSources.byType).map(([k, v]) => `${sourceTypeLabel[k] ?? k} ${v}`).join(" · ")}</p>
    </section>
    {profile.value && <section className="context-section"><h2>고객 가치</h2>
      {profile.value.latestSnapshot
        ? <p>기준 {when(profile.value.latestSnapshot.asOf)} · 공헌이익 {profile.value.latestSnapshot.contribution.toLocaleString("ko-KR")}원(12개월 {profile.value.latestSnapshot.contribution12m.toLocaleString("ko-KR")}원) · 완료 주문 {profile.value.latestSnapshot.completedOrders}건 · RFM {profile.value.latestSnapshot.rfm.map(v => v ?? "-").join("-")} · 세그먼트 {profile.value.segments.map(s => segmentLabel[s] ?? s).join(", ") || "-"}</p>
        : <p className="muted">고객 가치를 계산하지 않았습니다(반복 문제 → 고객 가치 탭에서 실행)</p>}
      <p className="muted">VIP 기준 {profile.value.vipCriteriaMet ? "충족" : "미충족"} · 상담사에게는 보이지 않음 · 처리 경로·승인에 쓰지 않음</p>
    </section>}
    <SummaryCard customerId={profile.customer.id} onError={onError} />
  </div>;
}

function CustomersTab({ onError }: { onError: (e: string) => void }) {
  const [q, setQ] = useState("");
  const [items, setItems] = useState<CustomerSearchItem[]>([]);
  const [selected, setSelected] = useState<number>();
  async function search(event: FormEvent) {
    event.preventDefault();
    try { const page = await api.customers(q); setItems(page.items); setSelected(page.items[0]?.customerId); } catch (e) { onError((e as Error).message); }
  }
  return <div className="voc-grid">
    <aside className="voc-list">
      <form onSubmit={search} className="search-box"><Search size={16} /><input aria-label="고객 검색" value={q} onChange={e => setQ(e.target.value)} placeholder="정확히 일치하는 가린 이름(김*수) 또는 원천 고객 ID" /></form>
      <div className="case-list">{items.map(item => <button key={item.customerId} className={`case-row ${selected === item.customerId ? "selected" : ""}`} onClick={() => setSelected(item.customerId)}>
        <span className="case-top"><strong>{item.maskedName}</strong><time>{when(item.lastOrderedAt)}</time></span>
        <span className="case-subject">{item.sourceRefs.map(r => `${r.sourceSystem}:${r.sourceCustomerId}`).join(" · ") || "원천 레코드 없음"}</span>
      </button>)}
        {!items.length && <div className="empty-small">가린 이름(예: 설*아) 또는 원천 고객 ID(예: m-P004)를 정확히 넣고 엔터. 개인정보 보호를 위해 전체 목록은 보여주지 않습니다.</div>}</div>
    </aside>
    <main className="voc-source">{selected ? <Customer360 key={selected} id={selected} onError={onError} /> : <div className="empty"><UserRound /><strong>고객을 고르세요</strong></div>}</main>
  </div>;
}

function ReviewsTab({ onError }: { onError: (e: string) => void }) {
  const [groups, setGroups] = useState<ReviewGroup[]>([]);
  const [inputCount, setInputCount] = useState(0);
  const [choice, setChoice] = useState<Record<number, string>>({});
  const [reason, setReason] = useState<Record<number, string>>({});
  const load = useCallback(async () => { try { const page = await api.identityReviews("PENDING"); setGroups(page.items); setInputCount(page.inputCount); } catch (e) { onError((e as Error).message); setGroups([]); } }, [onError]);
  useEffect(() => { void load(); }, [load]);
  async function decide(recordId: number, decision: "SAME_CUSTOMER" | "SEPARATE") {
    try {
      await api.decideIdentity(recordId, decision, decision === "SAME_CUSTOMER" ? Number(choice[recordId]) : undefined, reason[recordId] ?? "");
    } catch (e) { onError((e as Error).message); }
    await load();
  }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>식별 충돌 검토</span><strong>검토 대기 {inputCount}건</strong></div><button onClick={load} title="새로고침"><RefreshCw size={18} /></button></header>
    <p className="refund-due overdue"><AlertTriangle size={14} /> 같은 고객으로 정하면 되돌릴 수 없습니다. 주문·상담 기록은 옮기지 않고 별칭만 추가합니다.</p>
    {!groups.length && <div className="empty-small">검토할 충돌 없음</div>}
    {groups.map(group => <section key={group.reviewGroupId} className="context-section"><h2>검토 묶음 #{group.reviewGroupId} · {when(group.createdAt)}</h2>
      {group.records.map(r => <div key={r.recordId} className="assist-transaction">
        <strong>{r.sourceSystem} {r.sourceCustomerId} · {r.recordKind}</strong>
        <span>{r.maskedName ?? "-"} · {r.maskedEmail ?? "-"} · {r.maskedPhone ?? "-"}</span>
        <ul>{r.conflictReasons.map(c => <li key={c}>{conflictLabel[c] ?? c}</li>)}</ul>
        <label>같은 고객 후보<select aria-label={`후보 ${r.recordId}`} value={choice[r.recordId] ?? ""} onChange={e => setChoice({ ...choice, [r.recordId]: e.target.value })}>
          <option value="">선택</option>{r.candidateCustomerIds.map(id => <option key={id} value={id}>고객 #{id}</option>)}</select></label>
        <label>사유<input aria-label={`사유 ${r.recordId}`} value={reason[r.recordId] ?? ""} onChange={e => setReason({ ...reason, [r.recordId]: e.target.value })} /></label>
        <div><button disabled={!choice[r.recordId] || !reason[r.recordId]?.trim()} onClick={() => decide(r.recordId, "SAME_CUSTOMER")}>같은 고객</button>
          <button disabled={!reason[r.recordId]?.trim()} onClick={() => decide(r.recordId, "SEPARATE")}>별개 고객</button></div>
      </div>)}
    </section>)}
  </div>;
}

function SafetyTab({ onError }: { onError: (e: string) => void }) {
  const [flags, setFlags] = useState<SafetyFlag[]>([]);
  const [total, setTotal] = useState(0);
  const [reason, setReason] = useState<Record<number, string>>({});
  const load = useCallback(async () => { try { const page = await api.safetyFlags(); setFlags(page.items); setTotal(page.total); } catch (e) { onError((e as Error).message); setFlags([]); setTotal(0); } }, [onError]);
  useEffect(() => { void load(); }, [load]);
  async function decide(id: number, decision: "ADDED_OBSERVATION" | "NOT_A_SAFETY_ISSUE") {
    try { await api.decideSafety(id, decision, reason[id] ?? ""); } catch (e) { onError((e as Error).message); }
    await load();
  }
  return <div className="intel-pane">
    <header className="panel-title"><div><span>안전 표현 검토</span><strong>{total}건</strong></div><button onClick={load} title="새로고침"><RefreshCw size={18} /></button></header>
    <p className="muted">원문에 위험 표현이 있는데 의견 조각이 덮지 않은 곳. 의견을 추가했으면 &quot;의견 추가함&quot;, 안전 문제가 아니면 &quot;안전 문제 아님&quot;</p>
    {!flags.length && <div className="empty-small">검토할 안전 표현 없음</div>}
    {flags.map(f => <section key={f.id} className="context-section warning"><h2><ShieldAlert size={14} /> {f.expression} · 원천 #{f.sourceId} ({sourceTypeLabel[f.sourceType] ?? f.sourceType})</h2>
      <blockquote>{f.context}</blockquote>
      <label>사유<input aria-label={`안전 사유 ${f.id}`} value={reason[f.id] ?? ""} onChange={e => setReason({ ...reason, [f.id]: e.target.value })} /></label>
      <div><button disabled={!reason[f.id]?.trim()} onClick={() => decide(f.id, "ADDED_OBSERVATION")}>의견 추가함</button>
        <button disabled={!reason[f.id]?.trim()} onClick={() => decide(f.id, "NOT_A_SAFETY_ISSUE")}>안전 문제 아님</button></div>
    </section>)}
  </div>;
}

function IngestionsTab({ onError }: { onError: (e: string) => void }) {
  const [runs, setRuns] = useState<IngestionRun[]>([]);
  const [inputCount, setInputCount] = useState<number | null>(null);
  const [lastRun, setLastRun] = useState<LastRun>(null);
  useEffect(() => { void (async () => {
    try { const page = await api.ingestions(); setRuns(page.items); setInputCount(page.inputCount); setLastRun(page.lastRun); }
    catch (e) { onError((e as Error).message); setRuns([]); setInputCount(null); }
  })(); }, [onError]);
  return <div className="intel-pane">
    <header className="panel-title"><div><span>수집 기록(읽기 전용)</span><strong>{inputCount ?? 0}건</strong></div></header>
    {/* 빈 상태는 inputCount로 판단한다(10.8.1). 배열이 비었다는 것만으로 "자료 없음"이라고 하지 않는다 */}
    {inputCount === 0 && <div className="empty-small">아직 들어온 자료가 없습니다</div>}
    <RunState lastRun={lastRun} />
    {runs.map(r => <section key={r.runId} className="context-section"><h2>#{r.runId} {r.sourceSystem} · {r.batchKey}</h2>
      <p className="muted">{when(r.receivedAt)} · 생성 {Object.entries(r.created).map(([k, v]) => `${k} ${v}`).join(" · ")} · 거절 {r.rejectedCount ?? 0}</p>
      <p className="muted">식별: 연결 {r.identity.matched} · 새 고객 {r.identity.newProfiles} · 검토 필요 {r.identity.reviewRequired}</p>
    </section>)}
  </div>;
}

export function CustomerIntelView({ onError }: { onError: (e: string) => void }) {
  const [tab, setTab] = useState<Tab>("customers");
  const [members, setMembers] = useState<MemberView[]>([]);
  const [actorId, setActorId] = useState(getConsoleActor);
  useEffect(() => { void (async () => { try { setMembers(await api.members()); } catch (e) { onError((e as Error).message); } })(); }, [onError]);
  setConsoleActor(actorId);
  const tabs: Array<[Tab, string]> = [["customers", "고객 한눈에(360)"], ["reviews", "식별 충돌 검토"], ["safety", "안전 표현 검토"], ["ingestions", "수집 기록"]];
  return <div className="workspace intel-workspace">
    <div className="intel-bar">
      <label className="search-box">작업자<select aria-label="작업자" value={actorId} onChange={e => { setConsoleActor(Number(e.target.value)); setActorId(Number(e.target.value)); }}>
        {members.map(m => <option key={m.id} value={m.id}>{memberLabel(m.displayName, m.role)}</option>)}</select></label>
      <div className="filter-chips">{tabs.map(([key, label]) => <button key={key} className={tab === key ? "active" : ""} onClick={() => setTab(key)}>{label}</button>)}</div>
    </div>
    {/* 작업자를 바꾸면 권한이 달라지므로 화면을 새로 만든다 */}
    <div key={`${tab}-${actorId}`} className="intel-body">
      {tab === "customers" && <CustomersTab onError={onError} />}
      {tab === "reviews" && <ReviewsTab onError={onError} />}
      {tab === "safety" && <SafetyTab onError={onError} />}
      {tab === "ingestions" && <IngestionsTab onError={onError} />}
    </div>
  </div>;
}
