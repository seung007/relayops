"use client";

import { Check, CircleAlert, Download, MessageSquareQuote, Plus, RefreshCw, RotateCcw, Sparkles, X } from "lucide-react";
import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { api, getConsoleActor, setConsoleActor } from "@/lib/api";
import { journeyLabel, memberLabel, severityLabel, sourceTypeLabel } from "@/lib/contracts";
import type {
  Member, VocFilter, VocLabels, VocObservation, VocObservationPage, VocPolarity, VocRun, VocSource, VocTaxonomyView,
} from "@/lib/contracts";

// MVP 2 첫 조각 "고객 의견" 화면 (ADR-051, CONTRACTS 9.1). 권한·구간·분류 값 검사는 Java가 한다.
const polarityClass: Record<VocPolarity, string> = { POSITIVE: "positive", NEGATIVE: "negative", NEUTRAL: "neutral" };
const runStatusLabel: Record<VocRun["status"], string> = { SUCCEEDED: "성공", PARTIAL: "일부 제외", FAILED: "실패" };
const codeLabel: Record<string, string> = {
  VOC_SPAN_OUT_OF_RANGE: "원문에서 못 찾음·범위 밖", VOC_SPAN_MISMATCH: "원문과 다른 인용", VOC_INVALID_LABEL: "목록에 없는 분류",
  VOC_DUPLICATE: "중복 제안", VOC_ALL_REJECTED: "제안 모두 제외", VOC_TOO_MANY: "제안 10개 초과", VOC_TAXONOMY_MISMATCH: "분류 목록 버전 다름",
  INVALID_AI_OUTPUT: "AI 응답 형식 오류", PROVIDER_FAILURE: "AI 호출 실패", PROVIDER_DISABLED: "AI 연결 꺼짐",
};

function time(value?: string) {
  if (!value) return "";
  return new Intl.DateTimeFormat("ko-KR", { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }).format(new Date(value));
}

// 분류 코드 → 한글 이름. 개선 화면의 평가 후보에서도 쓴다.
export function useNames(taxonomy: VocTaxonomyView | null) {
  return useMemo(() => {
    const subjects = new Map<string, string>();
    const attributes = new Map<string, string>();
    const polarities = new Map<string, string>();
    taxonomy?.subjects.forEach(subject => {
      subjects.set(subject.code, subject.name);
      subject.attributes.forEach(attribute => attributes.set(`${subject.code}.${attribute.code}`, attribute.name));
    });
    taxonomy?.polarities.forEach(polarity => polarities.set(polarity.code, polarity.name));
    return (labels: VocLabels) => ({
      subject: subjects.get(labels.subjectType) ?? labels.subjectType,
      attribute: attributes.get(`${labels.subjectType}.${labels.attribute}`) ?? labels.attribute,
      polarity: polarities.get(labels.polarity) ?? labels.polarity,
    });
  }, [taxonomy]);
}

function LabelChips({ labels, names }: { labels: VocLabels; names: ReturnType<typeof useNames> }) {
  const name = names(labels);
  return <span className="voc-chips"><b>{name.subject}</b><span>{name.attribute}</span><i className={`voc-polarity ${polarityClass[labels.polarity]}`}>{name.polarity}</i></span>;
}

/** 원문 구간은 코드 포인트 기준이므로 Array.from으로 나눠 강조한다(이모지가 UTF-16 두 칸이어도 한 글자). */
function Highlighted({ text, observations, selected, onPick, onSelectSpan }: {
  text: string; observations: VocObservation[]; selected?: number;
  onPick: (id: number) => void; onSelectSpan: (span?: { start: number; end: number }) => void;
}) {
  const box = useRef<HTMLDivElement>(null);
  const chars = useMemo(() => Array.from(text), [text]);
  const visible = observations.filter(item => !item.dismissed);
  const cuts = [...new Set([0, chars.length, ...visible.flatMap(item => [item.spanStart, item.spanEnd])])]
    .filter(point => point >= 0 && point <= chars.length).sort((a, b) => a - b);
  function pickSelection() {
    const selection = window.getSelection();
    const container = box.current;
    if (!selection || selection.isCollapsed || !container || selection.rangeCount === 0) { onSelectSpan(undefined); return; }
    const range = selection.getRangeAt(0).cloneRange();
    if (!range.intersectsNode(container)) { onSelectSpan(undefined); return; }
    // 마지막 문장을 끌다 보면 원문 상자 밖에서 끝나기 쉽다. 상자 경계로 잘라 쓴다
    if (!container.contains(range.startContainer)) range.setStart(container, 0);
    if (!container.contains(range.endContainer)) range.setEnd(container, container.childNodes.length);
    const before = document.createRange();
    before.selectNodeContents(container);
    before.setEnd(range.startContainer, range.startOffset);
    const chosen = range.toString();
    const lead = Array.from(chosen).length - Array.from(chosen.trimStart()).length;
    const trail = Array.from(chosen).length - Array.from(chosen.trimEnd()).length;
    const start = Array.from(before.toString()).length + lead;
    const end = Array.from(before.toString()).length + Array.from(chosen).length - trail;
    onSelectSpan(end > start ? { start, end } : undefined);
  }
  return <div ref={box} className="voc-text" onMouseUp={pickSelection} onKeyUp={pickSelection}>
    {cuts.slice(0, -1).map((start, index) => {
      const end = cuts[index + 1];
      const piece = chars.slice(start, end).join("");
      const covering = visible.filter(item => item.spanStart <= start && item.spanEnd >= end);
      if (!covering.length) return <span key={start}>{piece}</span>;
      const top = covering.find(item => item.id === selected) ?? covering[covering.length - 1];
      return <mark key={start} className={`voc-mark ${polarityClass[top.current.polarity]} ${covering.some(item => item.id === selected) ? "selected" : ""}`}
        onClick={() => onPick(top.id)} title={`의견 #${top.id}`}>{piece}</mark>;
    })}
  </div>;
}

function LabelForm({ taxonomy, initial, submitLabel, onSubmit, onCancel }: {
  taxonomy: VocTaxonomyView; initial?: VocLabels; submitLabel: string;
  onSubmit: (labels: VocLabels, reason: string) => Promise<void>; onCancel: () => void;
}) {
  const [subjectType, setSubjectType] = useState(initial?.subjectType ?? taxonomy.subjects[0]?.code ?? "");
  const attributes = taxonomy.subjects.find(subject => subject.code === subjectType)?.attributes ?? [];
  const [attribute, setAttribute] = useState(initial?.attribute ?? attributes[0]?.code ?? "");
  const [polarity, setPolarity] = useState<VocPolarity>(initial?.polarity ?? "NEGATIVE");
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    try { await onSubmit({ subjectType, attribute, polarity }, reason); } finally { setBusy(false); }
  }
  return <form className="voc-form" onSubmit={submit}>
    <div className="voc-form-row">
      <label>대상<select value={subjectType} onChange={e => {
        const next = e.target.value;
        setSubjectType(next);
        setAttribute(taxonomy.subjects.find(subject => subject.code === next)?.attributes[0]?.code ?? "");
      }}>{taxonomy.subjects.map(subject => <option key={subject.code} value={subject.code}>{subject.name}</option>)}</select></label>
      <label>속성<select value={attribute} onChange={e => setAttribute(e.target.value)}>
        {attributes.map(item => <option key={item.code} value={item.code}>{item.name}</option>)}</select></label>
      <label>감정 신호<select value={polarity} onChange={e => setPolarity(e.target.value as VocPolarity)}>
        {taxonomy.polarities.map(item => <option key={item.code} value={item.code}>{item.name}</option>)}</select></label>
    </div>
    <label>사유<input required maxLength={300} value={reason} onChange={e => setReason(e.target.value)} placeholder="예: 맛이 아니라 포장 파손" /></label>
    <div className="voc-form-actions"><button type="button" onClick={onCancel}>취소</button><button className="primary" disabled={busy}>{submitLabel}</button></div>
  </form>;
}

function ObservationCard({ item, selected, taxonomy, names, members, onPick, onChanged, onError }: {
  item: VocObservation; selected: boolean; taxonomy: VocTaxonomyView; names: ReturnType<typeof useNames>; members: Member[];
  onPick: () => void; onChanged: () => Promise<void>; onError: (e: string) => void;
}) {
  const [mode, setMode] = useState<"none" | "relabel" | "dismiss" | "regrade">("none");
  const [reason, setReason] = useState("");
  const [severity, setSeverity] = useState(item.severity ?? "");
  const [journey, setJourney] = useState("");
  const [busy, setBusy] = useState(false);
  const memberName = (id: number) => members.find(member => member.id === id)?.display_name ?? `사용자 ${id}`;
  async function run(action: () => Promise<unknown>) {
    if (busy) return; // 두 번 눌러 같은 교정이 두 번 가지 않게 한다(서버도 409로 막는다)
    setBusy(true);
    try { await action(); setMode("none"); setReason(""); await onChanged(); } catch (e) { onError((e as Error).message); }
    finally { setBusy(false); }
  }
  return <article className={`voc-card ${selected ? "selected" : ""} ${item.dismissed ? "dismissed" : ""}`} onClick={onPick}>
    <header><q>{item.quote}</q><span className="voc-badges">
      {item.origin === "HUMAN" && <i>사람 추가</i>}{item.corrected && !item.dismissed && <i>사람 교정</i>}{item.dismissed && <i>의견 아님</i>}
      {item.severity && <i>심각도 {severityLabel[item.severity] ?? item.severity}</i>}{item.journeyStage && <i>여정 {journeyLabel[item.journeyStage] ?? item.journeyStage}</i>}{item.dictionaryMatches?.length ? <i>사전 일치 {item.dictionaryMatches.join("·")}</i> : null}
    </span></header>
    <LabelChips labels={item.current} names={names} />
    {item.corrected && <p className="voc-original">AI 원래 값: <LabelChips labels={item.original} names={names} /></p>}
    {item.reason && <p className="voc-note">추가 사유: {item.reason}</p>}
    {(item.corrections ?? []).length > 0 && <ol className="voc-history">{item.corrections!.map(correction =>
      <li key={correction.id}><span>{correction.type === "DISMISS" ? "의견 아님" : correction.type === "REGRADE" ? "심각도·여정 바꾸기" : "값 바꾸기"} · {memberName(correction.actorId)} · {time(correction.createdAt)}</span>
        {correction.next && <LabelChips labels={correction.next} names={names} />}<em>{correction.reason}</em></li>)}</ol>}
    {selected && mode === "none" && <div className="voc-actions" onClick={e => e.stopPropagation()}>
      <button onClick={() => setMode("relabel")}>{item.dismissed ? "의견으로 되돌리기" : "값 바꾸기"}</button>
      {!item.dismissed && <button onClick={() => setMode("dismiss")}>의견 아님</button>}
      {!item.dismissed && <button onClick={() => setMode("regrade")}>심각도·여정 바꾸기</button>}
    </div>}
    {/* REGRADE(설계 v6 D23): 사람이 정한 심각도는 뒤의 값 바꾸기에도 새 파생값보다 낮아지지 않는다. 의견 아님 조각은 409 */}
    {selected && mode === "regrade" && <form className="voc-form" onClick={e => e.stopPropagation()}
      onSubmit={e => { e.preventDefault(); void run(() => api.vocRegrade(item.id, severity || undefined, journey || undefined, reason)); }}>
      <label>심각도<select aria-label="심각도" value={severity} onChange={e => setSeverity(e.target.value)}>
        <option value="">바꾸지 않음</option>{["NONE", "LOW", "MEDIUM", "HIGH", "CRITICAL"].map(v => <option key={v} value={v}>{severityLabel[v] ?? v}</option>)}</select></label>
      <label>여정 단계<select aria-label="여정 단계" value={journey} onChange={e => setJourney(e.target.value)}>
        <option value="">바꾸지 않음</option>{["DISCOVERY", "ORDER", "PAYMENT", "FULFILLMENT", "DELIVERY", "USE", "RETURN", "SUPPORT", "UNKNOWN"].map(v => <option key={v} value={v}>{journeyLabel[v] ?? v}</option>)}</select></label>
      <label>사유<input required maxLength={300} value={reason} onChange={e => setReason(e.target.value)} placeholder="예: 반복 불량이라 위험도를 올림" /></label>
      <p className="muted voc-form-note">심각도·여정은 분류(대상·속성·감정)가 아니라서 AI 평가 후보가 되지 않습니다. 평가 후보로 남기려면 &ldquo;값 바꾸기&rdquo;나 &ldquo;의견 아님&rdquo;을 쓰세요.</p>
      <div className="voc-form-actions"><button type="button" onClick={() => setMode("none")}>취소</button><button className="primary" disabled={busy || (!severity && !journey)}>저장</button></div>
    </form>}
    {selected && mode === "relabel" && <div onClick={e => e.stopPropagation()}><LabelForm taxonomy={taxonomy} initial={item.current}
      submitLabel={item.dismissed ? "되돌리고 저장" : "교정 저장"} onCancel={() => setMode("none")}
      onSubmit={(labels, why) => run(() => api.vocRelabel(item.id, labels, why))} /><p className="muted voc-form-note">이 교정은 AI 분류 평가 후보가 됩니다(개선 과제 → 평가 후보).</p></div>}
    {selected && mode === "dismiss" && <form className="voc-form" onClick={e => e.stopPropagation()}
      onSubmit={e => { e.preventDefault(); void run(() => api.vocDismiss(item.id, reason)); }}>
      <label>사유<input required maxLength={300} value={reason} onChange={e => setReason(e.target.value)} placeholder="예: 인사말이라 의견 아님" /></label>
      <p className="muted voc-form-note">이 교정은 AI 분류 평가 후보가 됩니다(개선 과제 → 평가 후보).</p>
      <div className="voc-form-actions"><button type="button" onClick={() => setMode("none")}>취소</button><button className="primary" disabled={busy}>의견 아님으로 저장</button></div>
    </form>}
  </article>;
}

function RunList({ runs }: { runs: VocRun[] }) {
  if (!runs.length) return <p className="empty-small">아직 분석하지 않았습니다.</p>;
  return <ul className="voc-runs">{runs.map(run => <li key={run.id}>
    <span className={`voc-run ${run.status.toLowerCase()}`}>{runStatusLabel[run.status]}</span>
    <span>제안 {run.proposedCount} · 저장 {run.savedCount}{run.failureCode ? ` · ${codeLabel[run.failureCode] ?? run.failureCode}` : ""}</span>
    <small>{run.provider ?? "-"} {run.model ?? ""} · {time(run.createdAt)}{run.latencyMs != null ? ` · ${(run.latencyMs / 1000).toFixed(1)}초` : ""}</small>
    {run.rejectedItems.length > 0 && <ul>{run.rejectedItems.map(rejected => <li key={rejected.index}>
      제외: {codeLabel[rejected.reason] ?? rejected.reason} — “{String(rejected.proposal.quote ?? "")}”</li>)}</ul>}
  </li>)}</ul>;
}

export function VocView({ onError }: { onError: (e: string) => void }) {
  const [members, setMembers] = useState<Member[]>([]);
  const [actorId, setActorId] = useState(getConsoleActor);
  const [taxonomy, setTaxonomy] = useState<VocTaxonomyView | null>(null);
  const [filter, setFilter] = useState<VocFilter>({ includeDismissed: false });
  const [page, setPage] = useState(0);
  const [list, setList] = useState<VocObservationPage | null>(null);
  const [sourceId, setSourceId] = useState<number>();
  const [source, setSource] = useState<VocSource | null>(null);
  const [selected, setSelected] = useState<number>();
  const [span, setSpan] = useState<{ start: number; end: number }>();
  const [adding, setAdding] = useState(false);
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [mobilePane, setMobilePane] = useState<"list" | "source">("list");
  const names = useNames(taxonomy);
  const me = members.find(member => member.id === actorId);
  const manager = me?.role === "MANAGER" || me?.role === "ADMIN";

  useEffect(() => {
    setConsoleActor(actorId);
    void (async () => {
      try {
        const [boot, labels] = await Promise.all([api.consoleBootstrap("ALL"), api.vocTaxonomy()]);
        setMembers(boot.members);
        setTaxonomy(labels);
      } catch (e) { onError((e as Error).message); }
    })();
  }, [actorId, onError]);
  const loadList = useCallback(async () => {
    setConsoleActor(actorId);
    try {
      const next = await api.vocObservations(filter, page);
      // 마지막 페이지의 항목을 모두 처리하면 빈 페이지가 된다. 남은 마지막 페이지로 옮긴다
      if (!next.items.length && page > 0) { setPage(Math.max(0, Math.ceil(next.total / next.size) - 1)); return; }
      setList(next);
    } catch (e) { onError((e as Error).message); }
  }, [actorId, filter, page, onError]);
  const sourceRequest = useRef(0);
  const loadSource = useCallback(async () => {
    const ticket = ++sourceRequest.current; // 늦게 도착한 이전 원천 응답이 새 원천을 덮지 않게 한다
    if (!sourceId) { setSource(null); return; }
    try {
      const next = await api.vocSource(sourceId);
      if (ticket === sourceRequest.current) setSource(next);
    } catch (e) { onError((e as Error).message); }
  }, [sourceId, onError]);
  useEffect(() => { void loadList(); }, [loadList]);
  useEffect(() => { void loadSource(); setSpan(undefined); setAdding(false); }, [loadSource]);

  async function busyRun(action: () => Promise<string>) {
    setBusy(true);
    try { setNotice(await action()); await loadList(); await loadSource(); } catch (e) { onError((e as Error).message); } finally { setBusy(false); }
  }
  const succeeded = source?.runs.some(run => run.status !== "FAILED") ?? false;
  const chars = useMemo(() => Array.from(source?.originalText ?? ""), [source]);

  return <div className="workspace voc-grid">
    <div className="mobile-switcher"><button className={mobilePane === "list" ? "active" : ""} onClick={() => setMobilePane("list")}>의견 목록</button><button className={mobilePane === "source" ? "active" : ""} onClick={() => setMobilePane("source")}>원문</button></div>
    <aside className={`voc-list ${mobilePane !== "list" ? "mobile-hidden" : ""}`}>
      <header className="panel-title"><div><span>종료 상담 분석</span><strong>고객 의견</strong></div><button onClick={() => void loadList()} title="새로고침"><RefreshCw size={18} /></button></header>
      <label className="search-box">작업자<select value={actorId} onChange={e => { setConsoleActor(Number(e.target.value)); setActorId(Number(e.target.value)); }}>
        {members.map(member => <option key={member.id} value={member.id}>{memberLabel(member.display_name, member.role)}</option>)}
      </select></label>
      {manager && <div className="voc-run-bar">
        <button disabled={busy} onClick={() => busyRun(async () => { const r = await api.vocCollect(); return `종료 상담 ${r.created}건을 새로 수집했습니다.`; })}><Download size={15} />종료 상담 수집</button>
        <button disabled={busy} onClick={() => busyRun(async () => { const r = await api.vocExtract(3); return `분석 ${r.succeeded + r.partial + r.failed}건: 성공 ${r.succeeded} · 일부 제외 ${r.partial} · 실패 ${r.failed}`; })}><Sparkles size={15} />의견 분석 3건</button>
      </div>}
      {notice && <p className="voc-notice"><Check size={14} />{notice}</p>}
      <div className="voc-filters">
        <select aria-label="대상" value={filter.subjectType ?? ""} onChange={e => { setPage(0); setFilter({ ...filter, subjectType: e.target.value || undefined }); }}>
          <option value="">대상 전체</option>{taxonomy?.subjects.map(subject => <option key={subject.code} value={subject.code}>{subject.name}</option>)}
        </select>
        <select aria-label="감정 신호" value={filter.polarity ?? ""} onChange={e => { setPage(0); setFilter({ ...filter, polarity: (e.target.value || undefined) as VocPolarity | undefined }); }}>
          <option value="">감정 전체</option>{taxonomy?.polarities.map(item => <option key={item.code} value={item.code}>{item.name}</option>)}
        </select>
        <select aria-label="만든 쪽" value={filter.origin ?? ""} onChange={e => { setPage(0); setFilter({ ...filter, origin: (e.target.value || undefined) as "AI" | "HUMAN" | undefined }); }}>
          <option value="">AI·사람</option><option value="AI">AI 제안</option><option value="HUMAN">사람 추가</option>
        </select>
        <label><input type="checkbox" checked={filter.includeDismissed} onChange={e => { setPage(0); setFilter({ ...filter, includeDismissed: e.target.checked }); }} />의견 아님 포함</label>
      </div>
      <p className="voc-count">{list?.total ?? 0}건</p>
      <div className="voc-items">
        {(list?.items ?? []).map(item => <button key={item.id} className={`voc-row ${item.id === selected ? "selected" : ""} ${item.dismissed ? "dismissed" : ""}`}
          onClick={() => { setSourceId(item.sourceId); setSelected(item.id); setMobilePane("source"); }}>
          <q>{item.quote}</q>
          <LabelChips labels={item.current} names={names} />
          <small>{item.conversationId ? `Case #${item.conversationId}` : (sourceTypeLabel[item.sourceType] ?? item.sourceType)} · {time(item.occurredAt)}{item.corrected ? " · 교정됨" : ""}{item.origin === "HUMAN" ? " · 사람 추가" : ""}</small>
        </button>)}
        {list && !list.items.length && <div className="empty-small">조건에 맞는 의견이 없습니다. 팀장은 종료 상담 수집과 의견 분석을 먼저 실행합니다.</div>}
      </div>
      {list && list.total > list.size && <div className="voc-pager">
        <button disabled={page === 0} onClick={() => setPage(page - 1)}>이전</button><span>{page + 1} / {Math.ceil(list.total / list.size)}</span>
        <button disabled={(page + 1) * list.size >= list.total} onClick={() => setPage(page + 1)}>다음</button>
      </div>}
    </aside>
    <main className={`voc-source ${mobilePane !== "source" ? "mobile-hidden" : ""}`}>
      {!source || !taxonomy ? <div className="empty"><MessageSquareQuote /><strong>의견을 고르면 원문과 근거 구간이 보입니다</strong></div> : <>
        <header className="conversation-head"><div><span>원천 #{source.id}{source.conversationId ? ` · Case #${source.conversationId}` : ""}{source.orderId ? ` · 주문 #${source.orderId}` : ""}</span><h1>{source.sourceType === "SUPPORT_REQUEST" ? "종료 상담 고객 글" : (sourceTypeLabel[source.sourceType] ?? source.sourceType)}</h1></div><small>{time(source.occurredAt)}</small></header>
        <section className="voc-section">
          <Highlighted text={source.originalText} observations={source.observations} selected={selected} onPick={setSelected} onSelectSpan={setSpan} />
          <p className="voc-hint">색: 초록 긍정 · 빨강 부정 · 회색 중립. 원문을 드래그하면 AI가 놓친 의견을 추가할 수 있습니다.</p>
          {span && !adding && <div className="voc-span">
            <q>{chars.slice(span.start, span.end).join("")}</q>
            {succeeded ? <button className="primary" onClick={() => setAdding(true)}><Plus size={15} />놓친 의견 추가</button>
              : <span><CircleAlert size={14} />AI 분석이 끝난 원천에만 추가할 수 있습니다.</span>}
            <button onClick={() => setSpan(undefined)} aria-label="선택 해제"><X size={15} /></button>
          </div>}
          {span && adding && <LabelForm taxonomy={taxonomy} submitLabel="의견 추가" onCancel={() => setAdding(false)}
            onSubmit={async (labels, reason) => {
              try {
                const created = await api.vocAdd(source.id, span.start, span.end, labels, reason);
                setSelected(created.id); setSpan(undefined); setAdding(false); await loadSource(); await loadList();
              } catch (e) { onError((e as Error).message); }
            }} />}
        </section>
        <section className="voc-section">
          <h2>의견 조각 {source.observations.length}개</h2>
          {source.observations.map(item => <ObservationCard key={item.id} item={item} selected={item.id === selected} taxonomy={taxonomy}
            names={names} members={members} onPick={() => setSelected(item.id)} onError={onError}
            onChanged={async () => { await loadSource(); await loadList(); }} />)}
          {!source.observations.length && <p className="empty-small">저장된 의견 조각이 없습니다.</p>}
        </section>
        <section className="voc-section">
          <h2>분석 기록</h2>
          <RunList runs={source.runs} />
          {manager && !succeeded && <button className="voc-retry" disabled={busy}
            onClick={() => busyRun(async () => { const run = await api.vocExtractSource(source.id); return `원천 #${source.id} 분석: ${runStatusLabel[run.status]}`; })}>
            <RotateCcw size={15} />{source.runs.length ? "다시 분석" : "이 원천 분석"}</button>}
        </section>
      </>}
    </main>
  </div>;
}
