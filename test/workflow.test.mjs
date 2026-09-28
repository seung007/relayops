import test from 'node:test';
import assert from 'node:assert/strict';
import { createDatabase, createServer } from '../server.mjs';
import { LocalCommerceAdapter, LocalCommerceBehavior } from '../src/commerce/local-commerce-adapter.mjs';

async function withServer(run, { behaviors = {} } = {}) {
  const db = createDatabase(':memory:');
  const commerceAdapter = new LocalCommerceAdapter({ db, behaviors });
  const server = createServer({ db, commerceAdapter });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const address = server.address();
  try {
    await run(`http://127.0.0.1:${address.port}`, db);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
}

test('주문 취소 승인 흐름은 중복 실행 없이 업무 상태와 감사 이력을 함께 변경한다', async () => {
  await withServer(async (baseUrl, db) => {
    const bootstrap = await fetch(`${baseUrl}/api/bootstrap`).then((response) => response.json());
    assert.equal(bootstrap.organization.name, '모노마켓');
    assert.equal(bootstrap.conversations.length, 3);

    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 1, reason: '고객 요청' })
    });
    assert.equal(requested.status, 201);
    const requestBody = await requested.json();
    assert.equal(requestBody.conversation.workflow.approvalStatus, 'PENDING');
    assert.equal(requestBody.conversation.workflow.taskStatus, 'WAITING_APPROVAL');

    const duplicated = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 1, reason: '같은 요청 재전송' })
    });
    assert.equal(duplicated.status, 200);
    assert.equal((await duplicated.json()).reused, true);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM task_runs').get().count, 1);

    const approvalId = requestBody.conversation.workflow.approvalId;
    const approved = await fetch(`${baseUrl}/api/approvals/${approvalId}/decision`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ decision: 'APPROVED', reason: '출고 전 상태 확인' })
    });
    assert.equal(approved.status, 200);
    const result = await approved.json();
    assert.equal(result.conversation.workflow.claimStatus, 'COMPLETED');
    assert.equal(result.conversation.workflow.taskStatus, 'SUCCEEDED');
    assert.equal(result.conversation.orders[0].status, 'CANCELED');
    assert.equal(result.conversation.orders[0].paymentStatus, 'REFUND_PENDING');
    assert.equal(result.conversation.orders[0].fulfillmentStatus, 'CANCELED');
    assert.equal(result.conversation.toolExecutions.length, 1);
    assert.equal(result.conversation.toolExecutions[0].status, 'SUCCEEDED');
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM audit_events').get().count, 3);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM outbox_events').get().count, 2);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM external_operations').get().count, 1);
  });
});

test('배송 중 주문은 취소 승인 흐름으로 들어가지 않는다', async () => {
  await withServer(async (baseUrl) => {
    const response = await fetch(`${baseUrl}/api/conversations/2/cancellation-requests`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 2, reason: '배송 중 취소 요청' })
    });
    assert.equal(response.status, 409);
    const body = await response.json();
    assert.match(body.error, /반품 또는 상담원 확인/);
  });
});

test('일시적 timeout은 같은 멱등키로 재시도한 뒤 한 번만 취소한다', async () => {
  const operationKey = 'commerce:cancel:1:1';
  await withServer(async (baseUrl, db) => {
    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 1, reason: '고객 요청' })
    }).then((response) => response.json());
    const response = await fetch(`${baseUrl}/api/approvals/${requested.conversation.workflow.approvalId}/decision`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ decision: 'APPROVED' })
    });
    assert.equal(response.status, 200);
    const result = await response.json();
    assert.equal(result.conversation.workflow.taskStatus, 'SUCCEEDED');
    assert.deepEqual(result.conversation.toolExecutions.map((item) => item.status), ['RETRYABLE_ERROR', 'SUCCEEDED']);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM external_operations').get().count, 1);
  }, { behaviors: { [operationKey]: [LocalCommerceBehavior.RETRYABLE_TIMEOUT, LocalCommerceBehavior.SUCCESS] } });
});

test('외부 성공 후 응답 유실은 결과 대사로 복구하고 중복 취소하지 않는다', async () => {
  const operationKey = 'commerce:cancel:1:1';
  await withServer(async (baseUrl, db) => {
    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 1, reason: '고객 요청' })
    }).then((response) => response.json());
    const response = await fetch(`${baseUrl}/api/approvals/${requested.conversation.workflow.approvalId}/decision`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ decision: 'APPROVED' })
    });
    const result = await response.json();
    assert.equal(result.conversation.workflow.taskStatus, 'SUCCEEDED');
    assert.deepEqual(
      result.conversation.toolExecutions.map((item) => [item.toolName, item.status]),
      [['commerce.cancelOrder', 'OUTCOME_UNKNOWN'], ['commerce.getCancellationResult', 'SUCCEEDED']]
    );
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM external_operations').get().count, 1);
  }, { behaviors: { [operationKey]: LocalCommerceBehavior.OUTCOME_UNKNOWN } });
});

test('영구 실패는 내부 주문을 변경하지 않고 대사 재시도 이력을 추가한다', async () => {
  const operationKey = 'commerce:cancel:1:1';
  await withServer(async (baseUrl, db) => {
    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderId: 1, reason: '고객 요청' })
    }).then((response) => response.json());
    const approvalId = requested.conversation.workflow.approvalId;
    const failed = await fetch(`${baseUrl}/api/approvals/${approvalId}/decision`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ decision: 'APPROVED' })
    }).then((response) => response.json());
    assert.equal(failed.conversation.workflow.taskStatus, 'FAILED');
    assert.equal(failed.conversation.workflow.claimStatus, 'FAILED');
    assert.equal(failed.conversation.orders[0].status, 'PAYMENT_COMPLETED');
    assert.equal(failed.conversation.orders[0].paymentStatus, 'PAID');
    assert.equal(failed.conversation.toolExecutions[0].status, 'PERMANENT_ERROR');

    const retry = await fetch(`${baseUrl}/api/task-runs/${failed.conversation.workflow.taskRunId}/reconcile`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}'
    });
    assert.equal(retry.status, 200);
    const retried = await retry.json();
    assert.equal(retried.result.succeeded, false);
    assert.equal(retried.conversation.workflow.taskStatus, 'FAILED');
    assert.deepEqual(retried.conversation.toolExecutions.map((item) => item.attempt), [1, 2]);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM external_operations').get().count, 1);
  }, { behaviors: { [operationKey]: LocalCommerceBehavior.PERMANENT_REJECTED } });
});
