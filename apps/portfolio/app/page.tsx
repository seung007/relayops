// RelayOps 공개 포트폴리오 페이지. 정적 설명 페이지일 뿐 CRM이 여기서 돌지 않는다(로그인·상담·승인 버튼 없음).
// 화면 캡처와 수치는 합성 데이터 재현 환경에서 얻은 것이며, 출처 SHA를 함께 적는다.
import { site } from "@/content/site";

const flow = [
  { step: "고객 기록", text: "주문·상담·후기·반품·수신 동의를 고객 한 명에게 모읍니다. 원천 사건은 추가만 하고, 판단은 그때의 입력 경계로 고정합니다." },
  { step: "상태·관계 판단", text: "매일 생애 단계(신규·활성·주기 초과·이탈·복귀)와 관계 위험을 다시 계산하고, 판단 이유를 남깁니다. 정정하면 높은 판이 활성 결과가 됩니다." },
  { step: "직책별 업무", text: "CS 팀장·상담 담당자·마케팅 담당자·대표·운영 관리자·기획 담당자가 각자 허용된 업무만 봅니다. 돈과 권리를 바꾸는 일은 사람 승인 아래 둡니다." },
  { step: "반응·처리 결과", text: "회복 연락·재구매 안내(FAKE 발송), 고객 확인, 문의 연결을 기록하고 대조군과 견줘 관찰합니다. 표본이 모자라면 차이를 말하지 않습니다." },
  { step: "다음 판단·개선", text: "문의 비율과 대조군 비교로 문구·횟수 조정을 제안하고 마케팅 담당자가 결정합니다. 반복 문제는 개선 제안 → 다른 사람 승인 → 측정 → 보고로 이어집니다." },
];

const shots = [
  { src: "/shots/01-my-work-owner.webp", title: "내 업무", text: "직책마다 오늘 처리할 업무가 다르게 모입니다(대표)." },
  { src: "/shots/05-customers.webp", title: "고객", text: "고객을 찾아 단계·위험·타임라인을 봅니다. 고객 가치는 허용된 직책만 봅니다." },
  { src: "/shots/04-console-workbench.webp", title: "상담 작업대", text: "상담 목록은 쪽 단위로 읽고, 모델의 유형 제안은 참고용으로만 보입니다." },
  { src: "/shots/06-recovery.webp", title: "관계 회복", text: "관계 위험 근거로 회복 진입을 만들고, 확인 작업과 보상은 사람이 처리합니다." },
  { src: "/shots/08-flows-adjustment.webp", title: "메시지 흐름과 기준 조정", text: "소모품 재구매 흐름의 결과·문구 A/B·단계별 문의 비율, 그리고 기준 조정 제안과 결정." },
  { src: "/shots/02-performance-stage-transitions.webp", title: "성과", text: "흐름 결과와 회복 효과, 생애 단계 이동표(지난 단계 → 이번 단계)." },
  { src: "/shots/07-issues.webp", title: "반복 문제", text: "고객 의견에서 반복 문제를 찾고 개선 제안·승인·결과 보고로 잇습니다." },
  { src: "/shots/03-approvals-policy.webp", title: "승인함", text: "내가 낸 요청과 내가 결정할 일. 정책은 바뀌기 전후 원문을 나란히 봅니다." },
  { src: "/shots/09-settings-policy-ml.webp", title: "설정", text: "회사 정책(색인 최신/늦음 구분)과 합성 데모 전용 모델 제안 범위." },
];

const choices = [
  { title: "CRM이 중심, 상담은 첫 접점", why: "상담 처리 도구가 아니라 고객 한 명과의 관계를 관리합니다. 흐름은 문의가 아니라 고객 상태에서 출발하고, 상담은 신호·근거로 들어옵니다." },
  { title: "원장이 AI보다 먼저", why: "판단·발송·승인은 Java 원장이 정하고, Python의 분류·검색 결과는 입력일 뿐입니다. AI가 실패하면 사람 경로로 넘어갑니다." },
  { title: "입력 고정과 같은 실행으로 재개", why: "하루 실행은 기준 시각·원천 사건 경계·설정 복사본을 처음에 고정하고, 실행권(lease)을 잃은 실행자는 더 쓰지 못합니다. 끊기면 같은 실행의 새 시도로 이어 갑니다." },
  { title: "회사별 정책 색인 판", why: "정책은 승인·시행된 판만 회사별로 색인하고, 새 판은 검사 뒤 직전 판과 비교해 한 번에 바꿉니다. 실패하면 사용 중 판을 그대로 둡니다." },
  { title: "모델은 그림자에서 시작", why: "상담 유형 모델은 기록만 하는 그림자 단계가 기본입니다. 직원 화면 제안은 합성 데모 회사에서만, 저장된 평가값과 함께 켭니다." },
];

const results = [
  { what: "강제 종료 뒤 재개(정정 26일치)", value: "3일째 Java SIGKILL → 재기동 → 실행권 만료 뒤 같은 정정 재개, 26일 모두 1번 성공·결과 중복 0", env: `합성 재현, 고객 3,002명, ${site.crmSha}` },
  { what: "강제 종료 뒤 재개(하루 흐름 평가)", value: "100명 처리 뒤 SIGKILL → 같은 run이 고객 102 다음부터 끝까지, 진입 2,753·중복 0", env: `합성 재현, ${site.crmSha}` },
  { what: "AI 서버 장애 격리", value: "Python 정지 중 업무 조회 200, 정책 검색은 503(사람 확인 안내), 사용 중 색인 판 유지", env: `합성 재현, ${site.crmSha}` },
  { what: "전체 서비스 복원", value: "별도 환경에 DB 복원 → 행 수 일치, 모델 해시 통과, 정책 색인 다시 만들기 뒤 검색·대표 업무 정상", env: `로컬 재현(실제 서버 밖 저장소 복원은 미실행), ${site.crmSha}` },
  { what: "상담 목록 큐별 수 SQL", value: "400~421ms → 116~136ms (DB 시간)", env: `고객 10만 명 합성 자료, ${site.crmSha}` },
  { what: "상담 목록 첫 쪽 HTTP", value: "초당 2건: p95 434ms → 123ms, 초당 10건: 바꾸기 전은 밀려 2,015건 실패 → 바꾼 뒤 p95 122ms·오류 0 (상담 목록만 잼)", env: `고객 10만 명 합성 자료 사본, 세션 20·600초, ${site.crmSha}` },
  { what: "상담 유형 모델(합성 시험 1,120건)", value: "전체 정확도 0.567, macro-F1 0.4803. 문턱 이상만 제안: 93건(8.3%) 중 정확도 0.9462", env: "합성 데이터 평가. 실제 상담 성능이 아님" },
  { what: "백엔드 자동 시험", value: "95개 묶음 611건 실패 0", env: `${site.crmSha}` },
];

export default function Home() {
  return (
    <main className="wrap">
      <header className="hero">
        <div className="brand"><img src="/brand/hero_mascot.webp" alt="" />RelayOps</div>
        <h1>이커머스 팀이 고객과의 관계를<br />고객 단위로 관리하는 B2B SaaS CRM</h1>
        <p className="lead">고객 한 명의 기록으로 관계의 변화를 알아채고, 직책별로 맞게 움직이고, 그 결과로 다음 기준을 고칩니다.</p>
        <p className="notice" role="note">
          이 페이지는 프로젝트 설명용 정적 페이지입니다. CRM(Java·PostgreSQL·Python·관측 도구)은 여기서 실행되지 않으며, 화면과 수치는 모두
          <b> 합성 데이터 재현 환경</b>에서 얻은 것입니다. 실제 고객·실제 발송·실제 클라우드 운영 실적은 없습니다.
        </p>
        <nav className="links" aria-label="자료">
          {site.pdf && <a className="btn" href={site.pdf.href}>{site.pdf.label}</a>}
          {site.github.public && <a className="btn ghost" href={site.github.url}>GitHub</a>}
          <a className="btn ghost" href="#flow">흐름 보기</a>
        </nav>
      </header>

      <section aria-labelledby="problem">
        <h2 id="problem">누구의 어떤 문제인가</h2>
        <div className="grid2">
          <div className="card"><h3>대상</h3><p>적은 인원으로 운영하는 이커머스 팀: 대표, CS 팀장, 상담 담당자, 마케팅 담당자, 상품·서비스 기획 담당자, 운영 관리자.</p></div>
          <div className="card"><h3>문제</h3><p>주문·메시지·후기·반품·상담 기록이 도구마다 흩어져 있어 고객 한 명과의 관계가 지금 어떤지 알기 어렵습니다. 그래서 다시 살 때를 놓치고, 불만이 남은 고객에게도 같은 말을 보내며, 한 일의 결과가 다음 판단으로 돌아오지 않습니다.</p></div>
        </div>
      </section>

      <section id="flow" aria-labelledby="flow-title">
        <h2 id="flow-title">고객 기록에서 다음 개선까지</h2>
        <ol className="flow">
          {flow.map((f, i) => <li key={f.step} className="card"><span className="num">{i + 1}</span><h3>{f.step}</h3><p>{f.text}</p></li>)}
        </ol>
      </section>

      <section aria-labelledby="screens">
        <h2 id="screens">실제 구현 화면</h2>
        <p className="sub">합성 데이터 · 로컬 재현 환경에서 실제 로그인한 직책별 화면 캡처(CRM {site.captureSha}). 발송은 FAKE입니다.</p>
        <div className="shots">
          {shots.map((s) => (
            <figure key={s.src} className="card shot">
              <img src={s.src} alt={`${s.title} 화면(합성 데이터)`} loading="lazy" />
              <figcaption><b>{s.title}</b> {s.text}</figcaption>
            </figure>
          ))}
          <figure className="card shot mobile">
            <img src="/shots/10-customer-visitor-mobile.webp" alt="고객 방문자 문의 화면(합성 데이터)" loading="lazy" />
            <figcaption><b>고객 문의(모바일)</b> 회원 가입 없이 문의하고, 주문 얘기가 필요할 때만 FAKE 주문 확인을 거칩니다.</figcaption>
          </figure>
        </div>
      </section>

      {site.video && (
        <section aria-labelledby="video">
          <h2 id="video">시연 영상</h2>
          <video className="card video" controls preload="metadata" poster={site.video.poster}>
            <source src={site.video.src} type="video/mp4" />
            {site.video.captions && <track kind="captions" srcLang="ko" label="한국어" src={site.video.captions} default />}
          </video>
          <p className="sub">{site.video.label}</p>
        </section>
      )}

      <section aria-labelledby="choices">
        <h2 id="choices">핵심 설계 선택</h2>
        <div className="grid3">
          {choices.map((c) => <div key={c.title} className="card"><h3>{c.title}</h3><p>{c.why}</p></div>)}
        </div>
      </section>

      <section aria-labelledby="infra">
        <h2 id="infra">구성과 검증</h2>
        {site.infra && <img className="card infra" src={site.infra.src} alt={site.infra.alt} />}
        <div className="grid2">
          <div className="card">
            <h3>실행·확인한 범위</h3>
            <ul>
              <li>Next.js 화면 2개(직원·고객) → Java/Spring Boot 원장 → Python/FastAPI(분류·정책 검색), PostgreSQL, Caddy 입구를 Docker Compose로 재현</li>
              <li>GitHub Actions CI, 지정 SHA 수동 릴리스·이미지 digest 기록(구성·시험)</li>
              <li>관측 묶음(Prometheus·Grafana·Loki·Zipkin 등)으로 지표·로그·추적·알림 발화/해소 확인</li>
            </ul>
          </div>
          <div className="card">
            <h3>설계만 하고 실행하지 않은 범위</h3>
            <ul>
              <li>실제 클라우드 서버(무료 VM 배치안)·공개 HTTPS·ARM 실기 운영</li>
              <li>실제 서버 밖 저장소 백업에서 꺼낸 복원(로컬 모사까지만)</li>
              <li>실제 쇼핑몰·메시징·결제 연동, 실제 고객 데이터</li>
              <li>이 공개 페이지(Vercel)는 설명 페이지만 올린 것이며 CRM 운영 환경이 아님</li>
            </ul>
          </div>
        </div>
        <div className="card table">
          <table>
            <thead><tr><th scope="col">확인한 것</th><th scope="col">결과</th><th scope="col">환경·코드</th></tr></thead>
            <tbody>{results.map((r) => <tr key={r.what}><th scope="row">{r.what}</th><td>{r.value}</td><td>{r.env}</td></tr>)}</tbody>
          </table>
        </div>
        <p className="sub">한계: 합성 데이터 결과이며 실제 운영 성과가 아닙니다. 상담 목록 HTTP는 그 요청만 따로 쟀고, 다섯 가지 조회를 섞으며 상태 계산을 함께 돌린 원래 조건으로는 다시 재지 않았습니다. 모델 제안 정확도 0.9462는 문턱을 넘은 8.3%에 대한 값이고 전체 정확도는 0.567입니다.</p>
      </section>

      <footer className="foot">
        <p>RelayOps 개인 포트폴리오 프로젝트 · 합성 데이터 · 마스코트 그림: AI 생성 이미지 · 글꼴 SUIT(SIL OFL)</p>
      </footer>
    </main>
  );
}
