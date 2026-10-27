// 후속 ⑥ 브라우저 과업: /crm(직원) + 고객 확인 화면. 합성 DB·FAKE 실행·로컬 Python만. 결과는 walk.txt·캡처로 남긴다.
const { chromium } = require('playwright');
const out = process.argv[2]; // 캡처를 남길 폴더
const STAFF = 'http://127.0.0.1:13000';
const CUSTOMER = 'http://127.0.0.1:13001';
const PASSWORD = 'f0-synthetic-Passw0rd!';
const ids = { eulEntry: process.argv[3], byeongConversation: process.argv[4], issue: process.argv[5], attempt: process.argv[6], gapCustomer: process.argv[7] };
const log = [];
const fail = [];
const check = (ok, what) => { log.push(`${ok ? 'OK ' : 'NG '} ${what}`); if (!ok) fail.push(what); };
const text = async (page) => (await page.locator('main').innerText()).replace(/\s+/g, ' ');

(async () => {
  const browser = await chromium.launch();
  const sessions = {};
  async function open(name, email, answers = []) {
    const context = await browser.newContext({ viewport: { width: 1280, height: 1000 } });
    const page = await context.newPage();
    page.on('console', (m) => { if (m.type() === 'error') log.push(`[console ${name}] ${m.text()}`); });
    page.on('dialog', (d) => d.accept(page._answers.shift() ?? ''));
    page._answers = answers;
    await page.goto(`${STAFF}/crm`);
    if (email) {
      await page.fill('input[name=email]', email);
      await page.fill('input[name=password]', PASSWORD);
      await page.click('button:has-text("로그인")');
      await page.waitForSelector('text=/이 역할이 쓸 수 있는 기능|회사 선택/', { timeout: 20000 });
      if (await page.locator('h2:has-text("회사 선택")').count()) {
        await page.click('button:has-text("F0 시험 회사 A")');
        await page.waitForSelector('text=이 역할이 쓸 수 있는 기능', { timeout: 20000 });
      }
    }
    sessions[name] = page;
    return page;
  }
  async function api(page, method, path, body) {
    return page.evaluate(async ({ method, path, body }) => {
      const csrf = (await (await fetch('/backend/console/auth/csrf')).json()).token;
      const r = await fetch(`/backend/console${path}`, { method, headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf }, body: body ? JSON.stringify(body) : undefined });
      return { status: r.status, body: await r.json().catch(() => null) };
    }, { method, path, body });
  }

  // 1. 로그인 실패 오류
  const anon = await open('anon', null);
  await anon.fill('input[name=email]', 'f0-owner@f0.relayops.test');
  await anon.fill('input[name=password]', 'wrong-password');
  await anon.click('button:has-text("로그인")');
  await anon.waitForSelector('main [role=alert]', { timeout: 10000 });
  const loginError = await anon.locator('main [role=alert]').first().innerText();
  log.push('[login error] ' + loginError);
  check(loginError.trim().length > 0, '잘못된 비밀번호 → 오류 문구');

  // 1-1. 재구매 흐름은 오늘 상태 계산 뒤에만: 마케팅 담당자 실행 → 막힘, 운영 관리자 상태 계산 → 마케팅 담당자 실행 → 성공
  const marketer = await open('marketer', 'f0-marketer@f0.relayops.test');
  await marketer.click('button:has-text("재구매 흐름 평가 실행")');
  await marketer.waitForSelector('section:has(h2:has-text("하루 실행")) [role=alert]', { timeout: 20000 });
  const flowBlocked = await marketer.locator('section:has(h2:has-text("하루 실행")) [role=alert]').innerText();
  log.push('[marketer flow before state] ' + flowBlocked);
  check(flowBlocked.includes('STATE_RUN_NOT_READY'), '오늘 상태 계산 전 재구매 흐름 실행 막힘');
  const adminPage = await open('admin', 'f0-admin@f0.relayops.test');
  // 1-0. 상태 조회는 발행된 결과만: 계산 전에는 "발행된 결과 없음", 계산 뒤에는 오늘 정기 실행 결과와 기준일·실행 번호
  async function lookupState(page, customerId, expected) {
    await page.fill('section input[placeholder="고객 번호"]', customerId);
    await page.click('button:has-text("고객 보기")');
    await page.waitForSelector(`text=${expected}`, { timeout: 20000 });
    return (await page.locator('section:has(input[placeholder="고객 번호"]) article').first().innerText()).replace(/\s+/g, ' ');
  }
  const unpublished = await lookupState(adminPage, ids.gapCustomer, '아직 발행된 상태 결과가 없어요');
  log.push('[admin state before run] ' + unpublished);
  check(unpublished.includes('시작 전') && !unpublished.includes('생애 단계'), '상태 계산 전 조회: 발행 결과 없음·계산 시작 전, 단계 값 없음');
  await adminPage.click('button:has-text("오늘 상태 계산")');
  await adminPage.waitForSelector('section:has(h2:has-text("하루 실행")) >> text=SUCCEEDED', { timeout: 30000 });
  log.push('[admin state run] ' + (await adminPage.locator('section:has(h2:has-text("하루 실행"))').innerText()).replace(/\s+/g, ' '));
  check(true, '운영 관리자 오늘 상태 계산 성공');
  const published = await lookupState(adminPage, ids.gapCustomer, '생애 단계');
  log.push('[admin state after run] ' + published);
  check(published.includes('(정기)') && published.includes('기준일 ') && published.includes('실행 '), '상태 계산 뒤 조회: 정기 실행 결과·기준일·실행 번호 표시');
  await adminPage.screenshot({ path: `${out}/fu-admin-state-run.png`, fullPage: true });
  await marketer.click('button:has-text("재구매 흐름 평가 실행")');
  await marketer.waitForSelector('section:has(h2:has-text("하루 실행")) >> text=SUCCEEDED', { timeout: 30000 });
  check(true, '상태 계산 뒤 재구매 흐름 실행 성공');
  await adminPage.click('button:has-text("오늘 상태 계산")');
  await adminPage.waitForSelector('text=오늘 이미 끝남', { timeout: 30000 });
  check(true, '같은 날 두 번째 상태 계산은 이미 끝남');

  // 2. 상담 담당자: 빈 내 작업, 권한 범위 기능 목록
  const agent = await open('agent', 'f0-agent@f0.relayops.test', ['5000', '고객 불편 사과 쿠폰']);
  await agent.waitForSelector('text=작업이 없어요', { timeout: 20000 });
  check(true, '상담 담당자 내 작업 빈 결과 표시');
  check(!(await text(agent)).includes('COMPENSATION_DECIDE'), '상담 담당자에게 보상 승인 기능 없음');

  // 3. 팀장: 하루 실행 → 확인 작업 생성, 같은 날 두 번째는 건너뜀
  const manager = await open('manager', 'f0-manager@f0.relayops.test', ['승인합니다', '승인합니다']);
  await manager.click('button:has-text("회복 평가 실행")');
  await manager.waitForSelector('text=기준일', { timeout: 30000 });
  log.push('[manager run] ' + (await manager.locator('section:has(h2:has-text("하루 실행"))').innerText()).replace(/\s+/g, ' '));
  await manager.click('button:has-text("회복 평가 실행")');
  await manager.waitForSelector('text=오늘 이미 끝남', { timeout: 30000 });
  check(true, '같은 날 두 번째 하루 실행은 이미 끝남');
  await manager.screenshot({ path: `${out}/fu-manager-run.png`, fullPage: true });

  // 4. 동시 가져가기: 팀장이 대기열을 열어 둔 사이 상담 담당자가 먼저 가져감 → 팀장 쪽 409 문구
  await manager.click('button:has-text("대기열")');
  await manager.waitForSelector('button:has-text("가져가기")', { timeout: 20000 });
  await agent.click('button:has-text("대기열")');
  await agent.waitForSelector('button:has-text("가져가기")', { timeout: 20000 });
  await agent.click('button:has-text("가져가기")');
  await agent.waitForTimeout(800);
  await manager.click('button:has-text("가져가기")');
  await manager.waitForSelector('main section [role=alert]', { timeout: 10000 });
  log.push('[manager stale claim] ' + await manager.locator('main section [role=alert]').first().innerText());
  check(true, '동시 가져가기 → 늦은 쪽 오류 문구');

  // 5. 상담 담당자: 내 작업 → 보상 요청(쿠폰 5,000원)
  await agent.click('button:has-text("내 작업")');
  await agent.waitForSelector('button:has-text("보상 요청")', { timeout: 20000 });
  await agent.click('button:has-text("보상 요청")');
  await agent.waitForSelector('text=승인 대기', { timeout: 20000 });
  check(true, '상담 담당자 보상 요청 → 승인 대기');
  await agent.screenshot({ path: `${out}/fu-agent-compensation.png`, fullPage: true });

  // 6. 팀장 승인 → 한도 미설정 거절, 대표가 한도를 정한 뒤 승인 → FAKE 실행
  await manager.reload();
  await manager.waitForSelector('button:has-text("승인")', { timeout: 20000 });
  await manager.locator('section:has(h2:has-text("회복 보상 요청")) button:has-text("승인")').first().click();
  await manager.waitForSelector('text=위임 한도', { timeout: 20000 });
  const unset = await manager.locator('section:has(h2:has-text("회복 보상 요청")) [role=alert]').innerText();
  log.push('[manager approve without limit] ' + unset);
  check(unset.includes('COMPENSATION_LIMIT_NOT_CONFIGURED'), '위임 한도 미설정 → 팀장 승인 거절');
  const owner = await open('owner', 'f0-owner@f0.relayops.test', ['10000', '합성 시험 한도']);
  await owner.click('button:has-text("위임 한도 정하기")');
  await owner.waitForSelector('text=10,000원', { timeout: 20000 });
  check(true, '대표 위임 한도 10,000원 설정');
  await manager.reload();
  await manager.waitForSelector('section:has(h2:has-text("회복 보상 요청")) button:has-text("승인")', { timeout: 20000 });
  await manager.locator('section:has(h2:has-text("회복 보상 요청")) button:has-text("승인")').first().click();
  await manager.waitForSelector('text=실행됨(FAKE)', { timeout: 20000 });
  check(true, '한도 안 승인 → 실행됨(FAKE)');
  await manager.screenshot({ path: `${out}/fu-manager-compensation.png`, fullPage: true });

  // 7. 상담 담당자: 상담 유형 직접 확정(그림자 단계라 제안 없음)
  await agent.fill('section:has(h2:has-text("상담 유형 확인")) input', ids.byeongConversation);
  await agent.click('section:has(h2:has-text("상담 유형 확인")) button:has-text("보기")');
  await agent.waitForSelector('text=모델 제안이 없어요', { timeout: 20000 });
  await agent.selectOption('section:has(h2:has-text("상담 유형 확인")) select', 'A1');
  await agent.click('button:has-text("확정")');
  await agent.waitForSelector('text=마지막 확정', { timeout: 20000 });
  check((await text(agent)).includes('직접 지정'), '상담 유형 직접 확정 기록');
  await agent.screenshot({ path: `${out}/fu-agent-type.png`, fullPage: true });

  // 8. 개선 계보: 팀장이 메시지 연결·반복 문제 근거·확정, 기획 담당자가 제안·승인 요청, 대표 승인(API, 화면은 계보 보기)
  let r = await api(manager, 'POST', `/conversations/${ids.byeongConversation}/message-link`, { messageAttemptId: ids.attempt, reason: '1차 안내 뒤 남은 양 문의' });
  check(r.status === 200, `팀장 메시지 연결 ${r.status}`);
  r = await api(manager, 'POST', `/crm/issues/${ids.issue}/inquiry-links`, { conversationId: ids.byeongConversation, reason: '같은 원인' });
  check(r.status === 201, `반복 문제 근거로 잇기 ${r.status}`);
  r = await api(manager, 'POST', `/crm/issues/${ids.issue}/decision`, { decision: 'CONFIRMED', decidedAsOf: new Date().toISOString() });
  check(r.status === 200, `반복 문제 확정 ${r.status}`);
  const planner = await open('planner', 'f0-planner@f0.relayops.test');
  r = await api(planner, 'POST', `/crm/issues/${ids.issue}/proposals`, { problem: '1차 안내 뒤 남은 양 문의 반복', scope: '1차 안내', rootCauseHypothesis: '주기 기준이 짧음',
    proposedAction: '남은 양 확인 문장 추가', ltvDrivers: ['RETENTION'], businessImpactHypothesis: '불필요한 문의 감소', metricCode: 'ISSUE_SOURCES_PER_1000_ORDERS' });
  check(r.status === 201, `기획 담당자 제안 ${r.status}`);
  const proposal = r.body && (r.body.proposalId ?? r.body.id);
  r = await api(planner, 'POST', `/crm/proposals/${proposal}/approval-requests`);
  check(r.status === 200, `승인 요청 ${r.status}`);
  const asOf = new Date(Date.now() - 1000 * 60);
  r = await api(owner, 'POST', `/crm/proposals/${proposal}/decision`, { decision: 'APPROVED', reason: '합성 승인', ownerId: null, primaryTarget: 'SERVICE_PROCESS',
    secondaryTargets: [], metricCode: 'ISSUE_SOURCES_PER_1000_ORDERS', periodDays: 28, measureFrom: new Date(Date.now()).toISOString(), asOf: asOf.toISOString() });
  log.push(`[owner approve without owner id] ${r.status} ${r.body && r.body.code}`);
  check(r.status === 400, '과제 담당자 없이 승인 → 400');
  await owner.fill('section:has(h2:has-text("개선 계보")) input', ids.byeongConversation);
  await owner.click('button:has-text("따라가기")');
  await owner.waitForSelector('text=결과 기록', { timeout: 20000 });
  const ownerLineage = await owner.locator('section:has(h2:has-text("개선 계보"))').innerText();
  log.push('[owner lineage] ' + ownerLineage.replace(/\s+/g, ' '));
  check(ownerLineage.includes(`상담 ${ids.byeongConversation}`) && ownerLineage.includes('확정'), '대표 계보: 문의 → 반복 문제 확정 → 제안');
  await owner.screenshot({ path: `${out}/fu-owner-lineage.png`, fullPage: true });
  await planner.fill('section:has(h2:has-text("개선 계보")) input', ids.byeongConversation);
  await planner.click('button:has-text("따라가기")');
  await planner.waitForSelector('text=결과 기록', { timeout: 20000 });
  const plannerLineage = await planner.locator('section:has(h2:has-text("개선 계보"))').innerText();
  check(plannerLineage.includes('상담 가림'), '기획 담당자 계보: 상담 가림');
  check(!(await text(planner)).includes('고객 보기'), '기획 담당자에게 고객 조회 없음');

  // 9. 권한 거부 문구: 상담 담당자가 담당이 아닌 고객 조회
  await agent.fill('section input[placeholder="고객 번호"]', '1');
  await agent.click('button:has-text("고객 보기")');
  await agent.waitForSelector('section [role=alert]', { timeout: 20000 });
  log.push('[agent other customer] ' + await agent.locator('section [role=alert]').first().innerText());
  check(true, '상담 담당자 근거 없는 고객 → 거부 문구');

  // 10. 고객 확인 화면
  const customerContext = await browser.newContext({ viewport: { width: 420, height: 800 } });
  const customer = await customerContext.newPage();
  customer.on('console', (m) => { if (m.type() === 'error') log.push(`[console customer] ${m.text()}`); });
  await customer.goto(`${CUSTOMER}/recoveries/${ids.eulEntry}#token=fu-e2e-token-eul-0001`);
  await customer.waitForSelector('text=최근 문의 2건', { timeout: 20000 });
  check(!customer.url().includes('token'), '토큰을 주소에서 지움');
  await customer.screenshot({ path: `${out}/fu-customer-before.png`, fullPage: true });
  await customer.click('button:has-text("해결됐어요")');
  await customer.waitForSelector('text=확인해 주셔서 고마워요', { timeout: 20000 });
  await customer.screenshot({ path: `${out}/fu-customer-after.png`, fullPage: true });
  check(true, '고객 명시 확인 → 고마워요');
  await customer.reload();
  await customer.waitForSelector('main [role=alert]', { timeout: 20000 });
  check((await customer.locator('main [role=alert]').innerText()).includes('링크'), '새로 고침 → 토큰 없음 안내');
  await customer.goto(`${CUSTOMER}/recoveries/${ids.eulEntry}#token=fu-e2e-token-eul-XXXX`);
  await customer.waitForSelector('main [role=alert]', { timeout: 20000 });
  check((await customer.locator('main [role=alert]').innerText()).includes('만료'), '변조 토큰 → 확인할 수 있는 내용 없음');

  await browser.close();
  log.push(`FAILED ${fail.length}: ${fail.join(' | ')}`);
  console.log(log.join('\n'));
  process.exit(fail.length ? 1 : 0);
})().catch((e) => { console.log(log.join('\n')); console.error(e); process.exit(2); });
