#!/usr/bin/env node
// docs-lint — 문서 정합성 검사
// 기준: docs/UBIQUITOUS-LANGUAGE.md (용어·정의 단일 소스), docs/METRICS.md 5절 (쓰면 안 되는 표현)
//       style/* — 기계가 쓴 티가 나는 한국어 문체(연결어미 쉼표 연쇄, ~을 통해, 상투어, 3항 나열, 굵은 글씨·이모지 과다). 전부 경고
//
// 실행:  node scripts/docs-lint.mjs
//        node scripts/docs-lint.mjs --warn   (경고까지 종료 코드에 반영)
//
// 억제:  같은 줄 끝에 <!-- lint-ok: 사유 --> 를 붙인다.

import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';

const ROOT = process.cwd();
const STRICT = process.argv.includes('--warn');

// 검사 대상에서 제외한다.
// archive: 보존용 원본  research: 외부 조사 원문  outputs/.scratch: 실행 산출물  CHANGELOG: 과거 기록
// UBIQUITOUS-LANGUAGE: 금지어를 정의하는 사전 자신
const SKIP_DIRS = [
  'node_modules', '.git', '.scratch', 'docs/archive', 'docs/research', 'outputs', 'Claude outputs',
  '.next', '.venv', '.pytest_cache', '.playwright-cli', 'apps/ai/.venv', 'apps/ai/.pytest_cache',
  'apps/web/.next', 'apps/backend/build'
];
// 이름만으로 제외하는 생성 폴더. 위치와 무관하게 건너뛴다(예: apps/web/node_modules). 2026-10-14
const SKIP_DIR_NAMES = new Set(['node_modules', '.next', '.venv', '.pytest_cache', '__pycache__', '.gradle']);
const SKIP_FILES = ['docs/CHANGELOG.md', 'docs/UBIQUITOUS-LANGUAGE.md', 'docs/AUTO_LOG.md'];

// 외부 수집 원문(research 아래 raw/ 폴더): 원문을 고치지 않으므로 용어 규칙(term/*)만 경고로 낮춘다.
// 숫자 주장 규칙은 그대로 둔다. 낮춘 진단도 출력하고 건수를 따로 센다. (2026-10-13)
const RAW_SOURCE = /^research\/(.+\/)?raw\//;
const DOWNGRADE_IN_RAW = /^term\//;

const DEFINITION = '판정 기준을 시스템에 두는';
const DEFINITION_SOURCE = 'docs/DOMAIN.md';

// 금지어를 "쓰지 말라"고 정의하거나, 과거 버전을 기록하거나, 정정 이력을 남기는 줄은
// 위반이 아니다. 아래 패턴이 같은 줄에 있으면 전체 규칙에서 제외한다.
const NEGATION = /쓰지 않는|쓰지 말|쓰면 안|아니다|아님|않는다\.|금지|→|정정|재번호|흡수|아카이브|통합한|이전 버전|v1\.0|미측정|증명할 데이터가 없|구현하지 않았/;

/** @type {{id:string, severity:'error'|'warn', pattern:RegExp, message:string, allow?:RegExp}[]} */
const RULES = [
  // ── 금지어 (UBIQUITOUS-LANGUAGE 7절) ────────────────────────────
  { id: 'term/agent', severity: 'error', pattern: /상담원/,
    message: '`상담원` → `상담사`' },
  { id: 'term/ticket', severity: 'error', pattern: /티켓/,
    message: '`티켓` → `Case`' },
  { id: 'term/escalation', severity: 'error', pattern: /에스컬레이션/,
    message: '`에스컬레이션` → `이관`' },
  { id: 'term/chatbot', severity: 'error', pattern: /챗봇/,
    message: '`챗봇` → `자동 전송`. 이 제품은 챗봇이 아니다',
    allow: /채널톡|Gorgias|Zendesk|Intercom|경쟁|타사|기존 제품|비교/ },
  { id: 'term/ax-crm-cs', severity: 'error', pattern: /AX\s*CRM\s*CS|AX\s*CS\b|AX\s*CRM\b/,
    message: '`AX CRM CS` → `고객 서비스 CRM`. 외부에서 통하지 않는 조어' },
  { id: 'term/ai-judges', severity: 'error', pattern: /AI가\s*판단(한다|하고|해서|하여)/,
    message: 'AI는 제안한다. 판정은 코드가 한다' },
  { id: 'term/ai-resolution-rate', severity: 'error', pattern: /AI\s*(자동\s*)?해결률/,
    message: '`AI 해결률` → `자동 처리율(containment)`. 해결과 미연결은 다르다',
    allow: /채널톡|안다르|Gorgias|Zendesk|인용|원문|containment/ },
  { id: 'term/auto-close', severity: 'error', pattern: /자동\s*클로즈/,
    message: '`자동 클로즈` → `유예 종결`' },
  { id: 'term/status-old', severity: 'error', pattern: /보류중/,
    message: '`보류중` → `고객 대기`(`SNOOZED`)',
    allow: /채널톡|초안|v1|이전 버전/ },

  // ── 정정 전 주장 ────────────────────────────────────────────────
  { id: 'claim/nobody-judges', severity: 'error',
    pattern: /기존 제품은\s*\*{0,2}처리를 자동화|앞단의 법정 판정이 비어/,
    message: '정정 전 차별점 문구. Salesforce는 결정론성 6단계를 문서화한다' },
  { id: 'claim/multitenant', severity: 'error', pattern: /멀티테넌트\s*(상담|SaaS|CRM)/,
    message: '`organization_id = 1`이다. 멀티테넌시는 구현되지 않았다' },

  // ── 낡은 ID 범위 ────────────────────────────────────────────────
  { id: 'id/legal-rules', severity: 'error', pattern: /`?L-1`?~`?L-10`?|규칙\s*10개/,
    message: '법정 기한 규칙은 `L-01`~`L-27`이다' },
  { id: 'id/legal-ac', severity: 'error', pattern: /AC-LEGAL-01`?~`?(?:08|20)\b/,
    message: '인수 조건은 `AC-LEGAL-01`~`24`다' },
  { id: 'id/handoff-codes', severity: 'error', pattern: /사유 코드\s*(10종|3\/10)|이관 사유 코드\s*10종/,
    message: '이관 사유 코드는 12종이다 (코드에 구현된 것은 9개)' },
  { id: 'id/exclusion-four', severity: 'error', pattern: /제외\s*사유\s*4개|배제\s*사유\s*4개|4개\s*예외/,
    message: '철회 배제 사유는 6호다 (제17조 ②)' },

  // ── 사라진 문서 참조 ────────────────────────────────────────────
  { id: 'ref/archived', severity: 'error',
    pattern: /docs\/(DOMAIN_CONTEXT|CRM_CONTEXT|CRM_OPERATING_MODEL|DOMAIN-DEFINITION|HANDOFF_CHANGE_REPORT|archive-AGENTS-node)\.md|`(DOMAIN_CONTEXT|CRM_CONTEXT|CRM_OPERATING_MODEL|DOMAIN-DEFINITION)\.md`/,
    message: '`docs/archive/`로 이동한 문서다. `docs/DOMAIN.md`를 참조한다' },

  // ── 측정하지 않은 수치 (METRICS 5절) ────────────────────────────
  { id: 'claim/unmeasured-rate', severity: 'warn',
    pattern: /(자동\s*처리율|해결률|이관율|정확도)\s*(는|은|이|가)?\s*\d+(\.\d+)?\s*%/,
    message: '측정하지 않은 수치일 수 있다. `docs/METRICS.md` 3절에 실측이 있는지 확인',
    allow: /METRICS|RETRIEVAL_EVALUATION|SUPPORT_ANALYSIS|채널톡|안다르|Gorgias|Zendesk|Vimeo|Best Egg|Gartner/ },
  { id: 'claim/cost-saving', severity: 'error',
    pattern: /인건비\s*.{0,6}(절감|감소)|이직률\s*(을|를)\s*(낮|줄)/,
    message: '측정하지 않았다. 문제 정의로만 쓴다' },
  { id: 'claim/complete-rag', severity: 'error', pattern: /완성된\s*RAG|RAG\s*(를|을)?\s*완성/,
    message: 'FTS 기준선이다. 임베딩 비교 전에는 완성이라 쓰지 않는다' },
  { id: 'claim/csat-improved', severity: 'error', pattern: /고객\s*만족도\s*(가|를)?\s*(높아|향상|개선됨)/,
    message: 'CSAT 미측정' },
  { id: 'claim/abuse-detection', severity: 'error', pattern: /폭언\s*감지(로|를 통해)?\s*.{0,10}(보호|차단)한다/,
    message: '구현하지 않았다. 만들지 않는 범위다' },
  { id: 'claim/time-reduction', severity: 'warn', pattern: /처리\s*시간\s*(을|를)?\s*\d+\s*%\s*(단축|감소)/,
    message: 'As-Is 측정이 없다' },

  // ── 문체 (2026-10-15) ────────────────────────────────────────────
  // 기계가 쓴 티가 나는 한국어 패턴. 전부 경고이고, 코드 블록 안은 보지 않는다.
  // NEGATION 면제를 받지 않는다(정정 이력 줄도 문체는 본다).
  { id: 'style/comma-after-connective', severity: 'warn',
    pattern: /(?:[가-힣](?:고|며|면서|으며|지만|거나|든지),\s[^.。]*){2}/,
    message: '한 문장에 연결어미 뒤 쉼표가 2번 이상(~하고, ~하며, ~한다). 문장을 끊는다' },
  { id: 'style/through', severity: 'warn', pattern: /[을를]\s*통해/,
    message: '`~을 통해` → `~로`, `~에서`, `~가` 등 조사로 바꾼다' },
  { id: 'style/in-terms-of', severity: 'warn', pattern: /에\s*있어서?(?=[\s,.])|함에\s*있어/,
    message: '`~에 있어서` → `~에서`, `~할 때`' },
  { id: 'style/not-only', severity: 'warn',
    pattern: /뿐만\s*아니라|단순(히|한)\s*[^,.]{1,20}(이|가)\s*아니라/,
    message: '`뿐만 아니라`·`단순히 X가 아니라 Y` 대조 틀. 두 문장으로 나누거나 Y만 쓴다' },
  { id: 'style/cliche', severity: 'warn',
    pattern: /다양한|효과적(으로|인)|혁신적|원활(한|하게)|핵심적인|획기적|강력한\s*도구|한\s*단계\s*더|근본적으로\s*바꾼|한층/,
    message: '상투어. 무엇이 몇 개인지, 무엇이 어떻게 되는지로 바꾼다' },
  { id: 'style/bold-heavy', severity: 'warn', pattern: /(\*\*[^*\n]+\*\*[^*\n]*){5,}/,
    message: '한 문단에 굵은 글씨 5개 이상. 하나만 남긴다' },
  { id: 'style/emoji', severity: 'warn',
    pattern: /[\u{1F300}-\u{1FAFF}\u{2705}\u{274C}\u{2728}\u{2B50}]/u,
    message: '이모지. 문서에서는 쓰지 않는다' },
];

// 3항 나열(A, B, C)이 한 문단에 3회 이상이면 경고한다. 표 행·제목·목록 항목(값 나열)은 세지 않는다.
const TRIPLET = /[가-힣]+,\s*[가-힣]+,\s*[가-힣]+/g;
const TRIPLET_SKIP_LINE = /^\s*([-*+]|\d+\.)\s/;
const TRIPLET_LIMIT = 3;
const STYLE_SKIP_LINE = /^\s*(\||#|>|```|<!--|\s*$)/;

// ── 파일 수집 ──────────────────────────────────────────────────────
function collect(dir, out = []) {
  for (const name of readdirSync(dir)) {
    const full = join(dir, name);
    const rel = relative(ROOT, full).split('\\').join('/');
    if (SKIP_DIRS.some((d) => rel === d || rel.startsWith(d + '/'))) continue;
    if (SKIP_DIR_NAMES.has(name)) continue;
    if (statSync(full).isDirectory()) collect(full, out);
    else if (name.endsWith('.md') && !SKIP_FILES.includes(rel)) out.push(rel);
  }
  return out;
}

// ── 검사 ───────────────────────────────────────────────────────────
const findings = [];
const files = collect(ROOT).sort();

for (const rel of files) {
  const text = readFileSync(join(ROOT, rel), 'utf8');
  const lines = text.split('\n');

  // 규칙별 라인 검사
  let inFence = false;
  let tripletRun = 0; // 현재 문단의 3항 나열 횟수
  lines.forEach((line, i) => {
    if (/^\s*```/.test(line)) { inFence = !inFence; return; }
    if (line.includes('lint-ok:')) return;
    const negated = NEGATION.test(line);
    const prose = !inFence && !STYLE_SKIP_LINE.test(line);

    // 3항 나열: 빈 줄에서 문단이 끝난다
    if (/^\s*$/.test(line)) tripletRun = 0;
    else if (prose && !TRIPLET_SKIP_LINE.test(line)) {
      const before = tripletRun;
      tripletRun += (line.match(TRIPLET) ?? []).length;
      if (before < TRIPLET_LIMIT && tripletRun >= TRIPLET_LIMIT) {
        findings.push({ file: rel, line: i + 1, id: 'style/triplet', severity: 'warn',
          message: '한 문단에 세 개 나열(A, B, C)이 3번 이상. 하나는 수로, 하나는 문장으로 푼다', text: line.trim().slice(0, 100) });
      }
    }

    for (const rule of RULES) {
      const style = rule.id.startsWith('style/');
      if (style ? !prose : negated) continue;
      if (!rule.pattern.test(line)) continue;
      if (rule.allow && rule.allow.test(line)) continue;
      const raw = RAW_SOURCE.test(rel) && DOWNGRADE_IN_RAW.test(rule.id) && rule.severity === 'error';
      findings.push({
        file: rel, line: i + 1, id: rule.id, severity: raw ? 'warn' : rule.severity, raw,
        message: raw ? `${rule.message} (외부 수집 원문이라 경고)` : rule.message, text: line.trim().slice(0, 100),
      });
    }
  });

  // 정의 단일 소스 검사
  if (rel !== DEFINITION_SOURCE && text.includes(DEFINITION)) {
    if (!text.includes(DEFINITION_SOURCE)) {
      const n = lines.findIndex((l) => l.includes(DEFINITION)) + 1;
      findings.push({
        file: rel, line: n, id: 'def/no-source', severity: 'error',
        message: `정의를 인용했으면 "원본은 \`${DEFINITION_SOURCE}\` 1절"을 함께 적는다`,
        text: '',
      });
    }
  }
}

// ── 출력 ───────────────────────────────────────────────────────────
const errors = findings.filter((f) => f.severity === 'error');
const warns = findings.filter((f) => f.severity === 'warn');

if (findings.length === 0) {
  console.log(`[docs-lint] 문서 ${files.length}개 검사. 위반 없음.`);
  process.exit(0);
}

let current = '';
for (const f of findings) {
  if (f.file !== current) { current = f.file; console.log(`\n${current}`); }
  const tag = f.severity === 'error' ? 'ERROR' : ' WARN';
  console.log(`  ${tag}  ${String(f.line).padStart(4)}  ${f.id}`);
  console.log(`         ${f.message}`);
  if (f.text) console.log(`         > ${f.text}`);
}

const rawWarns = warns.filter((f) => f.raw).length;
console.log(`\n[docs-lint] 문서 ${files.length}개 검사. 오류 ${errors.length}건, 경고 ${warns.length}건` +
  (rawWarns ? ` (그중 외부 수집 원문의 용어 경고 ${rawWarns}건).` : '.'));
console.log('억제하려면 해당 줄 끝에 <!-- lint-ok: 사유 --> 를 붙인다.');

if (errors.length > 0 || (STRICT && warns.length > 0)) process.exit(1);
