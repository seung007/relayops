// 후속 시연 녹화(무음): 브라우저 과업으로 확인한 장면만. 장면 시작 시각으로 자막(SRT)을 만든다. 합성 데이터·FAKE 실행.
const { chromium } = require('playwright');
const fs = require('fs');
const out = process.argv[2]; // 영상·자막을 남길 폴더
const [eulEntry, byeongConversation, issue, attempt, gapCustomer] = process.argv.slice(3);
(async () => {
  const browser = await chromium.launch();
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, recordVideo: { dir: out, size: { width: 1280, height: 800 } } });
  const page = await context.newPage();
  const answers = [];
  page.on('dialog', (d) => d.accept(answers.shift() ?? ''));
  const start = Date.now();
  const marks = [];
  const mark = (text) => marks.push({ at: (Date.now() - start) / 1000, text });
  const pause = (ms) => page.waitForTimeout(ms);
  async function loginAs(email, label) {
    await page.goto('http://127.0.0.1:13000/crm');
    mark(`${label} 로그인 (합성 계정)`);
    await page.fill('input[name=email]', email);
    await page.fill('input[name=password]', 'f0-synthetic-Passw0rd!');
    await pause(600);
    await page.click('button:has-text("로그인")');
    await page.waitForSelector('text=/이 역할이 쓸 수 있는 기능|회사 선택/');
    if (await page.locator('h2:has-text("회사 선택")').count()) {
      await page.click('button:has-text("F0 시험 회사 A")');
      await page.waitForSelector('text=이 역할이 쓸 수 있는 기능');
    }
    await pause(1200);
  }
  async function logout() {
    await page.click('button:has-text("로그아웃")');
    await page.waitForSelector('input[name=email]');
  }
  const scroll = (selector) => page.locator(selector).first().scrollIntoViewIfNeeded();

  await loginAs('f0-marketer@f0.relayops.test', '마케팅 담당자');
  await scroll('h2:has-text("하루 실행")');
  mark('재구매 흐름 실행 → 오늘 고객 상태 계산 전이라 막힘');
  await page.click('button:has-text("재구매 흐름 평가 실행")');
  await page.waitForSelector('section:has(h2:has-text("하루 실행")) [role=alert]');
  await pause(3500);
  await logout();

  await loginAs('f0-admin@f0.relayops.test', '운영 관리자');
  async function lookupState(expected) {
    await page.fill('section input[placeholder="고객 번호"]', gapCustomer);
    await page.click('button:has-text("고객 보기")');
    await page.waitForSelector(`text=${expected}`);
    await scroll('section:has(input[placeholder="고객 번호"]) article');
  }
  mark('고객 상태 조회 → 오늘 발행된 결과가 아직 없음(조회 때 계산하지 않음)');
  await lookupState('아직 발행된 상태 결과가 없어요');
  await pause(3500);
  await scroll('h2:has-text("하루 실행")');
  mark('오늘 회사 전체 고객 상태 계산(정기 발행) → 성공');
  await page.click('button:has-text("오늘 상태 계산")');
  await page.waitForSelector('section:has(h2:has-text("하루 실행")) >> text=SUCCEEDED');
  await pause(3500);
  mark('다시 조회 → 오늘 정기 실행 결과, 기준일·기준 시각·실행 번호');
  await lookupState('생애 단계');
  await pause(4000);
  await logout();

  await loginAs('f0-marketer@f0.relayops.test', '마케팅 담당자');
  await scroll('h2:has-text("하루 실행")');
  mark('상태 계산이 끝난 뒤 재구매 흐름 실행 → 성공');
  await page.click('button:has-text("재구매 흐름 평가 실행")');
  await page.waitForSelector('section:has(h2:has-text("하루 실행")) >> text=SUCCEEDED');
  await pause(3000);
  await logout();

  await loginAs('f0-manager@f0.relayops.test', 'CS 팀장');
  await scroll('h2:has-text("하루 실행")');
  mark('하루 실행: 회사 전체 회복 평가(같은 날 두 번째는 건너뜀)');
  await page.click('button:has-text("회복 평가 실행")');
  await page.waitForSelector('text=기준일');
  await pause(3000);
  await scroll('h2:has-text("CS 팀 확인 작업")');
  mark('대기 기한까지 처리 준비가 안 된 고객 → CS 팀 확인 작업');
  await page.click('button:has-text("대기열")');
  await page.waitForSelector('button:has-text("가져가기")');
  await pause(3000);
  await logout();

  await loginAs('f0-agent@f0.relayops.test', '상담 담당자');
  await page.click('button:has-text("대기열")');
  await page.click('button:has-text("가져가기")');
  await page.click('button:has-text("내 작업")');
  await page.waitForSelector('button:has-text("보상 요청")');
  mark('작업을 가져가 보상(쿠폰 5,000원)을 요청 — 승인 전 실행 0');
  answers.push('5000', '고객 불편 사과 쿠폰');
  await page.click('button:has-text("보상 요청")');
  await page.waitForSelector('text=승인 대기');
  await scroll('h2:has-text("회복 보상 요청")');
  await pause(3500);
  await logout();

  await loginAs('f0-manager@f0.relayops.test', 'CS 팀장');
  await scroll('h2:has-text("회복 보상 요청")');
  mark('팀장 승인 시도 → 대표가 위임 한도를 정하지 않아 대기');
  answers.push('승인합니다');
  await page.locator('section:has(h2:has-text("회복 보상 요청")) button:has-text("승인")').first().click();
  await page.waitForSelector('section:has(h2:has-text("회복 보상 요청")) [role=alert]');
  await pause(4000);
  await logout();

  await loginAs('f0-owner@f0.relayops.test', '대표');
  await scroll('h2:has-text("회복 보상 요청")');
  mark('대표가 팀장 위임 한도 10,000원을 정함(합성 값)');
  answers.push('10000', '합성 시험 한도');
  await page.click('button:has-text("위임 한도 정하기")');
  await page.waitForSelector('text=10,000원');
  await pause(3000);
  await logout();

  await loginAs('f0-manager@f0.relayops.test', 'CS 팀장');
  await scroll('h2:has-text("회복 보상 요청")');
  mark('한도 안 승인 → FAKE 실행 한 번(실제 쿠폰 없음)');
  answers.push('승인합니다');
  await page.locator('section:has(h2:has-text("회복 보상 요청")) button:has-text("승인")').first().click();
  await page.waitForSelector('text=실행됨(FAKE)');
  await pause(3500);
  // 개선 계보 장면 준비(화면 밖 API): 메시지 연결 → 반복 문제 근거 → 확정
  await page.evaluate(async ({ byeongConversation, issue, attempt }) => {
    const call = async (path, body) => {
      const csrf = (await (await fetch('/backend/console/auth/csrf')).json()).token;
      await fetch(`/backend/console${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf }, body: JSON.stringify(body) });
    };
    await call(`/conversations/${byeongConversation}/message-link`, { messageAttemptId: attempt, reason: '1차 안내 뒤 남은 양 문의' });
    await call(`/crm/issues/${issue}/inquiry-links`, { conversationId: byeongConversation, reason: '같은 원인' });
    await call(`/crm/issues/${issue}/decision`, { decision: 'CONFIRMED', decidedAsOf: new Date().toISOString() });
  }, { byeongConversation, issue, attempt });
  await scroll('h2:has-text("개선 계보")');
  mark('흐름 메시지 뒤 문의 → 반복 문제(확정) → 개선 과제로 이어지는 계보');
  await page.fill('section:has(h2:has-text("개선 계보")) input', byeongConversation);
  await page.click('button:has-text("따라가기")');
  await page.waitForSelector('text=결과 기록');
  await pause(4000);
  await logout();

  await page.goto(`http://127.0.0.1:13001/recoveries/${eulEntry}#token=fu-e2e-token-eul-0001`);
  mark('고객: FAKE 회복 메시지의 링크로 열기 — 토큰은 주소에서 바로 지움, 열기만으로는 기록 없음');
  await page.waitForSelector('text=최근 문의');
  await pause(3500);
  mark('고객이 직접 눌러야 확인이 한 번 기록됨');
  await page.click('button:has-text("해결됐어요")');
  await page.waitForSelector('text=확인해 주셔서');
  await pause(3500);
  mark('끝');
  await pause(800);
  const video = page.video();
  await context.close();
  await browser.close();
  fs.renameSync(await video.path(), `${out}/crm-followup.webm`);
  const ts = (s) => { const ms = Math.round(s * 1000); const h = String(Math.floor(ms / 3600000)).padStart(2, '0');
    const m = String(Math.floor(ms / 60000) % 60).padStart(2, '0'); const sec = String(Math.floor(ms / 1000) % 60).padStart(2, '0');
    return `${h}:${m}:${sec},${String(ms % 1000).padStart(3, '0')}`; };
  fs.writeFileSync(`${out}/crm-followup.srt`, marks.slice(0, -1).map((m, i) => `${i + 1}\n${ts(m.at)} --> ${ts(marks[i + 1].at)}\n${m.text}\n`).join('\n'));
  console.log(JSON.stringify(marks));
})().catch((e) => { console.error(e); process.exit(1); });
