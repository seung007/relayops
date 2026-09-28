import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { SqliteSaver } from '@langchain/langgraph-checkpoint-sqlite';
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

test('LangGraph 주문 취소 흐름은 사람 승인에서 중단되고 같은 thread로 재개해 Tool을 실행한다', async () => {
  await withServer(async (baseUrl, db) => {
    const started = await postJson(`${baseUrl}/api/conversations/1/ax-workflow`);

    assert.equal(started.response.status, 202);
    assert.equal(started.body.workflow.status, 'WAITING_APPROVAL');
    assert.equal(started.body.workflow.currentStep, 'WAITING_APPROVAL');
    assert.equal(started.body.interrupt.type, 'APPROVAL_REQUIRED');
    assert.equal(started.body.interrupt.approvalId, started.body.workflow.approvalId);
    assert.match(started.body.workflow.threadId, /^support:1:/);
    assert.equal(db.prepare('SELECT status FROM orders WHERE id = 1').get().status, 'PAYMENT_COMPLETED');

    const repeated = await postJson(`${baseUrl}/api/conversations/1/ax-workflow`);
    assert.equal(repeated.response.status, 202);
    assert.equal(repeated.body.reused, true);
    assert.equal(repeated.body.workflow.id, started.body.workflow.id);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM ai_analysis_runs').get().count, 1);

    const approved = await postJson(
      `${baseUrl}/api/approvals/${started.body.workflow.approvalId}/decision`,
      { decision: 'APPROVED', reason: '출고 전·결제 완료와 정책 근거 확인' }
    );

    assert.equal(approved.response.status, 200);
    assert.equal(approved.body.workflow.status, 'SUCCEEDED');
    assert.equal(approved.body.workflow.currentStep, 'TOOL_SUCCEEDED');
    assert.equal(approved.body.conversation.orders[0].status, 'CANCELED');
    assert.equal(approved.body.conversation.workflow.taskStatus, 'SUCCEEDED');
    assert.equal(db.prepare('SELECT status FROM orders WHERE id = 1').get().status, 'CANCELED');
    assert.equal(
      db.prepare("SELECT COUNT(*) AS count FROM audit_events WHERE entity_type = 'AX_WORKFLOW_RUN' AND action = 'AX_WORKFLOW_STEP'").get().count,
      3
    );
  });
});

test('LangGraph 배송 조회 흐름은 거래를 변경하지 않고 AI 자동 답변으로 종료한다', async () => {
  await withServer(async (baseUrl, db) => {
    const started = await postJson(`${baseUrl}/api/conversations/2/ax-workflow`);

    assert.equal(started.response.status, 200);
    assert.equal(started.body.workflow.status, 'SUCCEEDED');
    // FR-114 이후 읽기 전용 경로는 R1 조건을 통과하면 고객에게 자동 답변까지 보낸다.
    assert.equal(started.body.workflow.currentStep, 'AUTO_REPLY_SENT');
    assert.equal(started.body.interrupt, null);
    assert.equal(started.body.result.outcome, 'AUTO_REPLY_SENT');
    assert.match(started.body.result.draftResponse, /배송|송장/);
    assert.ok(started.body.result.messageId, '고객에게 전송된 메시지 ID가 남는다');

    // 자동 답변은 거래 원장을 건드리지 않는다.
    assert.equal(db.prepare('SELECT status FROM orders WHERE id = 2').get().status, 'SHIPPED');
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM approvals').get().count, 0);
    assert.equal(db.prepare('SELECT COUNT(*) AS count FROM tool_executions').get().count, 0);

    // 사람이 아니라 AI가 보낸 것으로 구분되어야 한다.
    const reply = db.prepare(`
      SELECT sender_type AS senderType, generated_by AS generatedBy
      FROM messages WHERE conversation_id = 2 AND is_internal = 0 ORDER BY id DESC LIMIT 1
    `).get();
    assert.equal(reply.senderType, 'AGENT');
    assert.equal(reply.generatedBy, 'AI');
  });
});

test('SQLite 체크포인트는 서버 재시작 뒤에도 승인 대기 thread를 재개한다', async () => {
  const directory = await mkdtemp(join(tmpdir(), 'relayops-langgraph-'));
  const dbPath = join(directory, 'relayops.db');
  const checkpointPath = join(directory, 'checkpoints.db');
  let db;
  let server;
  let checkpointer;

  const startServer = async () => {
    db = createDatabase(dbPath);
    checkpointer = SqliteSaver.fromConnString(checkpointPath);
    server = createServer({ db, workflowCheckpointer: checkpointer });
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(0, '127.0.0.1', resolve);
    });
    return `http://127.0.0.1:${server.address().port}`;
  };

  const stopServer = async () => {
    if (server?.listening) await new Promise((resolve) => server.close(resolve));
    db?.close();
    checkpointer?.db?.close();
    server = null;
    db = null;
    checkpointer = null;
  };

  try {
    const firstBaseUrl = await startServer();
    const started = await postJson(`${firstBaseUrl}/api/conversations/1/ax-workflow`);
    assert.equal(started.body.workflow.status, 'WAITING_APPROVAL');
    const { approvalId, threadId } = started.body.workflow;

    await stopServer();

    const secondBaseUrl = await startServer();
    const approved = await postJson(
      `${secondBaseUrl}/api/approvals/${approvalId}/decision`,
      { decision: 'APPROVED', reason: '재시작 후 승인 재개 검증' }
    );

    assert.equal(approved.body.workflow.threadId, threadId);
    assert.equal(approved.body.workflow.status, 'SUCCEEDED');
    assert.equal(approved.body.conversation.orders[0].status, 'CANCELED');
  } finally {
    await stopServer();
    await rm(directory, { recursive: true, force: true });
  }
});
