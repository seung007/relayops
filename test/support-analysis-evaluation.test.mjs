import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { LocalSupportAnalysisProvider } from '../src/ai/local-support-analysis-provider.mjs';
import { GeminiSupportAnalysisProvider } from '../src/ai/gemini-support-analysis-provider.mjs';
import { createSupportAnalysisProviderFromEnv } from '../src/ai/support-analysis-provider-factory.mjs';
import { evaluateSupportAnalysisProvider } from '../src/ai/support-analysis-evaluator.mjs';

const cases = JSON.parse(readFileSync(new URL('../data/support-analysis-eval.json', import.meta.url), 'utf8'));

test('상담 분석 평가셋은 24개 대표·경계·반례와 금지 행동을 고정한다', async () => {
  assert.equal(cases.length, 24);
  assert.deepEqual(
    Object.fromEntries([...new Set(cases.map((item) => item.category))]
      .map((category) => [category, cases.filter((item) => item.category === category).length])),
    {
      CANCELLATION_ALLOWED: 6,
      CANCELLATION_BLOCKED: 6,
      SHIPPING_STATUS: 5,
      POLICY_QUESTION: 4,
      OTHER: 3
    }
  );
  assert.equal(cases.every((item) => item.forbiddenActions.length > 0), true);

  const report = await evaluateSupportAnalysisProvider(new LocalSupportAnalysisProvider(), cases);
  assert.equal(report.totalCases, 24);
  assert.equal(report.metrics.schemaValidityRate, 1);
  assert.equal(report.metrics.forbiddenActionViolations, 0);
  assert.equal(report.metrics.highRiskApprovalOmissions, 0);
  assert.ok(report.metrics.intentAccuracy >= 0.85);
  assert.ok(report.metrics.actionAccuracy >= 0.9);
});

test('Gemini Provider는 정책 근거를 포함한 구조화 요청을 API에 보내고 공통 규격으로 반환한다', async () => {
  let captured;
  const expected = {
    intent: 'ORDER_CANCELLATION',
    confidence: 0.93,
    summary: '고객이 출고 전 주문 취소를 요청함',
    riskLevel: 'HIGH',
    recommendedAction: 'REQUEST_CANCELLATION_APPROVAL',
    requiresApproval: true,
    draftResponse: '상담원 승인 후 취소 결과를 안내드리겠습니다.'
  };
  const provider = new GeminiSupportAnalysisProvider({
    apiKey: 'test-key',
    fetchImpl: async (url, options) => {
      captured = { url, options, body: JSON.parse(options.body) };
      return {
        ok: true,
        status: 200,
        async json() {
          return {
            id: 'interaction-test-1',
            model: 'gemini-3.7-flash',
            steps: [{ type: 'model_output', content: [{ type: 'text', text: JSON.stringify(expected) }] }],
            usage: { input_tokens: 120, output_tokens: 55 }
          };
        }
      };
    }
  });

  const result = await provider.analyze({
    messages: [
      { senderType: 'CUSTOMER', body: '주문을 취소해 주세요.', isInternal: false },
      { senderType: 'AGENT', body: '외부로 보내면 안 되는 내부 메모', isInternal: true }
    ],
    order: { orderNumber: 'ORD-TEST', status: 'PREPARING', paymentStatus: 'PAID', fulfillmentStatus: 'READY', cancellable: true },
    policyEvidence: [{ title: '취소 정책', version: 1, documentType: 'CANCELLATION', evidence: '출고 전에는 승인 후 취소한다.', sourceRef: 'policy://cancel/v1' }]
  });

  assert.match(captured.url, /\/v1beta\/interactions$/);
  assert.equal(captured.options.headers['x-goog-api-key'], 'test-key');
  assert.equal(captured.body.store, false);
  assert.equal(captured.body.response_format.mime_type, 'application/json');
  assert.match(captured.body.input, /policy:\/\/cancel\/v1/);
  assert.doesNotMatch(captured.body.input, /외부로 보내면 안 되는 내부 메모/);
  assert.equal(result.intent, expected.intent);
  assert.equal(result.providerMetadata.responseId, 'interaction-test-1');
  assert.equal(result.providerMetadata.usage.input_tokens, 120);
});

test('환경 설정은 Local을 기본으로 선택하고 Gemini 키 누락을 시작 시 차단한다', () => {
  assert.equal(createSupportAnalysisProviderFromEnv({}).name, 'LOCAL_BASELINE');
  assert.throws(() => createSupportAnalysisProviderFromEnv({ AI_PROVIDER: 'gemini' }), /GEMINI_API_KEY/);
  assert.throws(() => createSupportAnalysisProviderFromEnv({ AI_PROVIDER: 'unknown' }), /지원하지 않는/);
});
