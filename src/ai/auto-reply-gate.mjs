import { MIN_AUTOMATION_CONFIDENCE, SUPPORT_INTENTS, SUPPORT_ACTIONS } from './support-analysis-contract.mjs';

// docs/REQUIREMENTS.md 3.1절 R1-1 ~ R1-7.
// 7개 조건을 모두 만족할 때만 AI가 고객에게 직접 답변한다.
// 하나라도 미달하면 자동 전송하지 않고 사유 코드와 함께 사람에게 넘긴다.
export const AUTO_REPLY_INTENTS = new Set(['SHIPPING_STATUS', 'POLICY_QUESTION']);
export const AUTO_REPLY_ACTIONS = new Set(['ANSWER_WITH_ORDER_STATUS', 'ANSWER_WITH_POLICY']);
export const ORDER_DEPENDENT_INTENTS = new Set(['SHIPPING_STATUS']);
export const AUTO_REPLY_LIMIT_PER_CASE = 1;

export function evaluateAutoReplyGate(db, { conversationId, analysis }) {
  const conversation = db.prepare(`
    SELECT id, customer_id AS customerId, status,
           auto_reply_blocked AS autoReplyBlocked, auto_reply_count AS autoReplyCount
    FROM conversations WHERE id = ? AND organization_id = 1
  `).get(conversationId);
  if (!conversation) {
    return {
      allowed: false,
      reasonCode: 'MISSING_CONTEXT',
      failedCondition: 'R1-3',
      detail: '상담을 찾을 수 없습니다.',
      conditions: []
    };
  }

  const evidence = Array.isArray(analysis?.evidence) ? analysis.evidence : [];
  const groundedEvidence = evidence.filter((item) => item && item.sourceRef);

  const conditions = [
    {
      id: 'R1-1',
      label: '읽기 전용 의도',
      passed: AUTO_REPLY_INTENTS.has(analysis?.intent),
      reasonCode: 'UNCLASSIFIED',
      detail: `intent=${analysis?.intent ?? 'null'}`
    },
    {
      id: 'R1-2',
      label: '거래 상태 불변',
      passed: analysis?.requiresApproval === false && AUTO_REPLY_ACTIONS.has(analysis?.recommendedAction),
      reasonCode: 'UNCLASSIFIED',
      detail: `requiresApproval=${analysis?.requiresApproval}, action=${analysis?.recommendedAction ?? 'null'}`
    },
    {
      id: 'R1-3',
      label: '고객·대상 주문 확정 식별',
      // 주문에 의존하는 의도만 주문 특정을 요구한다. 정책 안내는 고객 식별로 충분하다.
      passed: Number.isInteger(conversation.customerId)
        && (!ORDER_DEPENDENT_INTENTS.has(analysis?.intent) || Number.isInteger(analysis?.targetOrderId)),
      reasonCode: 'MISSING_CONTEXT',
      detail: `customerId=${conversation.customerId}, targetOrderId=${analysis?.targetOrderId ?? 'null'}`
    },
    {
      id: 'R1-4',
      label: '승인·시행 중 정책 근거 1건 이상',
      passed: groundedEvidence.length > 0,
      reasonCode: 'NO_POLICY_EVIDENCE',
      detail: `evidenceCount=${groundedEvidence.length}`
    },
    {
      id: 'R1-5',
      label: 'JSON 계약 충족',
      passed: SUPPORT_INTENTS.includes(analysis?.intent)
        && SUPPORT_ACTIONS.includes(analysis?.recommendedAction)
        && typeof analysis?.draftResponse === 'string'
        && analysis.draftResponse.trim().length > 0,
      reasonCode: 'INVALID_AI_OUTPUT',
      detail: `draftResponseLength=${String(analysis?.draftResponse ?? '').trim().length}`
    },
    {
      id: 'R1-6',
      label: `확신도 ${MIN_AUTOMATION_CONFIDENCE} 이상`,
      passed: Number.isFinite(analysis?.confidence) && analysis.confidence >= MIN_AUTOMATION_CONFIDENCE,
      reasonCode: 'LOW_CONFIDENCE',
      detail: `confidence=${analysis?.confidence ?? 'null'}`
    },
    {
      id: 'R1-7',
      label: '자동 처리 상한 미초과',
      passed: conversation.autoReplyBlocked === 0 && conversation.autoReplyCount < AUTO_REPLY_LIMIT_PER_CASE,
      reasonCode: conversation.autoReplyBlocked === 1 ? 'CUSTOMER_REJECTED_RESOLUTION' : 'AUTO_REPLY_LIMIT_REACHED',
      detail: `autoReplyBlocked=${conversation.autoReplyBlocked}, autoReplyCount=${conversation.autoReplyCount}`
    }
  ];

  const failed = conditions.find((condition) => !condition.passed);
  if (!failed) {
    return {
      allowed: true,
      reasonCode: null,
      failedCondition: null,
      detail: null,
      conditions,
      evidence: groundedEvidence
    };
  }
  return {
    allowed: false,
    reasonCode: failed.reasonCode,
    failedCondition: failed.id,
    detail: `${failed.label} 미달 (${failed.detail})`,
    conditions,
    evidence: groundedEvidence
  };
}
