// 상태 조회 표시 두 장면(부록 B-8 "고객 상태 조회의 발행 결과 읽기"): 이전 결과(PREVIOUS)와 근거 미보존(NOT_RETAINED).
// reset.sh 직후 합성 DB 컨테이너 relayops-fu-e2e-db에서만 쓴다. 장면을 만들려고 시험 DB의 실행 기준일·근거 칸을 바꾼다(다른 DB는 건드리지 않음).
const { chromium } = require('playwright');
const { execFileSync } = require('child_process');
const out = process.argv[2];
const gapCustomer = process.argv[3];
const STAFF = 'http://127.0.0.1:13000';
const log = [];
const fail = [];
const check = (ok, what) => { log.push(`${ok ? 'OK ' : 'NG '} ${what}`); if (!ok) fail.push(what); };
const sql = (text) => execFileSync('docker', ['exec', 'relayops-fu-e2e-db', 'psql', '-U', 'relayops', '-d', 'relayops', '-v', 'ON_ERROR_STOP=1', '-qtAc', text]).toString().trim();

(async () => {
  const browser = await chromium.launch();
  const page = await (await browser.newContext({ viewport: { width: 1280, height: 900 } })).newPage();
  page.on('console', (m) => { if (m.type() === 'error') log.push(`[console] ${m.text()}`); });
  // 처리되지 않은 브라우저 예외는 console 오류와 따로 모은다(console 검사만으로는 잡히지 않음)
  page.on('pageerror', (e) => log.push(`[pageerror] ${e.message}`));
  await page.goto(`${STAFF}/crm`);
  await page.fill('input[name=email]', 'f0-admin@f0.relayops.test');
  await page.fill('input[name=password]', 'f0-synthetic-Passw0rd!');
  await page.click('button:has-text("로그인")');
  await page.waitForSelector('text=이 역할이 쓸 수 있는 기능', { timeout: 20000 });
  await page.click('button:has-text("오늘 상태 계산")');
  await page.waitForSelector('section:has(h2:has-text("하루 실행")) >> text=SUCCEEDED', { timeout: 30000 });
  async function lookup(expected) {
    await page.fill('section input[placeholder="고객 번호"]', gapCustomer);
    await page.click('button:has-text("고객 보기")');
    await page.waitForSelector(`text=${expected}`, { timeout: 20000 });
    return (await page.locator('section:has(input[placeholder="고객 번호"]) article').first().innerText()).replace(/\s+/g, ' ');
  }

  // 장면 1: 오늘 실행을 어제 기준일로 옮겨 "오늘 결과 없음, 어제 결과만" 상태를 만든다
  const job = sql("SELECT id FROM job_runs WHERE job_key = 'crm.customer-state' AND purpose = 'SCHEDULED' ORDER BY id DESC LIMIT 1");
  sql(`UPDATE job_runs SET basis_date = basis_date - 1 WHERE id = ${job}`);
  sql(`UPDATE customer_state_runs SET basis_date = basis_date - 1 WHERE job_run_id = ${job}`);
  sql(`UPDATE crm_state_active_runs SET basis_date = basis_date - 1 WHERE state_run_id = (SELECT id FROM customer_state_runs WHERE job_run_id = ${job})`);
  const previous = await lookup('그 이전 최신 결과');
  log.push('[previous] ' + previous);
  check(previous.includes('요청한') && previous.includes('기준일 ') && previous.includes('revision 0') && previous.includes('정기 상태 계산: 시작 전'),
    '이전 결과: 요청한 날짜와 다르다는 문장, 실제 기준일·실행·revision, 요청일 정기 계산 상태');
  await page.screenshot({ path: `${out}/fu-state-previous.png`, fullPage: true });

  // 장면 2: 이 고객 결과 행의 근거를 비워 근거 저장(V42) 전 결과처럼 만든다
  sql(`UPDATE customer_state_values SET explanation = NULL WHERE customer_id = ${gapCustomer} AND state_run_id = (SELECT id FROM customer_state_runs WHERE job_run_id = ${job})`);
  const legacy = await lookup('근거는 보존되지 않았어요');
  log.push('[not retained] ' + legacy);
  check(legacy.includes('생애 단계') && !legacy.includes('유효 주문') && !legacy.includes('근거 주문'), '근거 미보존: 단계는 보이고 근거 칸은 채우지 않음, 화면 오류 없음');
  await page.screenshot({ path: `${out}/fu-state-not-retained.png`, fullPage: true });

  // 로그인 전 /me 401 같은 응답 코드 줄은 서버가 정한 응답이라 빼고, 화면 스크립트 오류만 본다
  check(!log.some((line) => line.startsWith('[console]') && !line.includes('Failed to load resource')), '화면 스크립트 오류 없음(응답 코드 줄 제외)');
  check(!log.some((line) => line.startsWith('[pageerror]')), '처리되지 않은 브라우저 예외(pageerror) 0건');
  await browser.close();
  console.log(log.join('\n'));
  console.log(`OK ${log.filter((l) => l.startsWith('OK')).length} / NG ${fail.length}`);
  process.exit(fail.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
