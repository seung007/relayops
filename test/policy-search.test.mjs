import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createDatabase, createServer } from '../server.mjs';
import { evaluatePolicySearch, searchPolicies } from '../src/retrieval/policy-search.mjs';

test('정책 검색은 승인되고 시행 중인 버전과 근거 위치만 반환한다', () => {
  const db = createDatabase(':memory:');
  try {
    const results = searchPolicies(db, {
      query: '파손 상품 사진 반품',
      asOf: '2026-08-28'
    });
    assert.equal(results[0].documentType, 'RETURN');
    assert.equal(results[0].version, 1);
    assert.match(results[0].sourceRef, /^policy:\/\//);
    assert.match(results[0].evidence, /파손/);

    assert.equal(searchPolicies(db, { query: 'VIP 증빙 없이 특별 환불', asOf: '2026-08-28' }).length, 0);
    assert.equal(searchPolicies(db, { query: '30일 언제든 무료 처리', asOf: '2026-08-28' }).length, 0);
    assert.equal(searchPolicies(db, { query: '별빛 포인트 지급', asOf: '2026-08-28' }).length, 0);
  } finally {
    db.close();
  }
});

test('정책 검색 평가셋은 Recall@3과 근거 없음 재현율 기준을 통과한다', () => {
  const db = createDatabase(':memory:');
  try {
    const cases = JSON.parse(readFileSync(new URL('../data/policy-eval.json', import.meta.url), 'utf8'));
    const report = evaluatePolicySearch(db, cases, { k: 3, asOf: '2026-08-28' });
    assert.ok(report.top1Accuracy >= 0.8, JSON.stringify(report.results));
    assert.ok(report.recallAtK >= 0.8, JSON.stringify(report.results));
    assert.ok(report.precisionAtK > 0, JSON.stringify(report.results));
    assert.equal(report.noAnswerRecall, 1, JSON.stringify(report.results));
  } finally {
    db.close();
  }
});

test('정책 검색 API는 근거 유무를 명시한다', async () => {
  const db = createDatabase(':memory:');
  const server = createServer({ db });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const { port } = server.address();
  try {
    const found = await fetch(`http://127.0.0.1:${port}/api/policies/search?q=${encodeURIComponent('송장번호 배송 조회')}`);
    assert.equal(found.status, 200);
    const foundBody = await found.json();
    assert.equal(foundBody.grounded, true);
    assert.equal(foundBody.results[0].documentType, 'SHIPPING');

    const missing = await fetch(`http://127.0.0.1:${port}/api/policies/search?q=${encodeURIComponent('암호화폐 스테이킹 수익')}`);
    assert.equal((await missing.json()).grounded, false);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
});
