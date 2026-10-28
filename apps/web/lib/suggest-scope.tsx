"use client";

// 상담 유형 모델 제안 범위(합성 데모 한정, 설계서 5부 3장). 전체 모델 단계는 그림자 그대로 두고 이 합성 회사에서만 직원 화면 제안을 켜거나 끈다.
// 평가 요약은 서버가 모델 묶음에서 직접 받아 함께 남긴 저장값이다. 실제 상담 성능이 아니다.
import { FormEvent, useState } from "react";
import { crm } from "@/lib/crm-api";
import { formatDateTime } from "@/lib/shell";
import { InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const stageLabel: Record<string, string> = { SHADOW: "그림자(기록만)", SUGGEST: "직원 화면 제안", BLOCKED: "막음" };
const pct = (value: number) => `${(value * 100).toFixed(1)}%`;

export function SuggestScopeCard() {
  const [last, setLast] = useState(0);
  const scope = useLoad(() => crm.suggestScope(), [last]);
  const [reason, setReason] = useState("");
  const action = useAction();
  const model = scope.data?.models[0];
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!model) return;
    const next = model.organizationStage === "SUGGEST" ? "SHADOW" : "SUGGEST";
    if (await action.run(() => crm.setSuggestScope(model.modelVersion, next, reason.trim()))) {
      setReason("");
      setLast((n) => n + 1);
    }
  }
  return (
    <section className="card rise">
      <div className="card-head"><h2>상담 유형 모델 제안</h2><span className="pill dev">합성 데모</span></div>
      {scope.loading && !scope.data ? <Loading lines={2} /> : scope.error && !scope.data ? <Problem error={scope.error} retry={scope.reload} /> : model && (
        <div className="stack">
          <p className="note" style={{ margin: 0 }}>
            모델 판 {model.modelVersion} · 전체 단계 {stageLabel[model.globalStage] ?? model.globalStage} · 이 회사 {stageLabel[model.organizationStage] ?? model.organizationStage}
            {model.changedAt && <> · {formatDateTime(model.changedAt)} {model.changedBy} · {model.reason}</>}
          </p>
          {model.evaluation && <p className="note muted" style={{ margin: 0 }}>
            합성 시험 {model.evaluation.testSize}건: 전체 정확도 {pct(model.evaluation.testAccuracy)}, macro-F1 {model.evaluation.testMacroF1.toFixed(4)}.
            문턱 {model.evaluation.threshold} 이상만 제안해 {model.evaluation.accepted}건({pct(model.evaluation.coverage)}) 제안, 그중 정확도 {pct(model.evaluation.acceptedAccuracy)}
            (틀린 제안 {model.evaluation.errorsAfterRejection}건). 나머지는 기각하고 직원이 직접 분류해요.
          </p>}
          <p className="note muted" style={{ margin: 0 }}>제안은 참고용이에요. 직원이 확정하기 전에는 위험 점수·환불·권한·자동 발송이 바뀌지 않아요.</p>
          <form className="stack-form" onSubmit={submit} aria-label="제안 범위 바꾸기">
            <label className="field">사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
            <button className="btn small" disabled={action.busy || !reason.trim()}>{model.organizationStage === "SUGGEST" ? "제안 끄기(그림자로)" : "이 회사에서 제안 켜기"}</button>
            <InlineProblem error={action.error} />
          </form>
        </div>
      )}
    </section>
  );
}
