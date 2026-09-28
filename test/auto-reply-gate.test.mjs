import test from 'node:test';
import assert from 'node:assert/strict';
import { createDatabase, createServer } from '../server.mjs';
import { LocalSupportAnalysisProvider } from '../src/ai/local-support-analysis-provider.mjs';

async function withServer(run, options = {}) {
  const db = createDatabase(':memory:');
  const server = createServer({ db, ...options });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  try {
    await run(`http://127.0.0.1:${server.address().port}`, db);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
}

const jsonRequest = (method, body) => ({
  method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
});

async function intake(baseUrl, subject, body, customerId = 1) {
  const response = await fetch(`${baseUrl}/api/conversations`, jsonRequest('POST', {
    customerId, subject, body, channel: 'WEB'
  }));
  assert.equal(response.status, 201);
  return (await response.json()).conversationId;
}

async function settle(db, conversationId, timeoutMs = 4000) {
  const deadline = Date.now() + timeoutMs;
  const read = () => db.prepare(`
    SELECT status, current_step AS currentStep, error_code AS errorCode, finished_at AS finishedAt
    FROM ax_workflow_runs WHERE conversation_id = ? ORDER BY id DESC LIMIT 1
  `).get(conversationId) || null;
  while (Date.now() < deadline) {
    const row = read();
    if (row && (row.finishedAt || row.status === 'WAITING_APPROVAL')) return row;
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
  return read();
}

const publicMessages = (db, conversationId) => db.prepare(`
  SELECT sender_type AS senderType, generated_by AS generatedBy, body, ai_analysis_run_id AS analysisRunId
  FROM messages WHERE conversation_id = ? AND is_internal = 0 ORDER BY id
`).all(conversationId);

const escalationReasons = (db, conversationId) => db.prepare(`
  SELECT metadata_json AS metadataJson FROM audit_events
  WHERE entity_type = 'CONVERSATION' AND entity_id = ? AND action = 'CONVERSATION_ESCALATED'
`).all(String(conversationId)).map((row) => JSON.parse(row.metadataJson).reason);

test('AC-E2E-01 배송 문의는 R1 조건을 모두 만족하면 근거를 인용해 자동 답변된다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, '배송 상태 문의', 'ORD-260828-1042 배송이 어디까지 왔나요?');
    const settled = await settle(db, conversationId);

    assert.equal(settled.status, 'SUCCEEDED');
    assert.equal(settled.currentStep, 'AUTO_REPLY_SENT');

    const messages = publicMessages(db, conversationId);
    assert.equal(messages.length, 2, '고객 문의와 AI 자동 답변 2건');
    const reply = messages[1];
    assert.equal(reply.senderType, 'AGENT');
    assert.equal(reply.generatedBy, 'AI', '사람이 아니라 AI가 보낸 것으로 기록된다');
    assert.ok(reply.analysisRunId, '어떤 분석 실행이 근거인지 연결된다');

    // 고객에게 내부 상태 코드를 노출하지 않는다.
    for (const code of ['UNFULFILLED', 'READY', 'PAYMENT_COMPLETED', 'null', 'undefined']) {
      assert.ok(!reply.body.includes(code), `고객 답변에 내부 코드 ${code}가 노출되면 안 된다`);
    }

    const conversation = db.prepare('SELECT status, auto_reply_count AS c FROM conversations WHERE id = ?').get(conversationId);
    assert.equal(conversation.status, 'RESOLVED', '최종 답변 후 고객 확인 대기로 넘어간다');
    assert.equal(conversation.c, 1);

    const audit = db.prepare(`
      SELECT metadata_json AS metadataJson FROM audit_events
      WHERE entity_type = 'CONVERSATION' AND entity_id = ? AND action = 'AUTO_REPLY_SENT'
    `).all(String(conversationId));
    assert.equal(audit.length, 1);
    const meta = JSON.parse(audit[0].metadataJson);
    assert.equal(meta.route, 'R1');
    assert.ok(Array.isArray(meta.policySourceRefs) && meta.policySourceRefs.length > 0, '인용한 정책 근거가 기록된다');

    // 고객 화면에서 바로 해결 여부를 선택할 수 있다.
    const detail = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    assert.equal(detail.progress.stage, 'AWAITING_CONFIRMATION');
    assert.equal(detail.conversation.canConfirmResolution, 1);

    // AI가 보낸 답변을 사람이 보낸 것처럼 표시하지 않는다.
    const customerVisibleReply = detail.messages.at(-1);
    assert.equal(customerVisibleReply.generatedBy, 'AI');
    assert.equal(detail.messages[0].generatedBy, 'HUMAN', '고객 본인 메시지는 AI 표시가 아니다');
  });
});

test('AC-E2E-05 정책 근거가 없으면 자동 답변 없이 NO_POLICY_EVIDENCE로 이관된다', async () => {
  // 근거 없는 답변이 나가지 않는지 확인하려고 정책 인덱스를 비운다.
  const db = createDatabase(':memory:');
  db.exec('DELETE FROM policy_chunks_fts');
  const server = createServer({ db });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const baseUrl = `http://127.0.0.1:${server.address().port}`;
  try {
    const conversationId = await intake(baseUrl, '배송 상태 문의', 'ORD-260828-1042 배송이 어디까지 왔나요?');
    const settled = await settle(db, conversationId);

    assert.equal(settled.status, 'ESCALATED');
    assert.equal(settled.currentStep, 'AUTO_REPLY_BLOCKED');
    assert.equal(settled.errorCode, 'NO_POLICY_EVIDENCE');

    const messages = publicMessages(db, conversationId);
    assert.equal(messages.length, 1, '자동 답변이 나가지 않는다');
    assert.ok(escalationReasons(db, conversationId).includes('NO_POLICY_EVIDENCE'));

    const conversation = db.prepare('SELECT status, auto_reply_count AS c FROM conversations WHERE id = ?').get(conversationId);
    assert.equal(conversation.status, 'IN_PROGRESS', '사람이 답해야 하므로 진행중으로 남는다');
    assert.equal(conversation.c, 0);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
});

test('R1-6 확신도가 임계값 미만이면 자동 답변하지 않는다', async () => {
  const baseline = new LocalSupportAnalysisProvider();
  const lowConfidenceProvider = {
    name: baseline.name, model: baseline.model, promptVersion: baseline.promptVersion,
    async analyze(input) {
      const result = await baseline.analyze(input);
      return { ...result, confidence: 0.55 };
    }
  };
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, '배송 상태 문의', 'ORD-260828-1042 배송이 어디까지 왔나요?');
    const settled = await settle(db, conversationId);

    assert.equal(settled.status, 'ESCALATED');
    assert.equal(publicMessages(db, conversationId).length, 1, '자동 답변이 나가지 않는다');
    assert.ok(escalationReasons(db, conversationId).includes('LOW_CONFIDENCE'));
  }, { analysisProvider: lowConfidenceProvider });
});

test('R1-7 고객이 해결되지 않음을 선택한 Case는 자동 답변을 다시 보내지 않는다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, '배송 상태 문의', 'ORD-260828-1042 배송이 어디까지 왔나요?');
    await settle(db, conversationId);
    assert.equal(publicMessages(db, conversationId).length, 2, '첫 자동 답변은 나간다');

    // 고객이 해결되지 않음을 선택하면 자동 답변이 영구 차단된다.
    const rejected = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 1, resolved: false, reason: '송장번호가 조회되지 않습니다.'
    }));
    assert.equal(rejected.status, 200);

    // 같은 Case에서 워크플로를 다시 돌려도 자동 답변이 추가되지 않아야 한다.
    const restart = await fetch(`${baseUrl}/api/conversations/${conversationId}/ax-workflow`, { method: 'POST' });
    assert.ok(restart.status < 500);
    await settle(db, conversationId);

    const aiReplies = publicMessages(db, conversationId).filter((message) => message.generatedBy === 'AI');
    assert.equal(aiReplies.length, 1, '자동 답변은 한 번만 나간다');
    assert.ok(escalationReasons(db, conversationId).includes('CUSTOMER_REJECTED_RESOLUTION'));

    const conversation = db.prepare('SELECT auto_reply_blocked AS b FROM conversations WHERE id = ?').get(conversationId);
    assert.equal(conversation.b, 1);
  });
});

test('R1-2 승인이 필요한 취소 문의는 자동 답변 경로로 들어오지 않는다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, '주문 취소 요청', 'ORD-260828-1042 주문을 취소하고 싶어요.');
    const settled = await settle(db, conversationId);

    assert.notEqual(settled.currentStep, 'AUTO_REPLY_SENT', '승인 경로는 자동 답변하지 않는다');
    assert.equal(publicMessages(db, conversationId).length, 1);
    const conversation = db.prepare('SELECT auto_reply_count AS c FROM conversations WHERE id = ?').get(conversationId);
    assert.equal(conversation.c, 0);
  });
});
