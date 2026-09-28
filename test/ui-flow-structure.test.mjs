import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const html = readFileSync(new URL('../public/index.html', import.meta.url), 'utf8');
const script = readFileSync(new URL('../public/app.js', import.meta.url), 'utf8');
const styles = readFileSync(new URL('../public/styles.css', import.meta.url), 'utf8');

test('상담 작업대는 목록·Flow·상시 대화·선택 상세의 구조를 유지한다', () => {
  for (const className of ['inbox-panel', 'flow-panel', 'workbench', 'conversation-panel', 'context-panel']) {
    assert.match(html, new RegExp(`class="[^"]*${className}`));
  }
  for (const step of ['CASE', 'ANALYSIS', 'POLICY', 'ACTION', 'HISTORY']) {
    assert.match(script, new RegExp(`key: '${step}'`));
  }
  assert.doesNotMatch(html, /https:\/\/unpkg\.com/);
  assert.match(html, /src="\/lucide-local\.js"/);
  assert.match(html, /id="actionDialog"/);
  assert.match(script, /function requestDecision/);
  assert.doesNotMatch(script, /window\.(confirm|prompt)/);
});

test('모바일 작업 전환과 빠른 상담 선택 보호 장치를 유지한다', () => {
  for (const view of ['LIST', 'CHAT', 'DETAIL']) {
    assert.match(html, new RegExp(`data-mobile-view="${view}"`));
    assert.match(styles, new RegExp(`data-mobile-view=\\"${view}\\"`));
  }
  assert.match(script, /const requestId = \+\+state\.selectionRequest/);
  assert.match(script, /requestId !== state\.selectionRequest \|\| id !== state\.selectedId/);
});
