"use client";

// 비회원 일반 문의(설계서 2부 7장, 4부 2장 "고객 문의 시작"): 바로 질문하고, 주문 얘기가 필요할 때만 본인 확인.
// 방문자 문의·주문 확인은 아직 서버에 연결 전이라 보내지 않는다. 넣은 글은 지우지 않는다. 주문 확인은 연동 전 FAKE만.
import { FormEvent, useState } from "react";

export default function VisitorPage() {
  const [subject, setSubject] = useState("");
  const [message, setMessage] = useState("");
  const [aboutOrder, setAboutOrder] = useState(false);
  const [tried, setTried] = useState(false);
  function submit(e: FormEvent) { e.preventDefault(); setTried(true); }

  return <main className="cs-page">
    <section className="cs-card">
      <img className="cs-mascot" src="/brand/fam_customer.webp" alt="" />
      <h1>궁금한 점을 바로 물어보세요</h1>
      <p>회원 가입 없이 문의할 수 있어요. 주문 이야기가 필요할 때만 주문 확인을 한 번 거쳐요.</p>
      <ol className="cs-steps" aria-label="문의 단계">
        <li className="on">문의 작성</li><li className={aboutOrder ? "on" : ""}>주문 확인(필요할 때만)</li><li>답변 받기</li>
      </ol>
      <form className="cs-form" onSubmit={submit}>
        <label>문의 제목<input required maxLength={160} value={subject} onChange={e => setSubject(e.target.value)} placeholder="예: 배송은 보통 얼마나 걸리나요?" /></label>
        <label>문의 내용<textarea required maxLength={4000} value={message} onChange={e => setMessage(e.target.value)} placeholder="궁금한 내용을 적어 주세요." /></label>
        <label style={{ display: "flex", alignItems: "center", gap: 8, fontWeight: 600 }}>
          <input type="checkbox" style={{ width: "auto" }} checked={aboutOrder} onChange={e => setAboutOrder(e.target.checked)} />제 주문에 대한 문의예요</label>
        {aboutOrder && <div className="cs-pending"><b>주문 확인 <span className="fake-pill">FAKE</span></b>
          실제 쇼핑몰 연동 전이라 주문 확인은 시험용(FAKE)으로만 돌아가요. 연락처나 확인 코드는 저장하지 않아요.</div>}
        <button className="cs-btn" type="submit">문의 남기기</button>
        {tried && <div className="cs-pending" role="status"><b>아직 문의를 보내지 않았어요</b>
          비회원 문의 접수는 아직 연결 전이에요. 적어 주신 내용은 이 화면에 그대로 남아 있어요.</div>}
      </form>
    </section>
  </main>;
}
