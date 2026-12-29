// 웹 첫 화면(메인 홈 확정안, 2026-10-27 사용자 확정): 제목·부제 B·도입 문의·소개서 받기.
// 제목·부제 문구는 ADR-062의 고정 정의에 맞춰 바꿨다. 화면 구성은 확정안 그대로다.
// 기능을 넣지 않는다. 도입 문의·소개서 받기는 받을 곳이 정해지지 않아 이 판에서는 안내만 한다.
import Link from "next/link";

export default function WelcomePage() {
  return <div className="landing aurora-bg">
    <nav className="lp-nav" aria-label="사이트 메뉴">
      <Link className="lp-wm" href="/welcome"><img src="/brand/hero_mascot.webp" alt="" />RelayOps</Link>
      <div className="lp-links"><a href="#product">제품</a><a href="#price">요금</a><a href="#help">고객 지원</a></div>
      <Link className="lp-login" href="/login">로그인</Link>
      <a className="lp-btn small" href="#contact" aria-describedby="contact-note">도입 문의</a>
    </nav>
    <main className="lp-hero">
      <h1>이커머스 고객 문의 분류·응대 자동화<br />RelayOps</h1>
      <p>AI가 맞힐 수 있는 문의는 AI 단계에서 끝내고, 나머지는 넘긴 사유와 요약을 붙여 상담사에게 넘겨 처음부터 다시 묻지 않게 합니다.</p>
      <div className="lp-cta" id="contact">
        <a className="lp-btn" href="#contact">도입 문의</a>
        <a className="lp-btn ghost" href="#contact">소개서 받기</a>
      </div>
      <p className="lp-note" id="contact-note">도입 문의와 소개서를 받을 곳은 아직 정해지지 않았어요(연결 전).</p>
      <div className="lp-family" aria-label="RelayOps 마스코트 가족">
        <img src="/brand/fam_owner.webp" alt="태블릿을 든 살구색 마스코트" />
        <img src="/brand/fam_marketer.webp" alt="메가폰을 든 민트색 마스코트" />
        <img src="/brand/fam_agent.webp" alt="헤드셋을 쓴 보라색 마스코트" />
        <img src="/brand/fam_lead.webp" alt="체크 목록을 든 하늘색 마스코트" />
        <img src="/brand/fam_customer.webp" alt="택배 상자를 든 노란색 마스코트" />
      </div>
      <p className="lp-ai">마스코트 그림: AI 생성 이미지</p>
    </main>
  </div>;
}
