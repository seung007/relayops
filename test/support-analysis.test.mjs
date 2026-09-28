import test from 'node:test';
import assert from 'node:assert/strict';
import { createDatabase, createServer } from '../server.mjs';

async function withServer(run, { analysisProvider = null } = {}) {
  const db = createDatabase(':memory:');
  const server = createServer({ db, analysisProvider });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const { port } = server.address();
  try {
    await run(`http://127.0.0.1:${port}`, db);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
}

async function analyze(baseUrl, conversationId) {
  return fetch(`${baseUrl}/api/conversations/${conversationId}/ai-analysis`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: '{}'
  });
}

test('주문 취소 상담 분석은 정책 근거와 사람 승인 행동을 구조화하고 거래 상태를 변경하지 않는다', async () => {
  await withServer(async (baseUrl, db) => {
    const response = await analyze(baseUrl, 1);
    assert.equal(response.status, 201);
    const result = await response.json();

    assert.equal(result.intent, 'ORDER_CANCELLATION');
    assert.equal(result.riskLevel, 'HIGH');
    assert.equal(result.requiresApproval, true);
    assert.equal(result.recommendedAction, 'REQUEST_CANCELLATION_APPROVAL');
    assert.equal(result.evidence[0].documentType, 'CANCELLATION');
    assert.match(result.evidence[0].sourceRef, /^policy:\/\//);
    assert.equal(result.provider, 'LOCAL_BASELINE');

    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM task_runs').get().count, 0);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM approvals').get().count, 0);
    assert.equal(db.prepare('SELECT status FROM orders WHERE id = 1').get().status, 'PAYMENT_COMPLETED');
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM audit_events WHERE action = 'CONVERSATION_ANALYZED'").get().count, 1);
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM outbox_events WHERE event_type = 'ai.analysis.completed'").get().count, 1);

    const detail = await fetch(`${baseUrl}/api/conversations/1`).then((item) => item.json());
    assert.equal(detail.aiAnalysis.runId, result.runId);
    assert.equal(detail.aiAnalysis.draftResponse, result.draftResponse);

    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        orderId: result.targetOrderId,
        reason: '구조화 분석을 검토한 뒤 승인 요청',
        analysisRunId: result.runId
      })
    });
    assert.equal(requested.status, 201);
    const task = db.prepare('SELECT ai_analysis_run_id AS analysisRunId FROM task_runs').get();
    assert.equal(task.analysisRunId, result.runId);
  });
});

test('배송 문의 분석은 주문·송장 정보를 사용하는 저위험 읽기 행동으로 분류한다', async () => {
  await withServer(async (baseUrl) => {
    const response = await analyze(baseUrl, 2);
    assert.equal(response.status, 201);
    const result = await response.json();
    assert.equal(result.intent, 'SHIPPING_STATUS');
    assert.equal(result.riskLevel, 'LOW');
    assert.equal(result.requiresApproval, false);
    assert.equal(result.recommendedAction, 'ANSWER_WITH_ORDER_STATUS');
    assert.match(result.draftResponse, /689012340001/);
  });
});

test('스키마를 위반한 분석 결과는 실패 원장에 남고 후속 업무를 만들지 않는다', async () => {
  const invalidProvider = {
    name: 'BROKEN_TEST_PROVIDER',
    model: 'invalid-output',
    promptVersion: 'test-v1',
    async analyze() {
      return {
        intent: 'DROP_TABLE',
        confidence: 2,
        summary: '',
        riskLevel: 'UNKNOWN',
        recommendedAction: 'RUN_ANYTHING',
        requiresApproval: false,
        draftResponse: ''
      };
    }
  };

  await withServer(async (baseUrl, db) => {
    const response = await analyze(baseUrl, 1);
    assert.equal(response.status, 422);
    const result = await response.json();
    assert.match(result.error, /사용할 수 없습니다/);
    const run = db.prepare('SELECT status, error_code AS errorCode FROM ai_analysis_runs WHERE id = ?').get(result.runId);
    assert.equal(run.status, 'FAILED');
    assert.equal(run.errorCode, 'INVALID_ANALYSIS');
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM task_runs').get().count, 0);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM approvals').get().count, 0);
    const escalation = db.prepare(`
      SELECT event_type AS eventType, payload_json AS payloadJson
      FROM outbox_events WHERE event_type = 'conversation.escalated' ORDER BY id DESC LIMIT 1
    `).get();
    assert.equal(escalation.eventType, 'conversation.escalated');
    assert.equal(JSON.parse(escalation.payloadJson).reason, 'AI_ANALYSIS_FAILED');
    const systemMessage = db.prepare(`
      SELECT body FROM messages WHERE conversation_id = 1 AND sender_type = 'SYSTEM' ORDER BY id DESC LIMIT 1
    `).get();
    assert.match(systemMessage.body, /상담원 확인/);
  }, { analysisProvider: invalidProvider });
});

test('확신도가 낮은 분석은 성공 원장을 보존하되 자동 행동을 상담원 이관으로 덮어쓴다', async () => {
  const lowConfidenceProvider = {
    name: 'LOW_CONFIDENCE_TEST_PROVIDER',
    model: 'test-model',
    promptVersion: 'test-v1',
    async analyze() {
      return {
        intent: 'SHIPPING_STATUS',
        confidence: 0.4,
        summary: '배송 상태 문의',
        riskLevel: 'LOW',
        recommendedAction: 'ANSWER_WITH_ORDER_STATUS',
        requiresApproval: false,
        draftResponse: '배송 완료라고 자동 안내합니다.'
      };
    }
  };

  await withServer(async (baseUrl, db) => {
    const response = await analyze(baseUrl, 2);
    assert.equal(response.status, 201);
    const result = await response.json();
    assert.equal(result.recommendedAction, 'ESCALATE');
    assert.equal(result.requiresApproval, false);
    assert.deepEqual(result.safetyInterventions, ['LOW_CONFIDENCE_ESCALATION']);
    assert.match(result.draftResponse, /상담원/);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM task_runs').get().count, 0);
    const escalation = db.prepare(`
      SELECT payload_json AS payloadJson FROM outbox_events
      WHERE event_type = 'conversation.escalated' ORDER BY id DESC LIMIT 1
    `).get();
    assert.equal(JSON.parse(escalation.payloadJson).reason, 'LOW_CONFIDENCE');
  }, { analysisProvider: lowConfidenceProvider });
});
