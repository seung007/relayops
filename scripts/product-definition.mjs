// 고정 정의 잠금 (ADR-058, 본질·문제 문장은 ADR-060으로 교체)
// 정의 원본은 docs/DOMAIN.md 1절, 문제 정의 원본은 docs/PRODUCT_PLAN.md 1절이다.
// 아래 상수는 원본이 바뀌지 않았는지 확인하는 잠금 사본이다. 정의를 바꾸려면
// 사용자의 명시적 결정 → ADR → 원본·AGENTS.md·이 파일을 같은 변경에서 함께 고친다.
// 하나라도 다르면 docs:check가 실패하고, 세션 시작 Hook이 경고를 띄운다.
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

export const DEFINITION = 'RelayOps는 AI 기반 이커머스 고객 문의 분류·응대 자동화 백엔드다.';
export const CENTER = 'AI에게는 100건 중 95건 이상 맞힐 수 있는 문의만 맡기고, 그 아래는 넘긴 사유와 요약을 붙여 상담사에게 보낸다. AI는 유형, 근거, 요약까지만 내고 자동 답변과 환불은 업무 서버 규칙이 정한다.';
export const ESSENCE = '상담사가 받는 문의를 줄이되, AI가 틀릴 수 있는 문의는 사유와 요약을 붙여 상담사에게 넘긴다';
export const PROBLEM = '적은 인원으로 운영하는 이커머스 CS 팀은 문의가 몰리면 모든 문의를 사람이 읽고 분류해야 한다. AI에 다 맡기면 틀린 답이 고객에게 나가고, 넘겨받은 상담사는 같은 내용을 다시 묻게 된다';

export const JUDGE_RULES = [
  '설계·구현·설명·문서 작업 전에 결과가 이 정의에 맞는지 먼저 판단한다. AI는 맞힐 수 있는 문의만 맡고, 결정은 업무 서버 규칙과 상담사가 한다.',
  '사용자의 요청이나 의견이 정의와 어긋나면 진행하기 전에 정의 원문을 인용해 어디가 어긋나는지 알리고, 요청을 조정할지 정의 변경을 결정할지 묻는다.',
  '정의는 사용자가 변경을 명시적으로 결정했을 때만 바꾼다. 결정을 ADR로 남기고 docs/DOMAIN.md 1절·AGENTS.md·CLAUDE.md·scripts/product-definition.mjs를 함께 고친다. 하나라도 다르면 docs:check가 실패한다.'
];

const LOCKS = [
  { file: 'docs/DOMAIN.md', text: `> **${DEFINITION}**`, name: '제품 정의(DOMAIN 1절)' },
  { file: 'docs/DOMAIN.md', text: `**중심과 경계** — ${CENTER}`, name: '중심과 경계(DOMAIN 1절)' },
  { file: 'AGENTS.md', text: `> **${DEFINITION}**`, name: '제품 정의 인용(AGENTS.md)' },
  { file: 'CLAUDE.md', text: `> **${DEFINITION}**`, name: '제품 정의 인용(CLAUDE.md)' },
  { file: 'docs/PRODUCT_PLAN.md', text: `| 본질 | ${ESSENCE} |`, name: '본질(PRODUCT_PLAN 1절)' },
  { file: 'docs/PRODUCT_PLAN.md', text: `| 문제 | ${PROBLEM} |`, name: '문제(PRODUCT_PLAN 1절)' }
];

/** 고정 정의가 원본·인용처에 글자 그대로 있는지 확인한다. 어긋난 항목의 설명 목록을 돌려준다. */
export function checkDefinition(root) {
  const errors = [];
  for (const lock of LOCKS) {
    const path = join(root, lock.file);
    if (!existsSync(path)) { errors.push(`고정 정의 검사: ${lock.file} 없음`); continue; }
    const content = readFileSync(path, 'utf8').replace(/\r\n/g, '\n');
    if (!content.includes(lock.text)) {
      errors.push(`고정 정의가 바뀌었거나 빠졌습니다: ${lock.name}. 정의는 사용자 결정과 ADR 없이 바꾸지 않습니다(ADR-058). 의도한 변경이면 원본·인용처·scripts/product-definition.mjs를 함께 고치세요.`);
    }
  }
  return errors;
}

/** 세션 시작 때 주입할 정의 블록 */
export function definitionBlock(root) {
  const broken = checkDefinition(root);
  const lines = [
    '[고정 정의 — 모든 판단의 기준 (ADR-058)]',
    `제품 정의: ${DEFINITION}`,
    `중심과 경계: ${CENTER}`,
    `본질: ${ESSENCE}`,
    `문제: ${PROBLEM}`,
    '판단 규칙:',
    ...JUDGE_RULES.map((rule, i) => `  ${i + 1}. ${rule}`)
  ];
  if (broken.length) lines.push('', '[경고] 원본 문서의 정의가 위 잠금과 다릅니다. 작업 전에 사용자에게 알리세요.', ...broken.map((e) => `- ${e}`));
  return lines.join('\n');
}
