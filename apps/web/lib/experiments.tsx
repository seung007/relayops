"use client";

// 문구 A/B(설계서 2부 5장 "문구·혜택 A/B"). 판정은 하루 흐름 실행이 끝날 때 서버가 한다. 화면은 받은 판정을 구분해 보이고 직접 승자를 고르지 않는다.
import { FormEvent, useState } from "react";
import { crm, type Experiment, type ExperimentObservation } from "@/lib/crm-api";
import { useSession } from "@/lib/session";
import { formatDate } from "@/lib/shell";
import { Empty, InlineProblem, Loading, Problem } from "@/lib/states";
import { useAction, useLoad } from "@/lib/use-load";

const kindLabel: Record<ExperimentObservation["kind"], string> = {
  WINNER_SIGNIFICANT: "유의함(승자 조건 충족)",
  DEADLINE_OBSERVED: "기한 종료(관측값 선택)",
  KEEP_DEFAULT: "기본 유지",
  CONTINUE: "판정 전(관측 중)",
};
const reasonLabel: Record<string, string> = {
  TOTAL_CONVERSIONS_BELOW_10: "두 변형을 합친 전환 고객이 10명 미만",
  CUSTOMERS_NOT_ABOVE_500: "귀속 기간이 끝난 고객이 변형마다 500명을 넘지 않음",
  WIN_PROBABILITY_NOT_ABOVE_90: "승리 확률이 90%를 넘지 않음",
  OVERLAP_NOT_BELOW_10: "두 변형의 95% 구간 겹침이 10% 이상",
  VARIANT_WITHOUT_CUSTOMERS: "아직 귀속 기간이 끝난 고객이 없는 변형이 있음",
  OBSERVED_RATES_TIED: "관측 전환율이 같음",
  WINNER_CONDITIONS_MET: "승자 조건 네 가지 충족",
};
const percent = (value: number | null | undefined, digits = 1) => (value == null ? "—" : `${(value * 100).toFixed(digits)}%`);

export function ExperimentCard() {
  const { can } = useSession();
  const list = useLoad(() => crm.experiments(), []);
  const latest = list.data?.items[0];
  const detail = useLoad(latest ? () => crm.experiment(latest.id) : null, [latest?.id]);
  return (
    <section className="card tint-lav rise">
      <div className="card-head"><h2>문구 A/B</h2><span className="pill dev">FAKE 발송</span><span className="sub">발송군 안에서만 비교</span></div>
      {list.loading && !list.data ? <Loading lines={2} /> : list.error && !list.data ? <Problem error={list.error} retry={list.reload} /> : (
        <>
          <p className="note" style={{ marginTop: 0 }}>
            고객 한 명은 표본 하나예요. 귀속 기간이 끝난 고객만 세고, 승자 조건(전환 10명·변형마다 500명 초과·승리 확률 90% 초과·겹침 10% 미만)을
            채우면 새 진입부터 그 문구를 써요. 작은 몰은 조건을 채우기 어려워 기한 종료로 끝나는 일이 많아요.
          </p>
          {!latest ? <Empty title="아직 실험이 없어요" mascot={false} /> : detail.loading && !detail.data ? <Loading lines={2} />
            : detail.error && !detail.data ? <Problem error={detail.error} retry={detail.reload} /> : detail.data && <ExperimentView experiment={detail.data} />}
          {can("AB_EXPERIMENT_START") && list.data && (!latest || latest.status !== "RUNNING") && (
            <StartForm templates={list.data.templates} current={list.data.currentDefault.templateKey} onStarted={list.reload} />
          )}
          {list.data && <p className="note muted">지금 기본 문구: 판 {list.data.currentDefault.version} · {list.data.templates[list.data.currentDefault.templateKey] ?? "준비 문구"}</p>}
        </>
      )}
    </section>
  );
}

function ExperimentView({ experiment }: { experiment: Experiment }) {
  const observation = experiment.decision?.observation ?? experiment.observation;
  const kind = experiment.decision?.kind ?? observation?.kind ?? "CONTINUE";
  const winner = experiment.decision?.winner ?? null;
  return (
    <div className="stack">
      <p className="note" style={{ margin: 0 }}>
        <span className={`pill ${kind === "WINNER_SIGNIFICANT" ? "mint" : kind === "CONTINUE" ? "sky" : ""}`}>{kindLabel[kind]}</span>{" "}
        실험 {experiment.id} · {formatDate(experiment.startedAt)}부터 모집 {experiment.recruitDays}일(~{formatDate(experiment.recruitUntil)})
        {winner && <> · 선택 <b>{winner}</b></>}
      </p>
      <div className="tbl-wrap">
        <table className="tbl">
          <thead><tr><th scope="col">변형</th><th scope="col">문구</th><th scope="col">배정</th><th scope="col">판정 표본</th><th scope="col">관측 중</th><th scope="col">전환</th><th scope="col">전환율</th></tr></thead>
          <tbody>
            {experiment.variants.map((v) => {
              const c = observation?.variants.find((row) => row.variant === v.variant);
              return (
                <tr key={v.variant}>
                  <th scope="row">{v.variant}{v.variant === experiment.defaultVariant ? " (기본)" : ""}</th>
                  <td>{v.preview}</td>
                  <td className="num">{c?.assignedCustomers ?? 0}</td>
                  <td className="num">{c?.closedCustomers ?? 0}</td>
                  <td className="num">{c?.observingCustomers ?? 0}</td>
                  <td className="num">{c?.conversions ?? 0}</td>
                  <td className="num">{percent(c?.conversionRate)}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <p className="note" style={{ margin: 0 }}>
        B가 A보다 나을 확률 {percent(observation?.winProbabilityB)} · 95% 구간 겹침 {percent(observation?.overlap)} · {reasonLabel[observation?.reason ?? ""] ?? "판정 이유 확인"}
      </p>
    </div>
  );
}

function StartForm({ templates, current, onStarted }: { templates: Record<string, string>; current: string; onStarted: () => Promise<void> }) {
  const options = Object.entries(templates).filter(([key]) => key !== current);
  const [variant, setVariant] = useState(options[0]?.[0] ?? "");
  const [days, setDays] = useState("14");
  const [reason, setReason] = useState("");
  const action = useAction();
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (await action.run(() => crm.startExperiment(variant, reason.trim(), Number(days)))) {
      setReason("");
      await onStarted();
    }
  }
  if (!options.length) return null;
  return (
    <form className="stack-form" onSubmit={submit} aria-label="문구 A/B 시작">
      <label className="field">B 문구<select value={variant} onChange={(e) => setVariant(e.target.value)}>
        {options.map(([key, text]) => <option key={key} value={key}>{text}</option>)}
      </select></label>
      <label className="field">모집 기간(일)<input type="number" min={1} max={90} required value={days} onChange={(e) => setDays(e.target.value)} /></label>
      <label className="field">사유<input required maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <button className="btn small primary" disabled={action.busy || !reason.trim() || !variant}>{action.busy ? "시작 중" : "실험 시작"}</button>
      <InlineProblem error={action.error} />
    </form>
  );
}
