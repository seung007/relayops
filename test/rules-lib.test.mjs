import test from 'node:test';
import assert from 'node:assert/strict';
import { checkFlows, checkRecords, checkText, extractFlows, findBodyIds, matchRules, parseRule, pastMistakeRows, pathMatches } from '../scripts/rules-lib.mjs';
import { promptContext } from '../scripts/rules-check.mjs';

const rule = parseRule(`---
name: design-decisions
description: 설계
paths:
  - docs/design/**
keywords: [설계, MVP, /틀(?![렸린리])/]
---
- 고객 상태 단어: 첫 구매 · 재구매 · 경과일 · 세그먼트
- 금지 시작 문구: 문의가 오면 · 환불 요청
`);
const opts = { stateWords: ['첫 구매', '재구매', '경과일', '세그먼트'], forbiddenStarts: ['문의가 오면', '환불 요청'] };

const good = `
- ① 고객 상태: 첫 구매 후 30일, 재구매 없음
- ② 신호: 30일 경과
- ③ 판단: 소모품인가
- ④ 동작: 리마인드 메시지(회사별 문구)
- ⑤ 기록: 타임라인에 남김
- ⑥ 측정: 발송 후 14일 재구매, 비교 집단 대비
- ⑦ 결과 판정: 재구매 / 무반응 / 수신 거부
- ⑧ 다음 상태: 재구매 → 재구매 고객 세그먼트; 무반응 → 이탈 위험 흐름; 수신 거부 → 발송 제외
- ⑨ 되먹임: 상품별 주기로 기준 교체
`;

test('규칙 앞머리: 목록·한 줄 목록·정규식 단어', () => {
  assert.equal(rule.name, 'design-decisions');
  assert.deepEqual(rule.paths, ['docs/design/**']);
  assert.equal(rule.keywords.length, 3);
  assert.equal(matchRules('이 틀로 설계해', [rule])[0].words.length, 2);
  assert.equal(matchRules('그건 틀렸어', [rule]).length, 0);
});

test('경로 glob', () => {
  assert.ok(pathMatches('docs/design/a/b.md', ['docs/design/**']));
  assert.ok(!pathMatches('docs/DOMAIN.md', ['docs/design/**']));
});

test('9칸: 통과', () => {
  assert.equal(extractFlows(good).length, 1);
  assert.deepEqual(checkFlows(good, opts), []);
});

test('9칸: 출발이 사건, 갈래 누락, 칸 비움', () => {
  const bad = good
    .replace('첫 구매 후 30일, 재구매 없음', '문의가 오면 답한다')
    .replace('; 수신 거부 → 발송 제외', '')
    .replace('타임라인에 남김', '—');
  const errors = checkFlows(bad, opts);
  assert.ok(errors.some((e) => e.includes('사건')));
  assert.ok(errors.some((e) => e.includes('고객 상태 단어')));
  assert.ok(errors.some((e) => e.includes('수신 거부')));
  assert.ok(errors.some((e) => e.includes('⑤ 기록')));
});

test('9칸: 표 형식도 읽음, 코드 블록 예시는 건너뜀', () => {
  const table = good.split('\n').filter(Boolean).map((l) => l.replace(/^- (.) ([^:]+): /, '| $1 $2 | ') + ' |').join('\n');
  assert.deepEqual(checkFlows(table, opts), []);
  assert.deepEqual(checkText('```\n- ① 고객 상태: …\n```', { designRule: rule }), []);
});

const record = (over = {}) => {
  const cells = {
    조건: '설계 순서를 정할 때', 결정: '① → ⑤', 이유: '앞 결과가 뒤 입력', 예외: '없음', '함께 지킬 결정': 'D13',
    근거: '사용자 결정(2026-10-22), 원문 확인 `docs/WORK_METHOD.md`', '다시 열 조건': '막히면', 상태: '확정',
    '기각한 안': '조사 먼저', '고칠 문서': 'CLAUDE.md 2절', ...over
  };
  return ['| 칸 | 내용 |', '|---|---|', ...Object.entries(cells).filter(([, v]) => v !== null).map(([k, v]) => `| ${k} | ${v} |`)].join('\n');
};

test('결정 기록: 통과와 실패', () => {
  assert.deepEqual(checkRecords(record(), { exists: () => true }), []);
  assert.ok(checkRecords(record({ 예외: null }), {}).some((e) => e.includes("'예외' 칸이 없음")));
  assert.ok(checkRecords(record({ 근거: '조사에 따르면' }), {}).some((e) => e.includes('확인 표기')));
  assert.ok(checkRecords(record({ 근거: '원문 확인 조사 자료' }), {}).some((e) => e.includes('위치가 없음')));
  assert.ok(checkRecords(record(), { exists: () => false }).some((e) => e.includes('근거 경로가 없음')));
  assert.ok(checkRecords(record({ 상태: '진행 중' }), {}).some((e) => e.includes('상태는')));
});

test('옛 형식 결정(다시 열 조건 없음)은 검사하지 않음', () => {
  assert.deepEqual(checkRecords('| D1 | 고객군 | 이커머스 | 확정 |', {}), []);
});

test('본문 번호: 괄호·코드·제목·표 첫 칸은 허용', () => {
  const found = findBodyIds('# ADR-059\n고객 해결 비율(M-30)과 `FR-101`\n| D12 | 내용 |\nADR-058에 따라');
  assert.equal(found.length, 1);
  assert.deepEqual(found[0].ids, ['ADR-058']);
});

test('과거 실수 줄: 관련 칸 단어로 고름', () => {
  const wm = '# x\n\n## 1. 막힌 곳\n\n| # | 증상 | 관련 |\n|---|---|---|\n| 1 | 범위 | 조사 |\n| 13 | 문의 출발 | 설계·MVP |\n\n## 2. 다음\n';
  const rows = pastMistakeRows(wm, ['MVP']);
  assert.ok(rows.includes('| 13 |'));
  assert.ok(!rows.includes('| 1 | 범위'));
});

test('주입: 처음엔 전문, 다음엔 한 줄, 15번 뒤 다시 전문', () => {
  const rules = [{ ...rule, body: '설계 규칙 본문' }];
  const state = {};
  assert.ok(promptContext('MVP 정하자', rules, state, 's').text.includes('설계 규칙 본문'));
  assert.ok(promptContext('MVP 다시', rules, state, 's').text.includes('적용 중'));
  for (let i = 0; i < 13; i += 1) promptContext('안녕', rules, state, 's');
  assert.ok(promptContext('MVP 또', rules, state, 's').text.includes('설계 규칙 본문'));
  assert.equal(promptContext('점심 뭐 먹지', rules, state, 's').text, '');
});
