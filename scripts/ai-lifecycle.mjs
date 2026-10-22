import { appendFileSync, mkdirSync, readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { definitionBlock } from './product-definition.mjs';

const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const mode = process.argv[2] || 'saas-enter';
const runtimeDir = join(projectRoot, 'data', 'runtime');
const runtimeLog = join(runtimeDir, 'lifecycle.ndjson');
const autoLog = join(projectRoot, 'docs', 'AUTO_LOG.md');

function now() {
  return new Date().toISOString();
}

function logRuntime(event, detail = {}) {
  mkdirSync(runtimeDir, { recursive: true });
  appendFileSync(runtimeLog, `${JSON.stringify({ at: now(), event, ...detail })}\n`, 'utf8');
}

function runDocsCheck() {
  return spawnSync(process.execPath, [join(projectRoot, 'scripts', 'docs-check.mjs')], {
    cwd: projectRoot,
    encoding: 'utf8'
  });
}

/** AI_HANDOFF.md에서 "## 구현 진행 기록" 절만 뺀다. 그 절이 없으면 전체를 돌려준다. */
export function handoffNow(text) {
  const t = text.replace(/\r\n/g, '\n');
  const parts = t.split(/\n(?=## )/);
  return parts.filter((p) => !p.startsWith('## 구현 진행 기록')).join('\n');
}

async function readStdinJson() {
  let input = '';
  for await (const chunk of process.stdin) input += chunk;
  if (!input.trim()) return {};
  try {
    return JSON.parse(input);
  } catch {
    return {};
  }
}

if (mode === 'saas-enter') {
  const check = runDocsCheck();
  if (check.status !== 0) {
    process.stderr.write(check.stderr || check.stdout || '[lifecycle] 문서 검사 실패\n');
    process.exit(check.status || 1);
  }
  logRuntime('saas.enter', { command: process.env.npm_lifecycle_event || 'manual' });
  console.log('[lifecycle] AI 인수인계 문서 확인 완료 · 다음 작업: 사람 사용성 평가 또는 Gemini 실측');
} else if (mode === 'session-start') {
  logRuntime('ai.session.started');
  const handoff = readFileSync(join(projectRoot, 'docs', 'AI_HANDOFF.md'), 'utf8');
  // 고정 정의를 인수인계보다 먼저 주입한다(ADR-058). 모든 판단은 이 정의를 기준으로 한다.
  // 인수인계에서 "구현 진행 기록"(날짜별 구현·시험 일지)만 빼고 넣는다(ADR-059). 일지는 필요할 때 파일에서 읽는다.
  console.log(`${definitionBlock(projectRoot)}\n\nRelayOps 프로젝트 문맥입니다. AGENTS.md 규칙을 준수하세요.\n\n${handoffNow(handoff)}\n\n(구현 진행 기록은 docs/AI_HANDOFF.md에서 필요할 때 읽음)`);
} else if (mode === 'file-changed') {
  const input = await readStdinJson();
  const filePath = input?.tool_input?.file_path || input?.tool_input?.path || 'unknown';
  const absolute = filePath === 'unknown' ? null : resolve(filePath);
  const insideProject = absolute && (absolute === projectRoot || absolute.startsWith(`${projectRoot}\\`) || absolute.startsWith(`${projectRoot}/`));
  const displayPath = insideProject ? relative(projectRoot, absolute).replaceAll('\\', '/') : filePath;
  if (displayPath !== 'docs/AUTO_LOG.md') {
    appendFileSync(autoLog, `- ${now()} · changed · \`${displayPath}\`\n`, 'utf8');
  }
  logRuntime('ai.file.changed', { file: displayPath });
  console.log('변경 흔적을 기록했습니다. 작업 종료 전 AI_HANDOFF.md와 CHANGELOG.md를 갱신하세요.');
} else if (mode === 'stop') {
  const input = await readStdinJson();
  if (input?.stop_hook_active) {
    logRuntime('ai.session.stop-check-skipped', { reason: 'stop-hook-already-active' });
    process.exit(0);
  }
  const check = runDocsCheck();
  logRuntime('ai.session.stop-check', { passed: check.status === 0 });
  if (check.status !== 0) {
    console.log(JSON.stringify({
      decision: 'block',
      reason: '코드 변경에 비해 AI 인수인계 문서가 오래되었습니다. docs/AI_HANDOFF.md와 docs/CHANGELOG.md를 갱신하고 npm run docs:check 및 npm test를 실행하세요.'
    }));
  }
} else {
  console.error(`[lifecycle] 알 수 없는 모드: ${mode}`);
  process.exit(1);
}
