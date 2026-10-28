"use client";

// 고객 의견: 상담·후기·취소·반품 사유에서 나온 의견 조각을 보고 고친다. 심각한 의견은 직원이 확인해야 관계 위험·즉시 검토로 이어진다(모델 값만으로는 안 됨).
import Link from "next/link";
import { useState } from "react";
import { crm } from "@/lib/crm-api";
import type { VocObservation } from "@/lib/contracts";
import { useSession } from "@/lib/session";
import { formatDate, PageHead } from "@/lib/shell";
import { Empty, Forbidden, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const polarityLabel: Record<string, string> = { POSITIVE: "긍정", NEGATIVE: "부정", NEUTRAL: "중립" };
const severityLabel: Record<string, string> = { NONE: "없음", LOW: "낮음", MEDIUM: "보통", HIGH: "높음", CRITICAL: "매우 높음" };
const sourceLabel: Record<string, string> = { SUPPORT_REQUEST: "상담", PRODUCT_REVIEW: "후기", CANCELLATION_REASON: "취소 사유", RETURN_REASON: "반품 사유" };

export default function VocPage() {
  const { can } = useSession();
  const [polarity, setPolarity] = useState("NEGATIVE");
  const [severity, setSeverity] = useState("");
  const params: Record<string, string> = {};
  if (polarity) params.polarity = polarity;
  if (severity) params.severity = severity;
  const list = useLoad(can("VOC_READ") ? () => crm.observations(params) : null, [polarity, severity]);
  if (!can("VOC_READ")) return <div className="page"><PageHead crumb="고객 의견" title="고객 의견" /><Forbidden /></div>;
  const items = list.data?.items ?? [];
  return (
    <div className="page">
      <PageHead crumb="고객 의견" title="고객이 남긴 말" desc="상담·후기·취소·반품 사유에서 나온 의견을 고객 단위로 모아요. 심각한 의견은 직원이 확인해야 관계 위험에 반영돼요." />
      {(can("VOC_COLLECT") || can("VOC_EXTRACT")) && <VocRunCard onDone={list.reload} />}
      <section className="card rise">
        <div className="chip-row">
          <label className="field">감정<select value={polarity} onChange={(e) => setPolarity(e.target.value)}>
            <option value="">전체</option>{Object.entries(polarityLabel).map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select></label>
          <label className="field">심각도<select value={severity} onChange={(e) => setSeverity(e.target.value)}>
            <option value="">전체</option>{Object.entries(severityLabel).map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select></label>
          {list.data && <span className="muted" style={{ alignSelf: "end" }}>{list.data.total}건</span>}
        </div>
        {list.loading && !list.data ? <Loading lines={4} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> :
          !items.length ? <Empty title="조건에 맞는 의견이 없어요" mascot={false} /> : (
            <div className="stack">{items.map((o) => <OpinionRow key={o.id} opinion={o} onChanged={list.reload} />)}</div>
          )}
      </section>
    </div>
  );
}

/**
 * 종료된 상담 → 고객 의견: 팀장이 아직 모으지 않은 종료 상담의 고객 글을 원천으로 모으고(수집), 분석 기록이 없는 원천을 분석한다(분석).
 * 분석기는 서버 설정이 정한다(합성 설정은 로컬 규칙 기준선, 유료 모델 호출 없음). 분석이 실패한 원천은 기록에 남고 의견은 만들지 않는다.
 */
function VocRunCard({ onDone }: { onDone: () => Promise<void> }) {
  const { can } = useSession();
  const [message, setMessage] = useState<string | null>(null);
  const action = useAction();
  return (
    <section className="card rise">
      <h2 style={{ marginTop: 0 }}>종료된 상담에서 의견 모으기</h2>
      <p className="note muted" style={{ marginTop: 0 }}>상담을 종료한 뒤 모으기 → 분석 순서로 눌러요. 분석은 한 번에 최대 10건이에요.</p>
      <div className="chip-row">
        {can("VOC_COLLECT") && <button className="btn small" disabled={action.busy} onClick={() => void action.run(async () => {
          const r = await crm.collectVoc();
          setMessage(`종료 상담 ${r.created}건을 새로 모았어요${r.skippedDuplicates ? ` (이미 모은 ${r.skippedDuplicates}건 제외)` : ""}.`);
        })}>종료 상담 모으기</button>}
        {can("VOC_EXTRACT") && <button className="btn small primary" disabled={action.busy} onClick={() => void action.run(async () => {
          const r = await crm.extractVoc(10);
          const total = r.succeeded + r.partial + r.failed;
          setMessage(total === 0 ? "분석할 새 원천이 없어요. 먼저 종료 상담을 모아요." : `분석 ${total}건: 성공 ${r.succeeded} · 일부 제외 ${r.partial} · 실패 ${r.failed}`);
          await onDone();
        })}>의견 분석(최대 10건)</button>}
      </div>
      {message && <p className="note" role="status">{message}</p>}
      <InlineProblem error={action.error} />
    </section>
  );
}

function OpinionRow({ opinion, onChanged }: { opinion: VocObservation; onChanged: () => Promise<void> }) {
  const { can } = useSession();
  const [reason, setReason] = useState("");
  const [confirmSeverity, setConfirmSeverity] = useState<"HIGH" | "CRITICAL">(opinion.severity === "CRITICAL" ? "CRITICAL" : "HIGH");
  const [done, setDone] = useState<string | null>(null);
  const action = useAction();
  return (
    <article className="approval-item">
      <header>
        <span className="pill sky">{sourceLabel[opinion.sourceType] ?? "원천"}</span>
        <span className={`pill ${opinion.current.polarity === "NEGATIVE" ? "rose" : ""}`}>{polarityLabel[opinion.current.polarity] ?? "감정"}</span>
        {opinion.severity && <span className={`pill ${opinion.severity === "HIGH" || opinion.severity === "CRITICAL" ? "rose" : ""}`}>심각도 {severityLabel[opinion.severity] ?? "확인"}</span>}
        {opinion.aiSeverity && <span className="pill">모델 {severityLabel[opinion.aiSeverity] ?? "확인"}</span>}
        <span className="muted" style={{ fontSize: 12.5 }}>{formatDate(opinion.occurredAt)}</span>
        {opinion.conversationId && <Link className="more" href="/console">상담 {opinion.conversationId}</Link>}
      </header>
      <div className="context-section">
        <p className="note" style={{ marginTop: 0 }}>“{opinion.quote}”</p>
        <p className="note muted">{opinion.current.subjectType} · {opinion.current.attribute}{opinion.dismissed ? " · 의견 아님 처리됨" : ""}</p>
        {!opinion.dismissed && (can("VOC_CORRECT") || can("RISK_EVIDENCE_CONFIRM")) && (
          <div className="inline-panel">
            <label className="field grow">사유<input value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} /></label>
            {can("RISK_EVIDENCE_CONFIRM") && opinion.conversationId && opinion.current.polarity === "NEGATIVE" && (
              <>
                <label className="field">확인한 심각도<select value={confirmSeverity} onChange={(e) => setConfirmSeverity(e.target.value as "HIGH" | "CRITICAL")}>
                  <option value="HIGH">높음</option><option value="CRITICAL">매우 높음</option>
                </select></label>
                <button className="btn small primary" disabled={action.busy} onClick={() => void action.run(async () => {
                  const result = await crm.confirmSevereOpinion(opinion.id, confirmSeverity, reason.trim());
                  setDone(result.created ? "심각한 의견으로 확인했어요. 관계 위험에 반영되고 팀장 즉시 검토가 생겼어요." : "이미 같은 심각도로 확인돼 있어요.");
                })}>심각한 의견 확인</button>
              </>
            )}
            {can("VOC_CORRECT") && (
              <button className="btn small" disabled={action.busy || !reason.trim()} onClick={() => void action.run(async () => {
                await crm.correctObservation(opinion.id, { type: "DISMISS", reason: reason.trim() });
                await onChanged();
              })}>의견 아님</button>
            )}
          </div>
        )}
        {done && <p className="note" role="status">{done}</p>}
        <InlineProblem error={action.error} />
      </div>
    </article>
  );
}
