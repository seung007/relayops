import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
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

const jsonRequest = (method, body) => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body)
});

async function intake(baseUrl, customerId, subject, body) {
  const response = await fetch(`${baseUrl}/api/conversations`, jsonRequest('POST', {
    customerId, subject, body, channel: 'WEB'
  }));
  assert.equal(response.status, 201);
  const payload = await response.json();
  return payload.conversationId;
}

test('FR-112 고객은 문의를 접수하고 자기 문의 목록과 처리 상태를 확인한다', async () => {
  await withServer(async (baseUrl) => {
    // 자동 답변 조건을 만족하지 못하는 문의를 써서 접수 직후 상태만 검증한다.
    const conversationId = await intake(baseUrl, 1, '기타 문의', '담당자와 직접 통화하고 싶습니다.');

    const bootstrap = await fetch(`${baseUrl}/api/customer/bootstrap?customerId=1`).then((r) => r.json());
    assert.equal(bootstrap.customer.id, 1);
    const created = bootstrap.conversations.find((item) => item.id === conversationId);
    assert.ok(created, '접수한 문의가 고객 목록에 나타난다');
    assert.equal(created.status, 'IN_PROGRESS');
    assert.equal(created.statusLabel, '처리 중');
    assert.equal(created.awaitingResolutionConfirmation, 0);

    const detail = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    assert.equal(detail.conversation.id, conversationId);
    assert.equal(detail.conversation.agentConnected, 0);
    assert.equal(detail.conversation.canConfirmResolution, 0);
    assert.equal(detail.messages.length, 1, '자동 답변 조건 미달이므로 고객 메시지 1건만 있다');
    assert.equal(detail.messages[0].senderType, 'CUSTOMER');
  });
});

test('FR-112 고객 화면은 내부 메모와 SYSTEM 로그를 노출하지 않는다', async () => {
  await withServer(async (baseUrl) => {
    const conversationId = await intake(baseUrl, 1, '정책 문의', '취소 정책이 어떻게 되나요?');

    const publicReply = await fetch(`${baseUrl}/api/conversations/${conversationId}/messages`, jsonRequest('POST', {
      body: '취소 정책을 안내드립니다.', isInternal: false
    }));
    assert.equal(publicReply.status, 201);
    const internalNote = await fetch(`${baseUrl}/api/conversations/${conversationId}/messages`, jsonRequest('POST', {
      body: '내부 확인 필요 — 고객에게 노출 금지', isInternal: true
    }));
    assert.equal(internalNote.status, 201);

    const detail = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    const bodies = detail.messages.map((message) => message.body);
    assert.ok(bodies.includes('취소 정책을 안내드립니다.'));
    assert.ok(!bodies.some((body) => body.includes('노출 금지')), '내부 메모는 고객에게 보이지 않는다');
    assert.ok(detail.messages.every((message) => message.senderType !== 'SYSTEM'), 'SYSTEM 로그는 고객에게 보이지 않는다');
  });
});

test('FR-112 다른 고객의 문의는 조회되지 않는다', async () => {
  await withServer(async (baseUrl) => {
    const conversationId = await intake(baseUrl, 1, '고객 1 문의', '고객 1의 문의 내용입니다.');

    const crossRead = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=2`);
    assert.equal(crossRead.status, 404);

    const crossResolution = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 2, resolved: true
    }));
    assert.equal(crossResolution.status, 404);

    const otherCustomer = await fetch(`${baseUrl}/api/customer/bootstrap?customerId=2`).then((r) => r.json());
    assert.ok(!otherCustomer.conversations.some((item) => item.id === conversationId));
  });
});

test('FR-120 해결됨 선택은 CONFIRMED_RESOLVED로 종료하고 감사·이벤트를 남긴다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, 1, '기타 문의', '담당자와 직접 통화하고 싶습니다.');

    const earlyConfirm = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 1, resolved: true
    }));
    assert.equal(earlyConfirm.status, 409, '답변 도착 전에는 해결 여부를 선택할 수 없다');

    const resolved = await fetch(`${baseUrl}/api/conversations/${conversationId}`, jsonRequest('PATCH', { status: 'RESOLVED' }));
    assert.equal(resolved.status, 200);

    const awaiting = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    assert.equal(awaiting.progress.stage, 'AWAITING_CONFIRMATION');
    assert.equal(awaiting.progress.handledBy, 'CUSTOMER');
    assert.equal(awaiting.conversation.canConfirmResolution, 1);

    const confirmed = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 1, resolved: true
    }));
    assert.equal(confirmed.status, 200);
    const payload = await confirmed.json();
    assert.equal(payload.conversation.status, 'CLOSED');
    assert.equal(payload.conversation.resolutionOutcome, 'CONFIRMED_RESOLVED');
    assert.equal(payload.conversation.canConfirmResolution, 0);

    const audit = db.prepare(`
      SELECT COUNT(*) AS count FROM audit_events
      WHERE entity_type = 'CONVERSATION' AND entity_id = ? AND action = 'CASE_RESOLUTION_CONFIRMED'
    `).get(String(conversationId)).count;
    assert.equal(audit, 1);
    const closedEvent = db.prepare(`
      SELECT COUNT(*) AS count FROM outbox_events
      WHERE aggregate_type = 'CONVERSATION' AND aggregate_id = ? AND event_type = 'case.closed'
    `).get(String(conversationId)).count;
    assert.equal(closedEvent, 1);

    const reopen = await fetch(`${baseUrl}/api/conversations/${conversationId}`, jsonRequest('PATCH', { status: 'IN_PROGRESS' }));
    assert.equal(reopen.status, 409, '종료된 Case는 다시 열지 않는다');
  });
});

test('AC-E2E-11 해결되지 않음 선택은 Case를 재개하고 자동 답변을 차단한다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, 1, '기타 문의', '담당자와 직접 통화하고 싶습니다.');
    await fetch(`${baseUrl}/api/conversations/${conversationId}`, jsonRequest('PATCH', { status: 'RESOLVED' }));

    const missingReason = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 1, resolved: false
    }));
    assert.equal(missingReason.status, 400, '미해결 사유 없이는 접수하지 않는다');

    const rejected = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}/resolution`, jsonRequest('POST', {
      customerId: 1, resolved: false, reason: '송장번호가 조회되지 않습니다.'
    }));
    assert.equal(rejected.status, 200);
    const payload = await rejected.json();
    assert.equal(payload.conversation.status, 'IN_PROGRESS');
    assert.equal(payload.conversation.resolutionOutcome, null);
    assert.equal(payload.conversation.autoReplyBlocked, 1, '같은 Case에서 자동 답변을 재생성하지 않는다');
    assert.ok(payload.messages.some((message) => message.body === '송장번호가 조회되지 않습니다.'));

    const escalated = db.prepare(`
      SELECT metadata_json AS metadataJson FROM audit_events
      WHERE entity_type = 'CONVERSATION' AND entity_id = ? AND action = 'CONVERSATION_ESCALATED'
    `).all(String(conversationId));
    assert.ok(escalated.length >= 1);
    assert.ok(
      escalated.some((row) => /CUSTOMER_REJECTED_RESOLUTION/.test(row.metadataJson)),
      '고객 거부 사유의 이관 기록이 남는다'
    );

    const events = db.prepare(`
      SELECT event_type AS eventType, payload_json AS payloadJson FROM outbox_events
      WHERE aggregate_type = 'CONVERSATION' AND aggregate_id = ?
    `).all(String(conversationId)).map((row) => row.eventType);
    assert.ok(events.includes('case.reopened'));
    assert.ok(events.includes('conversation.escalated'));

    const responseNeeded = await fetch(`${baseUrl}/api/bootstrap`).then((r) => r.json());
    const reopened = responseNeeded.conversations.find((item) => item.id === conversationId);
    assert.equal(reopened.status, 'IN_PROGRESS');
    assert.equal(reopened.responseNeeded, 1, '사람 응답 필요 Queue에 남는다');
  });
});

test('FR-112 고객 화면은 상담원 콘솔의 고객 탭으로 통합되어 있다', () => {
  const html = readFileSync(new URL('../public/index.html', import.meta.url), 'utf8');
  const script = readFileSync(new URL('../public/app.js', import.meta.url), 'utf8');
  const styles = readFileSync(new URL('../public/styles.css', import.meta.url), 'utf8');

  // 레일의 `고객` 버튼으로 전환하는 구조
  assert.match(html, /data-rail-view="INBOX"/);
  assert.match(html, /data-rail-view="CUSTOMER"/);
  assert.match(html, /id="customerWorkspace"/);
  assert.match(script, /function setRailView/);

  // 고객 필수 기능: 문의 입력, 처리 상태, 답변 목록, 해결 여부, 상담원 연결
  assert.match(html, /id="intakeForm"/);
  assert.match(html, /id="customerProgressBadge"/);
  assert.match(html, /id="customerMessageList"/);
  assert.match(html, /id="customerResolveYes"/);
  assert.match(html, /id="customerResolveNo"/);
  assert.match(html, /id="customerMetaAgent"/);
  assert.match(html, /고객 선택은 인증이 아니며/);

  // 기존 3분할 상담 화면과 확인창을 깨뜨리지 않았는지
  for (const className of ['inbox-panel', 'flow-panel', 'workbench', 'conversation-panel', 'context-panel']) {
    assert.match(html, new RegExp(`class="[^"]*${className}`));
  }
  assert.match(html, /id="actionDialog"/);

  // 외부 채널 SDK·WebSocket 없이 폴링으로만 갱신
  assert.doesNotMatch(script, /new WebSocket|new EventSource|socket\.io/);
  assert.doesNotMatch(html, /https?:\/\//);
  assert.doesNotMatch(script, /window\.(confirm|prompt|alert)/);
  assert.match(script, /CUSTOMER_POLL_INTERVAL_MS/);
  assert.match(script, /requestSeq !== state\.customer\.requestSeq/);

  // AI 자동 응답을 사람 답변과 구분해 표시한다.
  assert.match(script, /AI 자동 응답/);
  assert.match(styles, /\.customer-message\.is-ai/);
});

// FR-113 고객 접수 → Case → AI 워크플로 실행 연결
function readWorkflow(db, conversationId) {
  return db.prepare(`
    SELECT id, status, current_step AS currentStep, analysis_run_id AS analysisRunId,
           error_code AS errorCode, finished_at AS finishedAt
    FROM ax_workflow_runs
    WHERE conversation_id = ? ORDER BY id DESC LIMIT 1
  `).get(conversationId) || null;
}

async function waitForWorkflowToSettle(db, conversationId, timeoutMs = 4000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const workflow = readWorkflow(db, conversationId);
    if (workflow && (workflow.finishedAt || workflow.status === 'WAITING_APPROVAL')) return workflow;
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
  return readWorkflow(db, conversationId);
}

test('FR-113 문의 접수가 AI 워크플로 실행을 시작하고 실행 위치를 원장에 남긴다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, 1, '배송 상태 문의', 'ORD-260828-1042 배송이 어디까지 왔나요?');

    // 접수 응답이 돌아온 직후 실행 행이 이미 존재해야 고객 화면이 진행 상태를 볼 수 있다.
    const immediate = readWorkflow(db, conversationId);
    assert.ok(immediate, '접수 직후 ax_workflow_runs 행이 생긴다');
    assert.ok(['RUNNING', 'SUCCEEDED', 'ESCALATED', 'WAITING_APPROVAL', 'FAILED'].includes(immediate.status));

    const settled = await waitForWorkflowToSettle(db, conversationId);
    assert.ok(settled.finishedAt || settled.status === 'WAITING_APPROVAL', '워크플로가 종료 조건에 도달한다');
    assert.equal(settled.status, 'SUCCEEDED');
    assert.equal(settled.currentStep, 'AUTO_REPLY_SENT');
    assert.ok(settled.analysisRunId, '분석 실행 ID가 연결된다');
  });
});

test('FR-113 취소 문의 접수는 승인 대기에서 멈추고 고객에게 승인 대기로 보인다', async () => {
  await withServer(async (baseUrl, db) => {
    const conversationId = await intake(baseUrl, 1, '주문 취소 요청',
      'ORD-260828-1042 주문을 취소하고 싶어요. 아직 배송 시작 안 했습니다.');

    const settled = await waitForWorkflowToSettle(db, conversationId);
    assert.ok(['WAITING_APPROVAL', 'ESCALATED', 'SUCCEEDED'].includes(settled.status), `예상 밖 상태: ${settled.status}`);

    const detail = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    if (settled.status === 'WAITING_APPROVAL') {
      // 승인 전에는 거래 원장이 바뀌지 않는다.
      const claim = db.prepare(`
        SELECT cc.status FROM cancellation_claims cc WHERE cc.conversation_id = ? ORDER BY cc.id DESC LIMIT 1
      `).get(conversationId);
      assert.equal(claim.status, 'REQUESTED');
      assert.equal(detail.progress.stage, 'WAITING_APPROVAL');
      assert.equal(detail.progress.handledBy, 'AGENT');
    } else {
      // 근거 부족·저확신이면 사람 확인으로 끝나야 한다.
      assert.equal(detail.progress.handledBy, 'AGENT');
    }
    // 어느 경로든 고객에게 자동 답변을 보내지 않는다.
    assert.ok(detail.messages.every((message) => message.senderType === 'CUSTOMER'));
  });
});

test('FR-113 Provider 실패는 워크플로를 FAILED로 남기고 사람 개입으로 연결한다', async () => {
  const db = createDatabase(':memory:');
  const failingProvider = {
    name: 'failing-test-provider',
    model: 'test',
    promptVersion: 'support-analysis-v1',
    async analyze() { throw new Error('강제 Provider 오류'); }
  };
  const server = createServer({ db, analysisProvider: failingProvider });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const baseUrl = `http://127.0.0.1:${server.address().port}`;
  try {
    const conversationId = await intake(baseUrl, 1, '배송 문의', '배송 상태를 알려주세요.');
    const settled = await waitForWorkflowToSettle(db, conversationId);
    assert.equal(settled.status, 'FAILED', 'Provider 실패가 FAILED로 기록된다');
    assert.ok(settled.errorCode, '오류 코드가 남는다');

    const detail = await fetch(`${baseUrl}/api/customer/conversations/${conversationId}?customerId=1`).then((r) => r.json());
    assert.equal(detail.progress.stage, 'AGENT_REVIEW', '고객에게는 상담원 확인 중으로 보인다');
    assert.equal(detail.progress.handledBy, 'AGENT');
    assert.ok(detail.messages.every((message) => message.senderType === 'CUSTOMER'), '자동 답변이 나가지 않는다');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }
});
