// 규칙 체계 공통 함수 (ADR-059). 저장소 훅(scripts/rules-check.mjs)과 Cowork mod가 같은 파일을 쓴다.
// 파일 읽기·쓰기 없이 문자열만 다룬다. 파일 존재 확인은 호출하는 쪽이 exists 함수로 넘긴다.
// 이 파일을 고치면 npm run rules:build 로 mod 사본을 다시 만든다(docs:check가 어긋남을 잡는다).

export const FLOW_LABELS = ['① 고객 상태', '② 신호', '③ 판단', '④ 동작', '⑤ 기록', '⑥ 측정', '⑦ 결과 판정', '⑧ 단계 이동', '⑨ 기준 조정'];
export const RECORD_LABELS = ['조건', '결정', '이유', '예외', '함께 지킬 결정', '근거', '다시 열 조건', '상태'];
export const RECORD_EXTRA = ['기각한 안', '고칠 문서'];
export const RECORD_STATES = ['확정', '가설', '대체됨', '충돌'];
export const EVIDENCE_LABELS = ['원문 확인', '브라우저 대조', '요약만', '미확인', '추론', '회사 주장', '벤더 설문', '의뢰', '사용자 결정'];
const EMPTY = new Set(['', '-', '—', '–', 'TBD', '미정', '?', '❓']);
const BODY_ID = /\b(?:ADR-\d{3}|N?FR-\d{3}|AC-[A-Z]+-\d+|M-\d{2}|S\d-\d{3}|D\d{1,2})\b/g;

/** 규칙 파일(앞머리 + 본문)을 읽는다. 앞머리는 key: value 와 "- 항목" 목록, [a, b] 한 줄 목록만 지원한다. */
export function parseRule(md, fallbackName = '') {
  const text = md.replace(/\r\n/g, '\n');
  const meta = { name: fallbackName, description: '', paths: [], keywords: [], 'cowork-paths': [] };
  let body = text;
  const m = text.match(/^---\n([\s\S]*?)\n---\n?/);
  if (m) {
    body = text.slice(m[0].length);
    let key = null;
    for (const raw of m[1].split('\n')) {
      const item = raw.match(/^\s*-\s+(.*)$/);
      if (item && key) { meta[key] = [...(Array.isArray(meta[key]) ? meta[key] : []), unquote(item[1])]; continue; }
      const kv = raw.match(/^([\w-]+):\s*(.*)$/);
      if (!kv) continue;
      key = kv[1];
      const value = kv[2].trim();
      if (value.startsWith('[') && value.endsWith(']')) meta[key] = value.slice(1, -1).split(',').map((v) => unquote(v.trim())).filter(Boolean);
      else if (value) meta[key] = unquote(value);
      else meta[key] = [];
    }
  }
  return { ...meta, body: body.trim() };
}

function unquote(v) {
  return v.replace(/^["']|["']$/g, '');
}

/** 본문 안 "이름: a · b · c" 줄을 목록으로 돌려준다 (고객 상태 단어, 금지 시작 문구). */
export function listLine(body, label) {
  const line = body.split('\n').find((l) => l.replace(/^[-*\s]+/, '').startsWith(`${label}:`));
  if (!line) return [];
  return line.slice(line.indexOf(':') + 1).split(/[·,]/).map((s) => s.trim()).filter(Boolean);
}

/** 단어 하나가 글에 있는지. "/…/" 로 감싼 단어는 정규식으로 본다. */
export function hasKeyword(text, keyword) {
  if (keyword.length > 2 && keyword.startsWith('/') && keyword.endsWith('/')) return new RegExp(keyword.slice(1, -1), 'u').test(text);
  return text.includes(keyword);
}

/** 요청 글에 걸린 규칙과 걸린 단어를 돌려준다. */
export function matchRules(text, rules) {
  const hits = [];
  for (const rule of rules) {
    const words = (rule.keywords || []).filter((k) => hasKeyword(text, k));
    if (words.length) hits.push({ rule, words });
  }
  return hits;
}

/** 단순 glob(**, *)을 정규식으로. 경로 구분자는 / 로 맞춘 뒤 비교한다. */
export function globToRegExp(glob, { anchored = true } = {}) {
  const escaped = glob.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*\*/g, '\u0000').replace(/\*/g, '[^/]*').replace(/\u0000/g, '.*');
  return new RegExp(anchored ? `^${escaped}$` : escaped, 'u');
}

export function pathMatches(path, globs) {
  const p = path.replace(/\\/g, '/');
  return globs.some((g) => globToRegExp(g).test(p));
}

/** WORK_METHOD 1장 표에서 걸린 단어와 관련된 줄을 고른다(관련 칸 = 마지막 칸). */
export function pastMistakeRows(workMethodMd, words, limit = 5) {
  const text = workMethodMd.replace(/\r\n/g, '\n');
  const start = text.indexOf('\n## 1.');
  if (start < 0) return '';
  const end = text.indexOf('\n## 2.', start);
  const section = text.slice(start, end < 0 ? undefined : end).split('\n');
  const header = section.filter((l) => l.startsWith('|')).slice(0, 2);
  const rows = section.filter((l) => /^\|\s*\d+\s*\|/.test(l));
  const scored = rows.map((row) => {
    const cells = row.split('|').map((c) => c.trim()).filter((c, i, a) => i > 0 && i < a.length - 1);
    const tags = (cells[cells.length - 1] || '').split(/[·,\s]+/).filter(Boolean);
    const score = words.reduce((s, w) => s + (tags.includes(w) ? 2 : row.includes(w) ? 1 : 0), 0);
    return { row, score, no: Number(cells[0]) };
  }).filter((r) => r.score > 0).sort((a, b) => b.score - a.score || b.no - a.no).slice(0, limit).sort((a, b) => a.no - b.no);
  if (!scored.length) return '';
  return [...header, ...scored.map((r) => r.row)].join('\n');
}

function stripCell(s) {
  return s.replace(/^[\s|:*\-–—]+/, '').replace(/[\s|*]+$/, '').trim();
}

/** 9칸 흐름 묶음을 찾아 칸별 내용을 돌려준다. "- ① 고객 상태:" 또는 "| ① 고객 상태 |"로 시작하는 줄부터 "⑨ 기준 조정" 칸 끝까지가 한 묶음이다(소제목 속 글자는 흐름으로 보지 않음). */
export function extractFlows(text) {
  const t = text.replace(/\r\n/g, '\n');
  const flows = [];
  let from = 0;
  for (;;) {
    const i = t.indexOf(FLOW_LABELS[0], from);
    if (i < 0) break;
    const lineStart = t.lastIndexOf('\n', i) + 1;
    const head = t.slice(lineStart, t.indexOf('\n', i) < 0 ? t.length : t.indexOf('\n', i));
    if (!/^\s*(?:[-*]|\|)\s*\**① 고객 상태\**\s*[:|]/.test(head)) { from = i + 1; continue; }
    const nine = t.indexOf(FLOW_LABELS[8], i);
    const nextFlow = t.indexOf(FLOW_LABELS[0], i + 1);
    let blockEnd;
    if (nine >= 0 && (nextFlow < 0 || nine < nextFlow)) {
      const lineEnd = t.indexOf('\n', nine);
      blockEnd = lineEnd < 0 ? t.length : lineEnd;
    } else {
      blockEnd = nextFlow < 0 ? Math.min(t.length, i + 4000) : nextFlow;
    }
    const block = t.slice(lineStart, blockEnd);
    const cells = {};
    FLOW_LABELS.forEach((label, k) => {
      const a = block.indexOf(label);
      if (a < 0) { cells[label] = null; return; }
      const after = a + label.length;
      let b = block.length;
      for (const next of FLOW_LABELS.slice(k + 1)) {
        const j = block.indexOf(next, after);
        if (j >= 0) { b = block.lastIndexOf('\n', j) + 1 || j; if (b <= after) b = j; break; }
      }
      cells[label] = block.slice(after, b).split('\n').map(stripCell).filter(Boolean).join(' / ').replace(/^\(|\)$/g, '').trim();
    });
    flows.push({ line: t.slice(0, lineStart).split('\n').length, cells });
    from = blockEnd;
  }
  return flows;
}

/**
 * 9칸 흐름 검사. 보내기 전 검사 ①(출발)·②(이어짐) 중 프로그램이 볼 수 있는 부분.
 * @param {string} text
 * @param {{ stateWords?: string[], forbiddenStarts?: string[] }} [options]
 * @returns {string[]}
 */
export function checkFlows(text, { stateWords = [], forbiddenStarts = [] } = {}) {
  const errors = [];
  for (const { line, cells } of extractFlows(text)) {
    const at = `흐름(${line}행)`;
    for (const label of FLOW_LABELS) {
      const v = cells[label];
      if (v === null) errors.push(`${at}: '${label}' 칸이 없음`);
      else if (EMPTY.has(v)) errors.push(`${at}: '${label}' 칸이 비었음`);
    }
    const start = cells[FLOW_LABELS[0]];
    if (start) {
      const bad = forbiddenStarts.find((f) => start.startsWith(f));
      if (bad) errors.push(`${at}: 출발 칸이 사건("${bad}")으로 시작함. 사건은 ② 신호 칸에, ① 칸에는 고객 상태를 씀`);
      if (stateWords.length && !stateWords.some((w) => start.includes(w))) errors.push(`${at}: 출발 칸에 고객 상태 단어가 없음(${stateWords.slice(0, 6).join('·')} 등)`);
    }
    const result = cells[FLOW_LABELS[6]];
    const next = cells[FLOW_LABELS[7]];
    if (result && next) {
      const branches = result.split(/\s*[/·]\s*/).map((b) => b.replace(/\(.*?\)/g, '').trim()).filter(Boolean);
      const missing = branches.filter((b) => !next.includes(b));
      if (missing.length) errors.push(`${at}: 결과 갈래 "${missing.join(', ')}"의 단계 이동이 ⑧ 칸에 없음`);
      if (!next.includes('→')) errors.push(`${at}: ⑧ 칸에 "갈래 → 옮겨 갈 단계 → 이어지는 흐름" 표시(→)가 없음`);
    }
    const fb = cells[FLOW_LABELS[8]];
    if (fb && /^없음/.test(fb)) errors.push(`${at}: ⑨ 기준 조정이 "없음". 결과가 바꾸는 문구·혜택·일수·흐름 중 무엇을 어느 층에서 조정하는지 씀`);
  }
  return errors;
}

/** 결정 기록(8칸 + 기존 2칸) 표를 찾는다. "다시 열 조건" 행이 있는 표만 새 형식으로 보고 검사한다. */
export function extractRecords(text) {
  const lines = text.replace(/\r\n/g, '\n').split('\n');
  const records = [];
  for (let i = 0; i < lines.length; i += 1) {
    if (!/^\|\s*\**다시 열 조건\**\s*\|/.test(lines[i])) continue;
    let a = i; let b = i;
    while (a > 0 && lines[a - 1].startsWith('|')) a -= 1;
    while (b < lines.length - 1 && lines[b + 1].startsWith('|')) b += 1;
    if (records.some((r) => r.start === a)) continue;
    const cells = {};
    for (const l of lines.slice(a, b + 1)) {
      const parts = l.split('|').slice(1, -1).map((c) => c.trim());
      if (parts.length < 2) continue;
      cells[parts[0].replace(/\*/g, '').trim()] = parts.slice(1).join(' | ').trim();
    }
    records.push({ start: a, line: a + 1, cells });
  }
  return records;
}

/**
 * 결정 기록 검사. 보내기 전 검사 ③(근거)·④(기록 칸). exists(path)는 저장소 기준 상대 경로가 있으면 true.
 * @param {string} text
 * @param {{ exists?: (p: string) => boolean }} [options]
 * @returns {string[]}
 */
export function checkRecords(text, { exists } = {}) {
  const errors = [];
  for (const { line, cells } of extractRecords(text)) {
    const at = `결정 기록(${line}행)`;
    for (const label of [...RECORD_LABELS, ...RECORD_EXTRA]) {
      const v = cells[label];
      if (v === undefined) errors.push(`${at}: '${label}' 칸이 없음`);
      else if (EMPTY.has(v.trim())) errors.push(`${at}: '${label}' 칸이 비었음`);
    }
    const state = cells['상태'];
    if (state && !RECORD_STATES.some((s) => state.startsWith(s))) errors.push(`${at}: 상태는 ${RECORD_STATES.join('·')} 중 하나로 시작함`);
    const ev = cells['근거'];
    if (ev && !EMPTY.has(ev)) {
      if (!EVIDENCE_LABELS.some((l) => ev.includes(l))) errors.push(`${at}: 근거에 확인 표기(${EVIDENCE_LABELS.join('·')})가 없음`);
      const paths = [...ev.matchAll(/`([^`]+)`/g)].map((x) => x[1]).filter((p) => /[/.]/.test(p) && !/^https?:/.test(p));
      const urls = ev.match(/https?:\/\/\S+/g) || [];
      const userDecision = /사용자 결정\s*\(?\d{4}-\d{2}-\d{2}/.test(ev);
      if (!paths.length && !urls.length && !userDecision) errors.push(`${at}: 근거에 위치가 없음(\`파일 경로\`, 링크, "사용자 결정(YYYY-MM-DD)" 중 하나)`);
      if (exists) for (const p of paths) { const clean = p.replace(/[#:].*$/, ''); if (!exists(clean)) errors.push(`${at}: 근거 경로가 없음: ${clean}`); }
    }
  }
  return errors;
}

/** 본문에 드러난 내부 번호를 찾는다. 코드 블록·`…`·(…)·제목 줄·표의 첫 칸은 뺀다. */
export function findBodyIds(text) {
  const out = [];
  const lines = text.replace(/\r\n/g, '\n').replace(/```[\s\S]*?```/g, (m) => m.replace(/[^\n]/g, '')).split('\n');
  lines.forEach((raw, i) => {
    if (/^\s*#/.test(raw)) return;
    let l = raw.replace(/`[^`]*`/g, '').replace(/\([^()]*\)/g, '').replace(/\[[^\]]*\]\([^)]*\)/g, '');
    if (l.startsWith('|')) l = l.split('|').slice(2).join('|');
    const found = l.match(BODY_ID);
    if (found) out.push({ line: i + 1, ids: [...new Set(found)] });
  });
  return out;
}

/**
 * 저장 직전 검사 묶음. 결정 기록은 어디서든, 9칸 흐름은 flowDoc이 false가 아닐 때, 내부 번호는 읽는 사람용 문서(readerDoc)에서만 본다.
 * @param {string} text
 * @param {{ designRule?: { body: string }, exists?: (p: string) => boolean, readerDoc?: boolean, flowDoc?: boolean }} [options]
 * @returns {string[]}
 */
export function checkText(text, { designRule, exists, readerDoc = false, flowDoc = true } = {}) {
  const stateWords = designRule ? listLine(designRule.body, '고객 상태 단어') : [];
  const forbiddenStarts = designRule ? listLine(designRule.body, '금지 시작 문구') : [];
  // 코드 블록 안(형식 예시)은 검사하지 않는다. 줄 수는 그대로 둬서 행 번호가 맞게 한다.
  const body = text.replace(/\r\n/g, '\n').replace(/```[\s\S]*?```/g, (m) => m.replace(/[^\n]/g, ''));
  const errors = [...(flowDoc ? checkFlows(body, { stateWords, forbiddenStarts }) : []), ...checkRecords(body, { exists })];
  if (readerDoc) for (const { line, ids } of findBodyIds(text)) errors.push(`${line}행: 본문에 내부 번호 ${ids.join(', ')} — 쉬운 말로 쓰고 번호는 괄호에만`);
  return errors;
}

/** 결정 장부에서 같은 대상을 다룬 줄을 찾는다(보내기 전 검사 ⑤, 최종 판단은 사용자). */
export function findConflicts(docs, words, limit = 20) {
  const out = [];
  for (const { file, text } of docs) {
    text.replace(/\r\n/g, '\n').split('\n').forEach((l, i) => {
      if (!(l.startsWith('|') || l.startsWith('#') || l.startsWith('- '))) return;
      if (words.some((w) => l.includes(w))) out.push(`${file}:${i + 1}: ${l.slice(0, 200)}`);
    });
  }
  return out.slice(0, limit);
}

/** 문자열 묶음의 짧은 지문(FNV-1a). mod 사본이 원본과 같은지 docs:check가 본다. */
export function fingerprint(parts) {
  let h = 0x811c9dc5;
  // 줄바꿈(CRLF·LF)은 지문에 넣지 않는다. Windows 체크아웃에서도 같은 값이 나오게.
  for (const ch of parts.map((p) => p.replace(/\r\n/g, '\n')).join('\u0001')) { h ^= ch.codePointAt(0); h = Math.imul(h, 0x01000193) >>> 0; }
  return h.toString(16).padStart(8, '0');
}

// ── 옛 자료 읽기 막기 (사용자 결정 2026-10-22, 2026-10-26 결정사항 D38로 넓힘) ──
// docs/archive/(옛 기준 문서), Claude outputs/(옛 산출물), 루트의 옛 Node 구현(src/, public/, server.mjs)은 판단 근거가 아니다.
// 요청 글에 아래 말이 있을 때만 읽는다. apps/*/src 같은 지금 코드는 막지 않는다(루트 바로 아래 src/만).
const ARCHIVE_PATH = /docs[\\/]+archive(?:[\\/]|\b)|Claude outputs|(?:^|[\s"'`=(:]|channel-ops-ax[\\/]+|relayops[\\/]+)(?:\.[\\/])?(?:src|public)[\\/]|(?:^|[\s"'`=(:]|channel-ops-ax[\\/]+|relayops[\\/]+)(?:\.[\\/])?server\.mjs\b/;
const ARCHIVE_ASK = /옛\s?(?:기록|문서|전제|구현|코드|산출물)|보관\s?(?:문서|폴더)|왜\s?바꿨|예전\s?(?:문서|기록|결정)|docs\/archive/;
const WRITE_CMD = /(?:^|[\s;&|(])(?:sed\s+-i|perl\s+-i|tee|mv|mkdir)\b|(?<![0-9&>])>>?\s*["']?(?!\/dev\/null)[^\s"'|;&]+/;

/** 요청 글이 보관 문서를 읽어 달라는 뜻인가. */
export function asksArchive(text) {
  return ARCHIVE_ASK.test(String(text ?? ''));
}

/** 도구 입력(경로·명령·검색어)이 보관 폴더를 가리키나. */
export function touchesArchive(text) {
  return ARCHIVE_PATH.test(String(text ?? ''));
}

/** 셸 명령이 쓰기(옮기기·고치기)인가. 보관 폴더로 옮기는 일은 막지 않는다. */
export function isWriteCommand(cmd) {
  return WRITE_CMD.test(String(cmd ?? ''));
}

/** 전체 검색(grep -r)이 보관 폴더를 건너뛰게 명령을 고친다. 보관 문서를 요청했으면 그대로 둔다. */
export function excludeArchiveFromGrep(cmd) {
  const s = String(cmd ?? '');
  if (/--exclude-dir=archive/.test(s)) return s;
  return s.replace(/\bgrep(\s+)(-[A-Za-z]*[rR][A-Za-z]*)/g, 'grep$1--exclude-dir=archive $2');
}

/** 보관 폴더 읽기를 막을지. 막으면 이유 글, 아니면 ''. */
export function archiveDenyReason(toolText, { asked = false, write = false } = {}) {
  if (asked || write || !touchesArchive(toolText)) return '';
  return '[보관 문서] docs/archive/(옛 기준 문서), Claude outputs/(옛 산출물), 루트의 src/·public/·server.mjs(옛 Node 구현)는 판단 근거가 아니라 기본으로 읽지 않음(결정사항 D38). 지금 기준은 docs/design/RelayOps_설계서.md, docs/design/재구매유지_흐름.md, research/relayops-expansion/자료실/01_결정사항.md. 지금 코드는 apps/ 아래. 사용자가 "옛 기록"·"왜 바꿨나"처럼 물을 때만 읽음.';
}

// ── 교정 신호 (WORK_METHOD 1장 16번). 사용자가 의문·교정을 말할 때 쓰는 말을 등급으로 나눈다.
// 등급: 1 확인·의심(답 먼저, 근거, 안 된 것) · 2 교정(실수 기록 자동) · 3 반복·이미 정한 것(기록 + 왜 기존 장치가 못 막았나 + 장치 보강안).
// 단어는 실제 사용자 말 34개와 오탐 확인용 합성 말 11개로 정함(test/fixtures/feedback-signals.json). 놓친 말이 나오면 그 말을 fixtures에 더하고 여기를 고친다.
export const FEEDBACK_SIGNALS = [
  { kind: '부정', level: 2, re: /^\s*(아니|아닌데|그게 아니)|그게 아니라|그런 뜻이 아니/u },
  { kind: '의도 바로잡기', level: 2, re: /내 (질문의 |말의 )?(의도|뜻)는|내 말은|(라는|다는|란) 말이잖아/u },
  { kind: '다시 시킴', level: 2, re: /다시(?!\s?열\s?조건)\s?[^.?!,\n]{0,15}?(해|해줘|하자|판단|정리|써|짜|봐|확인|보고)(?![가-힣])/u },
  { kind: '반문', level: 2, re: /(없는데|아닌데|다른데|않은데|안\s?되는데)\s*\?|차이(점)?이 없/u },
  { kind: '당연한 기대', level: 2, re: /(해\s?줘야지|놓아야지|놔야지|줘야지)|당연히[^.?!]{0,30}(야지|해야|돼야)/u },
  { kind: '내 항목 반박', level: 2, re: /^\s*(근데|그런데)\s*\d+\s?번/u },
  { kind: '모호·이해 안 됨', level: 2, re: /모호|애매|뭔 말|무슨 말|무슨 뜻|이해(가 안|되게|하기 쉽게)|쉽게 설명|자연어로/u },
  { kind: '빠진 주어·대상', level: 2, re: /(누가|누구|어디서|무엇을|뭘)\s*\?/u },
  { kind: '빠진 것', level: 2, re: /왜[^?]{0,40}(없는|없어|안\s?했|안 넣|빠졌|빠진)|(했을|있을|됐을) 텐데|(으면|면) 되잖|되잫아|되잖아/u },
  { kind: '내 말 인용', level: 2, re: /"[^"]{1,20}"\s*(이|이라는|라는)?\s*(말|게|건|부분)/u },
  { kind: '전제 바로잡기', level: 2, re: /내가 직접 (만드|하)는 건 없|그건 내가 (한|정한) 게 아니/u },
  { kind: '할 수 있는 일 넘김', level: 2, re: /할 수 있(는 ?거)?잖아|(너가|네가|니가)[^.?!\n]{0,20}(하면 되잖|하면 되는)|내가 (직접 )?해야 (돼|해|하)\s*\?/u },
  { kind: '질 낮음', level: 2, re: /개판|대충|엉망|생각을 안\s?하고 있는|제대로 (안|못)\s?하/u },
  { kind: '끊음', level: 2, re: /\[Request interrupted by user\]/u },
  { kind: '이미 말함·만듦', level: 3, re: /(했|만들었|정했|말했|얘기했|이야기했)(었)?잖아|예전에도|전에도 (말|이야기|얘기)|이미 (말|정했|만들)/u },
  { kind: '알고 있지', level: 3, re: /(알고 있지|너도 알지|알지\s*\?|알잖아)/u },
  { kind: '반복 지적', level: 3, re: /계속\s?(생각을 안|안\s?하|못\s?하|병목|틀|빠)|아까도|또\s?(같은|빠|안\s|그러|이러)|매번 (이러|그러|빠)|일일이/u },
  { kind: '내가 병목을 만듦', level: 3, re: /병목(현상)?을?\s?(발생|일으|만들)/u },
  { kind: '다 됐나', level: 1, re: /(됐어|된 거야|된거야|되는 ?건가|되는 ?거야|정해졌어|끝났어|완성(이)?\s?됐|마무리(가)?\s?(됐|되는))\s*\??/u },
  { kind: '멈춤·지금 뭐 함', level: 1, re: /^\s*잠깐|뭐 (하고|진행하고) 있|하기 전에/u },
  { kind: '목적 확인', level: 1, re: /목적이 (뭐|무엇)|왜 (하는|해야) ?(거|건)/u },
  { kind: '가정 확인', level: 1, re: /(가능한|맞는|되는) ?거(잖아|야)\s*\?|맞아\s*\?|확실해\s*\?/u },
  { kind: '걱정', level: 1, re: /걱정|변질/u }
];
const FEEDBACK_STRESS = /진짜|절대|무조건|정말 중요|이거 중요/u;

/** 요청 글의 교정 신호. 2등급 신호에 강조 말(진짜·절대·무조건)이 붙으면 3등급으로 올린다. */
export function feedbackSignals(text) {
  const hits = FEEDBACK_SIGNALS.filter((s) => s.re.test(text)).map((s) => ({ kind: s.kind, level: s.level, word: text.match(s.re)[0].trim().slice(0, 30) }));
  let level = hits.reduce((m, h) => Math.max(m, h.level), 0);
  const stress = FEEDBACK_STRESS.test(text);
  if (stress && level === 2) level = 3;
  return { level, stress, hits };
}

const FEEDBACK_STEPS = {
  1: '확인·의심. 답 첫 줄에 예/아니요. 근거(파일 경로, 실제로 돌린 검사)를 붙이고 안 된 것을 목록으로. 앞서 "다 됐다"처럼 말했는데 아니면 2등급으로 올려 처리',
  2: '교정. ① 사용자가 바란 것을 한 줄로 다시 적음 ② 내가 어디서 어긋났는지 한 줄 ③ 이번 답 안에서 docs/WORK_METHOD.md 1장에 6칸 행 추가(승인 없이, 관련 칸에 "교정") ④ 고친 결과. 규칙·검사기 변경은 작업 끝에 묶어 한 번에 승인 요청',
  3: '반복·이미 정한 것. 2등급 전부 + 1장에서 같은 유형 행을 찾아 그 장치가 왜 못 막았는지 한 줄 + 장치 보강안을 작업 끝 승인 묶음에 반드시 넣음'
};

/** 모델에게 붙일 안내. 신호가 없으면 빈 글. */
export function feedbackGuide(fb, workMethodMd = '') {
  if (!fb.level) return '';
  const words = fb.hits.map((h) => `${h.kind}: ${h.word}`).join(' / ');
  const out = [`[교정 신호 ${fb.level}등급 — 걸린 말 ${words}${fb.stress ? ' / 강조' : ''}]\n${FEEDBACK_STEPS[fb.level]}`];
  if (fb.level === 3 && workMethodMd) {
    const rows = pastMistakeRows(workMethodMd, ['교정', '반복', ...fb.hits.map((h) => h.kind)], 3);
    if (rows) out.push(`[같은 유형일 수 있는 과거 실수 — 왜 못 막았는지 대조]\n${rows}`);
  }
  return out.join('\n\n');
}
