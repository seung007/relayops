// 규칙 체계 실행기 (ADR-059). 규칙은 .claude/rules/*.md 한 곳에 두고, 이 파일은 신호와 검사만 맡는다.
//   prompt     UserPromptSubmit 훅: 요청 글의 단어로 주제 규칙과 WORK_METHOD 1장 관련 줄을 주입, 교정 신호 등급과 절차를 주입,
//              앞 요청의 교정이 실수 기록에 아직 없으면 알림
//   pre-write  PreToolUse 훅(Write|Edit): 저장할 내용의 결정 기록·근거 경로·내부 번호 검사, 9칸 흐름 검사는 CRM 흐름 파일에만(ADR-064). 실패하면 막음
//   pre-read   PreToolUse 훅(Read|Grep|Glob|Bash): 보관 폴더(docs/archive/)·옛 산출물·루트의 옛 Node 구현 읽기를 막음. 요청 글에 "옛 기록" 같은 말이 있으면 통과
//   file <경로…>        같은 검사를 파일에 (Cowork에서 device 셸로 실행)
//   conflicts <단어…>   결정 장부에서 같은 대상을 다룬 줄 찾기(보내기 전 검사 ⑤)
//   build-mod           Cowork mod 사본(tools/cowork-mod/relayops-rules/hooks/) 다시 만들기
//   verify              규칙 파일 형식과 mod 사본이 원본과 같은지 확인(docs:check가 부름)
//   session-reset       SessionStart 훅: 세션별 주입 기록 초기화
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync, appendFileSync } from 'node:fs';
import { dirname, join, relative, resolve, isAbsolute } from 'node:path';
import { fileURLToPath } from 'node:url';
import { archiveDenyReason, asksArchive, checkText, feedbackGuide, feedbackSignals, findConflicts, fingerprint, isWriteCommand, matchRules, parseRule, pastMistakeRows, pathMatches } from './rules-lib.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const research = resolve(root, '..', 'relayops-research');
const MOD_DIR = join(root, 'tools', 'cowork-mod', 'relayops-rules');
const STATE = join(root, 'data', 'runtime', 'rules-state.json');
const REINJECT_TURNS = 15; // 같은 규칙 전문을 다시 넣는 간격(요청 수). 압축 뒤에는 바로 다시 넣는다.
const READER_DOCS = ['**/보고서/**', '**/조사보고서/**'];
const FLOW_DOCS = ['docs/design/재구매유지_흐름.md']; // 9칸 흐름 검사를 거는 CRM 흐름 파일(ADR-064)
const SKIP = ['.claude/**', 'node_modules/**', 'tools/**'];

const read = (p) => readFileSync(p, 'utf8');

export function loadRules() {
  const rules = [];
  const dirs = [[join(root, '.claude', 'rules'), 'channel-ops-ax'], [join(research, '.claude', 'rules'), 'relayops-research']];
  for (const [dir, repo] of dirs) {
    if (!existsSync(dir)) continue;
    for (const f of readdirSync(dir).filter((n) => n.endsWith('.md')).sort()) {
      rules.push({ ...parseRule(read(join(dir, f)), f.replace(/\.md$/, '')), file: join(dir, f), repo });
    }
  }
  return rules;
}

const topicRules = (rules) => rules.filter((r) => r.keywords.length);
const designRule = (rules) => rules.find((r) => r.name === 'design-decisions');
const workMethod = () => (existsSync(join(root, 'docs', 'WORK_METHOD.md')) ? read(join(root, 'docs', 'WORK_METHOD.md')) : '');

async function stdinJson() {
  let s = '';
  for await (const c of process.stdin) s += c;
  try { return s.trim() ? JSON.parse(s) : {}; } catch { return {}; }
}

function loadState() {
  try { return JSON.parse(read(STATE)); } catch { return {}; }
}
function saveState(state) {
  mkdirSync(dirname(STATE), { recursive: true });
  writeFileSync(STATE, JSON.stringify(state), 'utf8');
}
function logRuntime(event, detail) {
  try {
    mkdirSync(join(root, 'data', 'runtime'), { recursive: true });
    appendFileSync(join(root, 'data', 'runtime', 'lifecycle.ndjson'), `${JSON.stringify({ at: new Date().toISOString(), event, ...detail })}\n`, 'utf8');
  } catch { /* 기록 실패는 작업을 막지 않는다 */ }
}

/** 요청 글로 주입할 글을 만든다. state는 세션별로 마지막 주입 차례와 기록 안 된 교정을 기억한다.
 *  opts.now: 지금 시각(ms), opts.mistakeLogAt: WORK_METHOD.md를 마지막으로 고친 시각(ms), opts.workMethod: 그 본문. */
export function promptContext(text, rules, state, sessionId = 'default', opts = {}) {
  const s = state[sessionId] || { turn: 0, injected: {} };
  s.turn += 1;
  s.archiveOk = asksArchive(text);
  const now = opts.now ?? Date.now();
  const wm = opts.workMethod ?? workMethod();
  const hits = matchRules(text, topicRules(rules));
  const out = [];
  // 교정 신호: 매번 넣는다(15번 간격 없음). 2등급 이상은 실수 기록이 생길 때까지 기억한다.
  s.pending = (s.pending || []).filter((p) => !((opts.mistakeLogAt ?? 0) >= p.at));
  const overdue = s.pending.filter((p) => p.turn < s.turn);
  if (overdue.length) out.push(`[실수 기록 누락 — 앞 요청 ${overdue.length}건(걸린 말 ${overdue.map((p) => p.words).join(' / ')})의 교정이 docs/WORK_METHOD.md 1장에 아직 없음. 이번 답에서 먼저 기록]`);
  const fb = feedbackSignals(text);
  if (fb.level) out.push(feedbackGuide(fb, wm));
  if (fb.level >= 2) s.pending = [...s.pending, { turn: s.turn, at: now, level: fb.level, words: fb.hits.map((h) => h.word).join(', ') }].slice(-10);
  const loaded = [];
  const fresh = new Set();
  for (const { rule, words } of hits) {
    const last = s.injected[rule.name];
    if (last === undefined || s.turn - last >= REINJECT_TURNS) {
      out.push(`[규칙: ${rule.name} — 걸린 단어 ${words.join(', ')}]\n${rule.body}`);
      s.injected[rule.name] = s.turn;
      fresh.add(rule.name);
    } else {
      out.push(`[규칙: ${rule.name} 적용 중 — 전문은 ${s.turn - last}번 앞 요청에 주입됨. 걸린 단어 ${words.join(', ')}]`);
    }
    loaded.push(rule.name);
  }
  // 과거 실수 줄은 설계 규칙 전문을 넣을 때 함께 넣는다(같은 줄을 매 요청 반복하지 않음).
  if (fresh.has('design-decisions')) {
    const rows = pastMistakeRows(wm, hits.flatMap((h) => h.words));
    if (rows) out.push(`[과거 실수 기록 — WORK_METHOD 1장 관련 줄. 같은 실수를 하지 않았는지 보내기 전에 대조]\n${rows}`);
  }
  state[sessionId] = s;
  return { text: out.join('\n\n'), loaded };
}

function toRepoPath(p) {
  const abs = isAbsolute(p) ? p : resolve(root, p);
  const inResearch = abs.startsWith(research);
  return { abs, repo: inResearch ? 'relayops-research' : 'channel-ops-ax', rel: relative(inResearch ? research : root, abs).replaceAll('\\', '/') };
}

function existsFrom(base) {
  return (p) => {
    if (/^https?:/.test(p)) return true;
    const clean = p.replace(/^relayops-research\//, '../relayops-research/').replace(/^channel-ops-ax\//, '');
    return existsSync(resolve(base, clean)) || existsSync(resolve(root, clean)) || existsSync(resolve(research, p.replace(/^relayops-research\//, '')));
  };
}

export function checkFile(path, content, rules) {
  const { abs, rel } = toRepoPath(path);
  if (!/\.(md|qmd)$/.test(rel) || pathMatches(rel, SKIP)) return [];
  return checkText(content, { designRule: designRule(rules), exists: existsFrom(dirname(abs)), readerDoc: pathMatches(rel, READER_DOCS), flowDoc: pathMatches(rel, FLOW_DOCS) });
}

function afterEdit(input) {
  const file = input.file_path;
  if (input.content !== undefined) return input.content;
  const before = existsSync(file) ? read(file) : '';
  if (input.old_string === undefined) return before;
  return input.replace_all ? before.split(input.old_string).join(input.new_string) : before.replace(input.old_string, () => input.new_string);
}

const readIf = (p) => (existsSync(p) ? read(p) : '');

function modSources(rules) {
  // 지문은 이 저장소 원본만으로 만든다. relayops-research가 없는 체크아웃(클라우드 세션)에서도 같은 값이 나오게.
  const parts = rules.filter((r) => r.repo === 'channel-ops-ax').map((r) => read(r.file));
  parts.push(workMethod(), readIf(join(root, 'scripts', 'rules-lib.mjs')), readIf(join(root, '.claude', 'agents', 'crm-adversary.md')));
  return parts;
}

function buildMod() {
  const rules = loadRules();
  const core = rules.find((r) => r.name === '00-core');
  const adversary = readIf(join(root, '.claude', 'agents', 'crm-adversary.md'));
  const data = {
    hash: fingerprint(modSources(rules)),
    core: core ? core.body : '',
    rules: topicRules(rules).map(({ name, description, keywords, paths, body, repo }) => ({
      name, description, keywords, body,
      paths: [...(rules.find((r) => r.name === name)['cowork-paths'] || []), ...paths.map((p) => `${repo}/${p}`)]
    })),
    workMethod: workMethod(),
    adversary: parseRule(adversary, 'crm-adversary')
  };
  mkdirSync(join(MOD_DIR, 'hooks'), { recursive: true });
  writeFileSync(join(MOD_DIR, 'hooks', 'rules-data.mjs'), `// 생성 파일: npm run rules:build. 직접 고치지 않는다. 원본은 .claude/rules/, docs/WORK_METHOD.md, scripts/rules-lib.mjs, .claude/agents/crm-adversary.md\nexport const DATA = ${JSON.stringify(data, null, 1)};\n`, 'utf8');
  copyFileSync(join(root, 'scripts', 'rules-lib.mjs'), join(MOD_DIR, 'hooks', 'rules-lib.mjs'));
  return data.hash;
}

export function verify() {
  const errors = [];
  const rules = loadRules();
  if (!rules.find((r) => r.name === '00-core')) errors.push('규칙: .claude/rules/00-core.md 없음(_claude_반영대기 폴더의 파일을 .claude에 복사했는지 확인)');
  if (!existsSync(join(root, '.claude', 'agents', 'crm-adversary.md'))) errors.push('규칙: .claude/agents/crm-adversary.md 없음');
  for (const r of topicRules(rules)) {
    if (!r.description) errors.push(`규칙 ${r.name}: description 없음`);
    if (!r.paths.length) errors.push(`규칙 ${r.name}: paths 없음`);
  }
  const d = designRule(rules);
  if (!d) errors.push('규칙: design-decisions 없음');
  else for (const label of ['고객 상태 단어:', '금지 시작 문구:']) if (!d.body.includes(label)) errors.push(`규칙 design-decisions: "${label}" 줄 없음`);
  const dataFile = join(MOD_DIR, 'hooks', 'rules-data.mjs');
  if (existsSync(dataFile)) {
    const m = read(dataFile).match(/"hash":\s*"([0-9a-f]+)"/);
    const now = fingerprint(modSources(rules));
    if (!m || m[1] !== now) errors.push('Cowork mod 사본이 규칙 원본과 다릅니다. npm run rules:build 를 실행하고 mod를 다시 설치하세요.');
  }
  return errors;
}

async function main(mode, args) {
if (mode === 'session-reset') {
  // 세션 시작·압축·초기화 뒤에는 주입 기록을 지워 다음 요청에서 전문을 다시 넣는다.
  const input = await stdinJson();
  const state = loadState();
  delete state[input.session_id || 'default'];
  saveState(state);
} else if (mode === 'prompt') {
  const input = await stdinJson();
  const state = loadState();
  const wmPath = join(root, 'docs', 'WORK_METHOD.md');
  const mistakeLogAt = existsSync(wmPath) ? statSync(wmPath).mtimeMs : 0;
  const { text, loaded } = promptContext(input.prompt || '', loadRules(), state, input.session_id || 'default', { mistakeLogAt });
  saveState(state);
  if (loaded.length) logRuntime('rules.loaded', { rules: loaded });
  if (text) process.stdout.write(text);
} else if (mode === 'pre-write') {
  const input = await stdinJson();
  const ti = input.tool_input || {};
  if (!ti.file_path) process.exit(0);
  const errors = checkFile(ti.file_path, afterEdit(ti), loadRules());
  if (errors.length) {
    process.stderr.write(`[규칙 검사] 저장을 막았습니다. 고친 뒤 다시 저장하세요(기준: .claude/rules/design-decisions.md).\n${errors.map((e) => `- ${e}`).join('\n')}\n`);
    process.exit(2);
  }
} else if (mode === 'pre-read') {
  const input = await stdinJson();
  const ti = input.tool_input || {};
  const s = loadState()[input.session_id || 'default'] || {};
  const reason = archiveDenyReason(JSON.stringify(ti), { asked: Boolean(s.archiveOk), write: input.tool_name === 'Bash' && isWriteCommand(ti.command) });
  if (reason) {
    logRuntime('archive.blocked', { tool: input.tool_name });
    process.stderr.write(`${reason}\n`);
    process.exit(2);
  }
} else if (mode === 'file') {
  const rules = loadRules();
  let failed = 0;
  for (const p of args) {
    const errors = existsSync(resolve(root, p)) ? checkFile(resolve(root, p), read(resolve(root, p)), rules) : [`파일 없음: ${p}`];
    if (errors.length) failed += 1;
    console.log(errors.length ? `[규칙 검사] ${p}\n${errors.map((e) => `- ${e}`).join('\n')}` : `[규칙 검사] ${p} 통과`);
  }
  process.exit(failed ? 1 : 0);
} else if (mode === 'conflicts') {
  const docs = ['research/relayops-expansion/자료실/01_결정사항.md', 'docs/DECISIONS.md']
    .filter((f) => existsSync(join(root, f))).map((f) => ({ file: f, text: read(join(root, f)) }));
  const found = findConflicts(docs, args);
  console.log(found.length ? `같은 대상을 다룬 기존 결정 후보(최종 판단은 사용자):\n${found.join('\n')}` : `"${args.join(' ')}"을 다룬 기존 결정 줄을 찾지 못함`);
} else if (mode === 'build-mod') {
  console.log(`[rules] mod 사본을 만들었습니다: ${relative(root, MOD_DIR)} (지문 ${buildMod()})`);
} else if (mode === 'verify') {
  const errors = verify();
  if (errors.length) { console.error(errors.map((e) => `- ${e}`).join('\n')); process.exit(1); }
  console.log('[rules] 규칙 파일과 mod 사본 확인 완료');
} else if (mode) {
  console.error(`[rules] 알 수 없는 모드: ${mode}`);
  process.exit(1);
}
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await main(process.argv[2], process.argv.slice(3));
