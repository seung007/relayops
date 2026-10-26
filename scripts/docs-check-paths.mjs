// docs-check가 쓰는 변경 파일 해석과 분류. 시험(test/docs-check-paths.test.mjs)에서도 같은 함수를 쓴다.

// `git status --porcelain -z` 출력을 경로 목록으로 바꾼다.
// -z 출력은 경로를 따옴표·8진수로 바꾸지 않아 한글·공백 경로가 그대로 온다.
// 이름 변경(R)은 새 경로 다음 항목에 옛 경로가 온다. 옛 경로도 바뀐 파일로 센다(소스를 문서로 옮겨도 소스 변경).
// 복사(C)의 원본은 바뀌지 않았으므로 건너뛰기만 한다.
export function parsePorcelainZ(output) {
  const entries = output.split('\0');
  const files = [];
  for (let index = 0; index < entries.length; index += 1) {
    const entry = entries[index];
    if (!entry) continue;
    const status = entry.slice(0, 2);
    files.push(entry.slice(3));
    if (status.includes('R') || status.includes('C')) {
      index += 1;
      if (status.includes('R') && entries[index]) files.push(entries[index]);
    }
  }
  return files;
}

const ROOT_DOC_FILES = new Set(['AGENTS.md', 'CLAUDE.md', 'GEMINI.md', 'README.md']);

// 프로젝트 기준 경로가 "소스 변경"이면 true. 문서(docs/, 루트 진입 문서)와 산출물(outputs/)은 소스가 아니다.
export function isSourceChange(projectPath) {
  if (projectPath.startsWith('outputs/')) return false;
  if (projectPath.startsWith('docs/')) return false;
  return !ROOT_DOC_FILES.has(projectPath);
}

// ── 옛 문서 격리 (결정사항 D38, 2026-10-26) ──
// 판단 근거 문서만 docs/ 맨 위와 docs/design/에 둔다. 새 기준 문서를 만들지 않고 설계서에 절로 넣는다.
export const DOCS_TOP_ALLOWED = new Set([
  'AI_HANDOFF.md', 'AUTO_LOG.md', 'CHANGELOG.md', 'DECISIONS.md', 'DEPLOYMENT.md', 'DOMAIN.md',
  'LEGAL-DEADLINES.md', 'PRODUCT_PLAN.md', 'README.md', 'WORK_METHOD.md', 'archive', 'design', 'research'
]);
export const DOCS_DESIGN_ALLOWED = new Set(['RelayOps_설계서.md', '재구매유지_흐름.md']);

// docs/archive/옛기준/·docs/archive/relayops-expansion/으로 옮긴 옛 기준 문서 이름.
export const OLD_DOC_NAMES = [
  'REQUIREMENTS', 'AX-ROUTE', 'CONTRACTS', 'UBIQUITOUS-LANGUAGE', 'CS_AI_POLICY', 'POC-A-CASES', 'TEST-PLAN',
  'METRICS', 'IMPLEMENTATION_GAP_AUDIT', 'DESIGN_REPORT', 'PROJECT_PROPOSAL', 'CHANNELTALK_PARITY',
  'FORMATIVE_USABILITY_TEST', 'AI_WORKFLOW', 'AUTOMATION', 'BENCHMARK-EVIDENCE', 'RETRIEVAL_EVALUATION',
  'SUPPORT_ANALYSIS_EVALUATION', 'RelayOps_MVP1-3_통합설계_v6', 'RelayOps_MVP2-3_출력물설계', 'PM_1-10단계_기준서'
];
const OLD_REF = new RegExp(`(\\S*?)(${OLD_DOC_NAMES.map((n) => n.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|')})\\.(md|pdf)`, 'gu');

/** 활성 문서 글에서 옛 기준 문서를 가리키는 줄을 찾는다. 보관 경로(…archive/…)를 붙인 인용은 허용한다. */
export function findOldDocRefs(text) {
  const hits = [];
  String(text).replace(/\r\n/g, '\n').split('\n').forEach((line, i) => {
    for (const m of line.matchAll(OLD_REF)) {
      if (!/archive\//.test(m[1])) hits.push({ line: i + 1, name: `${m[2]}.${m[3]}` });
    }
  });
  return hits;
}
