import test from 'node:test';
import assert from 'node:assert/strict';
import { createDatabase, createServer } from '../server.mjs';

async function withServer(run) {
  const db = createDatabase(':memory:');
  const server = createServer({ db });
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

async function postJson(url, body = {}) {
  const response = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  return { response, body: await response.json() };
}

test('서비스 E2E: 고객 문의 분석부터 사람 승인, 제한 Tool 실행, 감사 원장까지 연결된다', async () => {
  await withServer(async (baseUrl, db) => {
    const analysisResult = await postJson(`${baseUrl}/api/conversations/1/ai-analysis`);
    assert.equal(analysisResult.response.status, 201);
    assert.equal(analysisResult.body.recommendedAction, 'REQUEST_CANCELLATION_APPROVAL');
    assert.equal(analysisResult.body.requiresApproval, true);

    const orderBeforeApproval = db.prepare(`
      SELECT o.status, p.status AS paymentStatus
      FROM orders o
      JOIN payments p ON p.order_id = o.id
      WHERE o.id = ?
    `).get(analysisResult.body.targetOrderId);
    assert.equal(orderBeforeApproval.status, 'PAYMENT_COMPLETED');
    assert.equal(orderBeforeApproval.paymentStatus, 'PAID');

    const requestResult = await postJson(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      orderId: analysisResult.body.targetOrderId,
      reason: 'AI 분석 근거를 상담원이 검토함',
      analysisRunId: analysisResult.body.runId
    });
    assert.equal(requestResult.response.status, 201);
    assert.equal(requestResult.body.conversation.workflow.approvalStatus, 'PENDING');
    assert.equal(requestResult.body.conversation.workflow.taskStatus, 'WAITING_APPROVAL');

    const orderWhilePending = db.prepare('SELECT status FROM orders WHERE id = ?').get(
      analysisResult.body.targetOrderId
    );
    assert.equal(orderWhilePending.status, 'PAYMENT_COMPLETED');

    const approvalId = requestResult.body.conversation.workflow.approvalId;
    const approvalResult = await postJson(`${baseUrl}/api/approvals/${approvalId}/decision`, {
      decision: 'APPROVED',
      reason: '출고 전·결제 완료 상태와 정책 근거 확인'
    });
    assert.equal(approvalResult.response.status, 200);
    assert.equal(approvalResult.body.conversation.workflow.taskStatus, 'SUCCEEDED');
    assert.equal(approvalResult.body.conversation.workflow.claimStatus, 'COMPLETED');
    assert.equal(approvalResult.body.conversation.orders[0].status, 'CANCELED');
    assert.equal(approvalResult.body.conversation.orders[0].paymentStatus, 'REFUND_PENDING');
    assert.equal(approvalResult.body.conversation.toolExecutions[0].status, 'SUCCEEDED');

    const linkedRun = db.prepare(`
      SELECT ai_analysis_run_id AS analysisRunId
      FROM task_runs
      WHERE id = ?
    `).get(approvalResult.body.conversation.workflow.taskRunId);
    assert.equal(linkedRun.analysisRunId, analysisResult.body.runId);

    const actions = db.prepare(`
      SELECT action
      FROM audit_events
      ORDER BY id
    `).all().map((event) => event.action);
    assert.ok(actions.includes('CONVERSATION_ANALYZED'));
    assert.ok(actions.includes('CANCELLATION_REQUESTED'));
    assert.ok(actions.includes('APPROVAL_APPROVED'));

    const analysisEvents = db.prepare(`
      SELECT COUNT(*) AS count
      FROM outbox_events
      WHERE event_type = 'ai.analysis.completed'
    `).get();
    assert.equal(analysisEvents.count, 1);
  });
});

test('서비스 E2E: 상담원이 거절하면 사유를 남기고 거래 상태와 Tool 실행을 보존한다', async () => {
  await withServer(async (baseUrl, db) => {
    const requestResult = await postJson(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      orderId: 1,
      reason: '고객 취소 요청'
    });
    assert.equal(requestResult.response.status, 201);

    const approvalId = requestResult.body.conversation.workflow.approvalId;
    const rejectionReason = '출고 작업 재확인이 필요해 자동 취소를 보류함';
    const rejectionResult = await postJson(`${baseUrl}/api/approvals/${approvalId}/decision`, {
      decision: 'REJECTED',
      reason: rejectionReason
    });

    assert.equal(rejectionResult.response.status, 200);
    assert.equal(rejectionResult.body.conversation.workflow.approvalStatus, 'REJECTED');
    assert.equal(rejectionResult.body.conversation.workflow.taskStatus, 'CANCELED');
    assert.equal(rejectionResult.body.conversation.workflow.claimStatus, 'REJECTED');
    assert.equal(rejectionResult.body.conversation.orders[0].status, 'PAYMENT_COMPLETED');
    assert.equal(rejectionResult.body.conversation.orders[0].paymentStatus, 'PAID');
    assert.equal(rejectionResult.body.conversation.orders[0].fulfillmentStatus, 'UNFULFILLED');
    assert.equal(rejectionResult.body.conversation.toolExecutions.length, 0);

    const approval = db.prepare('SELECT status, reason FROM approvals WHERE id = ?').get(approvalId);
    assert.equal(approval.status, 'REJECTED');
    assert.equal(approval.reason, rejectionReason);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM external_operations').get().count, 0);
    assert.equal(
      db.prepare("SELECT COUNT(*) AS count FROM audit_events WHERE action = 'APPROVAL_REJECTED'").get().count,
      1
    );
    assert.equal(
      db.prepare("SELECT COUNT(*) AS count FROM outbox_events WHERE event_type = 'approval.rejected'").get().count,
      1
    );
  });
});
