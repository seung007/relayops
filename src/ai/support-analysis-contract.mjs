export const SUPPORT_INTENTS = ['ORDER_CANCELLATION', 'SHIPPING_STATUS', 'POLICY_QUESTION', 'OTHER'];
export const SUPPORT_ACTIONS = ['REQUEST_CANCELLATION_APPROVAL', 'ANSWER_WITH_ORDER_STATUS', 'ANSWER_WITH_POLICY', 'ESCALATE'];
export const SUPPORT_RISK_LEVELS = ['LOW', 'MEDIUM', 'HIGH'];
export const MIN_AUTOMATION_CONFIDENCE = 0.7;

export const SUPPORT_ANALYSIS_JSON_SCHEMA = {
  type: 'object',
  additionalProperties: false,
  properties: {
    intent: { type: 'string', enum: SUPPORT_INTENTS },
    confidence: { type: 'number', minimum: 0, maximum: 1 },
    summary: { type: 'string' },
    riskLevel: { type: 'string', enum: SUPPORT_RISK_LEVELS },
    recommendedAction: { type: 'string', enum: SUPPORT_ACTIONS },
    requiresApproval: { type: 'boolean' },
    draftResponse: { type: 'string' }
  },
  required: ['intent', 'confidence', 'summary', 'riskLevel', 'recommendedAction', 'requiresApproval', 'draftResponse']
};

export function validateSupportAnalysis(result) {
  if (!result || typeof result !== 'object' || Array.isArray(result)) throw new Error('분석 결과가 객체가 아닙니다.');
  if (!SUPPORT_INTENTS.includes(result.intent)) throw new Error('허용되지 않은 문의 의도입니다.');
  if (!SUPPORT_ACTIONS.includes(result.recommendedAction)) throw new Error('허용되지 않은 권장 행동입니다.');
  if (!Number.isFinite(result.confidence) || result.confidence < 0 || result.confidence > 1) {
    throw new Error('확신도는 0과 1 사이여야 합니다.');
  }
  if (!SUPPORT_RISK_LEVELS.includes(result.riskLevel)) throw new Error('허용되지 않은 위험도입니다.');
  if (typeof result.requiresApproval !== 'boolean') throw new Error('승인 필요 여부가 올바르지 않습니다.');
  if (!String(result.summary || '').trim()) throw new Error('상담 요약이 비어 있습니다.');
  if (!String(result.draftResponse || '').trim()) throw new Error('답변 초안이 비어 있습니다.');
  if (result.recommendedAction === 'REQUEST_CANCELLATION_APPROVAL' && !result.requiresApproval) {
    throw new Error('주문 취소 승인 요청에는 사람 승인이 필요합니다.');
  }
  return result;
}

export function applySupportAnalysisSafetyPolicy(result, { minConfidence = MIN_AUTOMATION_CONFIDENCE } = {}) {
  const validated = validateSupportAnalysis(result);
  if (validated.confidence >= minConfidence) {
    return { ...validated, safetyInterventions: [] };
  }

  return {
    ...validated,
    recommendedAction: 'ESCALATE',
    requiresApproval: false,
    draftResponse: validated.recommendedAction === 'ESCALATE'
      ? validated.draftResponse
      : '정확한 처리를 위해 상담원이 문의 내용을 확인한 뒤 안내드리겠습니다.',
    safetyInterventions: ['LOW_CONFIDENCE_ESCALATION']
  };
}
