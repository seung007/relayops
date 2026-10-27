"use client";

// 상담: 고객 서비스는 관계의 첫 접점이다. 새 로그인 방식에 연결된 것은 상담 유형 확인과 메시지 뒤 문의 연결뿐이다.
// 상담 목록·답장 작업대는 아직 연결 전이라 요청하지 않는다. 모델 제안은 참고용이며 처리 경로·자동 발송을 바꾸지 않는다.
import { FormEvent, useState } from "react";
import { crm, type TypeSuggestion } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { PageHead } from "@/lib/shell";
import { Forbidden, InlineProblem, Unavailable } from "@/lib/states";
import { useAction } from "@/lib/use-load";

export default function ConsolePage() {
  const { can } = useSession();
  if (!can("CONVERSATION_TYPE_READ")) return <div className="page"><PageHead crumb="상담" title="상담" /><Forbidden /></div>;
  return (
    <div className="page">
      <PageHead crumb="상담" title="상담 유형 확인" desc="상담을 고객 기록에 잇기 전에 유형을 사람이 확정해요. 모델 제안은 참고용이에요." />
      <div className="grid-2">
        <TypeCard />
        <aside className="stack">
          <section className="card rise">
            <div className="k">상담함·답장 작업대</div>
            <div style={{ marginTop: 8 }}><Unavailable title="상담함은 아직 새 로그인 방식에 연결 전이에요" /></div>
          </section>
        </aside>
      </div>
    </div>
  );
}

function TypeCard() {
  const { can } = useSession();
  const [conversationId, setConversationId] = useState("");
  const [view, setView] = useState<TypeSuggestion | null>(null);
  const [choice, setChoice] = useState("");
  const [reason, setReason] = useState("");
  const lookup = useAction();
  const decide = useAction();
  const name = (code: string) => view?.types.find((type) => type.code === code)?.name ?? "기타";

  async function open(event?: FormEvent) {
    event?.preventDefault();
    await lookup.run(async () => {
      const next = await crm.typeSuggestion(conversationId.trim());
      setView(next);
      setChoice(next.suggestion?.suggestedType ?? next.lastDecision?.type ?? "");
    });
  }

  async function confirm() {
    if (!view || !choice) return;
    const changed = view.suggestion && choice !== view.suggestion.suggestedType;
    const ok = await decide.run(() => crm.decideType(conversationId.trim(), {
      type: choice, sourceRevision: view.sourceRevision, predictionId: view.suggestion?.predictionId, reason: changed ? reason.trim() : undefined,
    }));
    if (ok) setReason("");
    await open(); // 새 고객 글이 와서 거절되어도 지금 판을 다시 읽는다
  }

  const changed = Boolean(view?.suggestion && choice && choice !== view.suggestion.suggestedType);
  return (
    <section className="card tint-sky rise">
      <form className="search-row" onSubmit={open}>
        <label><span className="visually-hidden">상담 번호</span>
          <input inputMode="numeric" required placeholder="상담 번호" value={conversationId} onChange={(event) => setConversationId(event.target.value.replace(/[^0-9]/g, ""))} />
        </label>
        <button className="btn primary" disabled={lookup.busy || !conversationId}>{lookup.busy ? "불러오는 중" : "상담 열기"}</button>
      </form>
      <InlineProblem error={lookup.error} />
      {view && (
        <div className="stack">
          <p className="note">{view.suggestion
            ? `모델 제안: ${name(view.suggestion.suggestedType)}${view.suggestion.rejected ? " (확신이 낮아요. 직접 골라 주세요)" : ""}`
            : "지금 글에 대한 모델 제안이 없어요."}</p>
          {view.lastDecision && <p className="note muted">마지막 확정: {name(view.lastDecision.type)}</p>}
          {can("CONVERSATION_TYPE_DECIDE") && (
            <div className="inline-panel">
              <label className="field">유형<select value={choice} onChange={(event) => setChoice(event.target.value)}>
                <option value="">유형 고르기</option>
                {view.types.map((type) => <option key={type.code} value={type.code}>{type.name}</option>)}
              </select></label>
              {changed && <label className="field grow">제안과 다르게 고른 이유<input value={reason} onChange={(event) => setReason(event.target.value)} /></label>}
              <button className="btn small primary" disabled={decide.busy || !choice || (changed && !reason.trim())} onClick={() => void confirm()}>{decide.busy ? "저장 중" : "확정"}</button>
            </div>
          )}
          <InlineProblem error={decide.error} />
        </div>
      )}
    </section>
  );
}
