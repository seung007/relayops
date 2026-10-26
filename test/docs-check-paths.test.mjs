import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { findOldDocRefs, isSourceChange, parsePorcelainZ } from '../scripts/docs-check-paths.mjs';

test('-z 출력의 한글·공백 경로를 그대로 읽는다', () => {
  const output = '?? docs/design/출력물 설계_초안.md\0 M scripts/docs-check.mjs\0';
  assert.deepEqual(parsePorcelainZ(output), ['docs/design/출력물 설계_초안.md', 'scripts/docs-check.mjs']);
});

test('이름 변경은 새 경로와 옛 경로를 모두 돌려주고, 복사는 원본을 건너뛴다', () => {
  assert.deepEqual(parsePorcelainZ('R  docs/옮긴 문서.md\0scripts/a.mjs\0'), ['docs/옮긴 문서.md', 'scripts/a.mjs']);
  assert.deepEqual(parsePorcelainZ('C  scripts/b.mjs\0scripts/a.mjs\0 M docs/x.md\0'), ['scripts/b.mjs', 'docs/x.md']);
});

test('문서·루트 진입 문서·산출물은 소스가 아니고 그 밖은 소스다', () => {
  assert.equal(isSourceChange('docs/design/출력물설계_초안.md'), false);
  assert.equal(isSourceChange('README.md'), false);
  assert.equal(isSourceChange('outputs/report.md'), false);
  assert.equal(isSourceChange('scripts/docs-check.mjs'), true);
  assert.equal(isSourceChange('.gitignore'), true);
  assert.equal(isSourceChange('apps/backend/README.md'), true);
});

test('실제 git 출력에서 한글 문서는 문서로, 소스를 문서로 옮긴 이름 변경은 소스 변경으로 분류한다', () => {
  const root = mkdtempSync(join(tmpdir(), 'docs-check-paths-'));
  const git = (...args) => execFileSync('git', ['-c', 'user.name=test', '-c', 'user.email=test@example.invalid', ...args], {
    cwd: root,
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe']
  });
  const changed = () => parsePorcelainZ(git('--no-optional-locks', 'status', '--porcelain', '-z', '--untracked-files=all'));
  try {
    git('init', '-q');
    mkdirSync(join(root, 'docs'));
    mkdirSync(join(root, 'scripts'));
    writeFileSync(join(root, 'scripts', 'a.mjs'), 'export {};\n');
    git('add', '.');
    git('commit', '-q', '-m', 'init');

    writeFileSync(join(root, 'docs', '한글 문서.md'), '# 문서\n');
    assert.deepEqual(changed(), ['docs/한글 문서.md']);
    assert.equal(changed().some(isSourceChange), false);

    git('mv', 'scripts/a.mjs', 'docs/옮긴 문서.md');
    const files = changed();
    assert.ok(files.includes('scripts/a.mjs'));
    assert.equal(files.some(isSourceChange), true);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('옛 문서 격리: 활성 문서의 옛 기준 문서 경로는 잡고, 보관 경로 인용은 허용', () => {
  const hits = findOldDocRefs('기준은 `docs/REQUIREMENTS.md`\n근거 `docs/archive/옛기준/CONTRACTS.md` 631행\n설계서 3부');
  assert.deepEqual(hits, [{ line: 1, name: 'REQUIREMENTS.md' }]);
  assert.equal(findOldDocRefs('`../PM_1-10단계_기준서.md`').length, 1);
  assert.equal(findOldDocRefs('`docs/archive/relayops-expansion/PM_1-10단계_기준서.md`').length, 0);
});
