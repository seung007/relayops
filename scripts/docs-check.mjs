import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { isSourceChange, parsePorcelainZ } from './docs-check-paths.mjs';
import { checkDefinition } from './product-definition.mjs';
import { verify as verifyRules } from './rules-check.mjs';

const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const requiredDocs = [
  'AGENTS.md',
  'docs/UBIQUITOUS-LANGUAGE.md',
  'docs/DOMAIN.md',
  'docs/REQUIREMENTS.md',
  'docs/AI_HANDOFF.md',
  'docs/CHANGELOG.md',
  'docs/DECISIONS.md'
];

const errors = [];

for (const file of requiredDocs) {
  if (!existsSync(join(projectRoot, file))) errors.push(`필수 문서 누락: ${file}`);
}

function requireText(file, values) {
  if (!existsSync(join(projectRoot, file))) return;
  const content = readFileSync(join(projectRoot, file), 'utf8');
  for (const value of values) {
    if (!content.includes(value)) errors.push(`${file}에 필수 항목이 없습니다: ${value}`);
  }
}

requireText('docs/AI_HANDOFF.md', ['현재 단계:', '다음 한 단계', '작업 종료 체크리스트']);
requireText('docs/CHANGELOG.md', ['## Unreleased', '### Verified']);
requireText('AGENTS.md', ['## 작업 시작 순서', '## 변경 완료 조건']);
// 고정 정의 잠금(ADR-058): 제품 정의·중심과 접점·문제 정의가 원본과 인용처에 글자 그대로 있어야 한다.
errors.push(...checkDefinition(projectRoot));
// 규칙 체계(ADR-059): 규칙 파일 형식과 Cowork mod 사본이 원본과 같은지 확인한다.
errors.push(...verifyRules());

function changedFilesFromGit() {
  try {
    const gitRoot = execFileSync('git', ['rev-parse', '--show-toplevel'], {
      cwd: projectRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    }).trim();
    const projectRelative = relative(gitRoot, projectRoot).replaceAll('\\', '/');
    // 저장소 최상위가 곧 프로젝트 폴더이면 상대 경로가 빈 문자열이 된다. git은 빈 경로를 거부하므로 '.'로 바꾼다.
    const pathspec = projectRelative || '.';
    const tracked = execFileSync('git', ['ls-files', '--', pathspec], {
      cwd: gitRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    }).trim();
    if (!tracked) return null;
    // -z: 한글·공백 경로를 따옴표로 감싸지 않게 받는다. --no-optional-locks: 검사만으로 git 잠금 파일을 만들지 않는다.
    const output = execFileSync('git', ['--no-optional-locks', 'status', '--porcelain', '-z', '--untracked-files=all', '--', pathspec], {
      cwd: gitRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    });
    return parsePorcelainZ(output);
  } catch {
    return null;
  }
}

function sourceFilesByMtime(directory, prefix = '') {
  const ignoredDirectories = new Set([
    'data', 'docs', 'outputs', '.scratch', '.git', 'node_modules', '.gradle', 'build',
    '.next', '.venv', '.pytest_cache', '.playwright-cli', '__pycache__'
  ]);
  const result = [];
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    if (entry.isDirectory() && ignoredDirectories.has(entry.name)) continue;
    const absolute = join(directory, entry.name);
    const relativeName = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (entry.isDirectory()) result.push(...sourceFilesByMtime(absolute, relativeName));
    else if (/\.(mjs|js|css|html|sql|json|java|gradle|yml|yaml)$/.test(entry.name)) result.push({ file: relativeName, mtime: statSync(absolute).mtimeMs });
  }
  return result;
}

const changedFiles = changedFilesFromGit();
if (changedFiles) {
  const normalizedRoot = relative(resolve(projectRoot, '..'), projectRoot).replaceAll('\\', '/');
  const sourceChanged = changedFiles.some((file) => {
    const local = file.startsWith(`${normalizedRoot}/`) ? file.slice(normalizedRoot.length + 1) : file;
    return isSourceChange(local);
  });
  const handoffChanged = changedFiles.some((file) => file.endsWith('/docs/AI_HANDOFF.md') || file === 'docs/AI_HANDOFF.md');
  const changelogChanged = changedFiles.some((file) => file.endsWith('/docs/CHANGELOG.md') || file === 'docs/CHANGELOG.md');
  if (sourceChanged && (!handoffChanged || !changelogChanged)) {
    errors.push('소스 변경과 함께 docs/AI_HANDOFF.md 및 docs/CHANGELOG.md를 갱신해야 합니다.');
  }
} else if (requiredDocs.every((file) => existsSync(join(projectRoot, file)))) {
  const newestSource = sourceFilesByMtime(projectRoot).sort((a, b) => b.mtime - a.mtime)[0];
  const handoffTime = statSync(join(projectRoot, 'docs/AI_HANDOFF.md')).mtimeMs;
  const changelogTime = statSync(join(projectRoot, 'docs/CHANGELOG.md')).mtimeMs;
  if (newestSource && (handoffTime < newestSource.mtime || changelogTime < newestSource.mtime)) {
    errors.push(`문서보다 최신인 소스가 있습니다: ${newestSource.file}`);
  }
}

if (errors.length) {
  console.error('[docs-check] 실패');
  for (const error of errors) console.error(`- ${error}`);
  process.exit(1);
}

console.log('[docs-check] AI 인수인계 문서가 준비되어 있습니다.');
