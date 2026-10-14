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
