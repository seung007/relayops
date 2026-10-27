"use client";

// 흐름·회복 결과 카드. 메시지 흐름·관계 회복·성과 화면이 함께 쓴다. 데이터 종류(FAKE)와 비교군을 함께 보인다.
import { crm } from "@/lib/crm-api";
import { ComparisonNote, pct } from "@/lib/crm-ui";
import { AsOfBar } from "@/lib/shell";
import { Loading, Problem } from "@/lib/states";
import { useLoad } from "@/lib/use-load";

export function FlowResultsCard() {
  const results = useLoad(() => crm.flowResults(), []);
  return (
    <section className="card tint-mint rise">
      <div className="card-head"><h2>흐름 결과</h2><span className="pill dev">FAKE 발송</span></div>
      {results.loading && !results.data ? <Loading lines={3} /> : results.error ? <Problem error={results.error} retry={results.reload} /> : results.data && (
        <>
          <AsOfBar asOf={results.data.asOfAt} note={`지표: ${results.data.metric}`} />
          <div className="tbl-wrap">
            <table className="tbl">
              <thead><tr><th scope="col">군</th><th scope="col">배정</th><th scope="col">창 닫힘</th><th scope="col">관찰 중</th><th scope="col">같은 상품 재구매</th><th scope="col">비율</th></tr></thead>
              <tbody>
                {(["TREATMENT", "CONTROL"] as const).map((group) => {
                  const row = results.data!.groups[group];
                  return <tr key={group}><th scope="row">{group === "TREATMENT" ? "흐름 받음" : "비교군"}</th><td className="num">{row.assigned}</td>
                    <td className="num">{row.closed}</td><td className="num">{row.observing}</td><td className="num">{row.target}</td><td className="num">{pct(row.targetRate)}</td></tr>;
                })}
              </tbody>
            </table>
          </div>
          <ComparisonNote comparison={results.data.comparison} />
          <h3 className="sub-head">단계별 메시지 뒤 문의</h3>
          {results.data.inquiryRates.length === 0 ? <p className="note">아직 접수된 메시지가 없어요.</p> : (
            <ul className="rule-list">
              {results.data.inquiryRates.map((row) => (
                <li key={row.step}><span className="pill sky">{row.step}차</span>접수 {row.acceptedCustomers}명 중 {row.inquiredCustomers}명 문의({pct(row.inquiryRate)}) · 연결된 상담 {row.linkedConversations}건</li>
              ))}
            </ul>
          )}
          <p className="note muted">문의는 불만과 같지 않아요. 직원이 확인해 이은 상담만 반복 문제의 근거가 돼요.</p>
        </>
      )}
    </section>
  );
}

export function RecoveryResultsCard() {
  const results = useLoad(() => crm.recoveryResults(), []);
  return (
    <section className="card tint-rose rise">
      <div className="card-head"><h2>회복 메시지 추가 효과</h2><span className="pill dev">FAKE</span></div>
      {results.loading && !results.data ? <Loading lines={2} /> : results.error ? <Problem error={results.error} retry={results.reload} /> : results.data && (
        <>
          <AsOfBar asOf={results.data.asOfAt} note="고객 진입 뒤 37일 창" />
          <div className="tbl-wrap"><table className="tbl">
            <thead><tr><th scope="col">군</th><th scope="col">배정</th><th scope="col">끝남</th><th scope="col">확인</th><th scope="col">재구매</th></tr></thead>
            <tbody>
              {(["TREATMENT", "CONTROL"] as const).map((group) => (
                <tr key={group}><th scope="row">{group === "TREATMENT" ? "메시지 받음" : "비교군"}</th>
                  <td className="num">{results.data!.groups[group].assigned}</td><td className="num">{results.data!.groups[group].closed}</td>
                  <td className="num">{results.data!.groups[group].confirmed}</td><td className="num">{results.data!.groups[group].repurchased}</td></tr>
              ))}
            </tbody>
          </table></div>
          <ComparisonNote comparison={results.data.confirmationRateDifference} />
        </>
      )}
    </section>
  );
}
