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

const jsonRequest = (method, body) => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body)
});

test('상담 상태와 사용자별 안 읽음은 서로 독립적으로 변경되고 이력을 남긴다', async () => {
  await withServer(async (baseUrl, db) => {
    const before = await fetch(`${baseUrl}/api/bootstrap`).then((response) => response.json());
    assert.equal(before.conversations.find((item) => item.id === 1).status, 'IN_PROGRESS');
    assert.equal(before.conversations.find((item) => item.id === 1).isUnread, 1);
    assert.equal(before.conversations.find((item) => item.id === 1).responseNeeded, 1);

    await fetch(`${baseUrl}/api/conversations/1`).then((response) => response.json());
    const afterRead = await fetch(`${baseUrl}/api/bootstrap`).then((response) => response.json());
    assert.equal(afterRead.conversations.find((item) => item.id === 1).isUnread, 0);
    assert.equal(afterRead.conversations.find((item) => item.id === 1).responseNeeded, 1);

    const missingReason = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', { status: 'SNOOZED' }));
    assert.equal(missingReason.status, 400);

    const snoozed = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', {
      status: 'SNOOZED', reason: '고객 확인 대기'
    }));
    assert.equal(snoozed.status, 200);
    assert.equal((await snoozed.json()).conversation.conversation.status, 'SNOOZED');

    const replied = await fetch(`${baseUrl}/api/conversations/1/messages`, jsonRequest('POST', {
      body: '확인되는 대로 안내드리겠습니다.', isInternal: false
    }));
    const replyBody = await replied.json();
    assert.equal(replyBody.conversation.status, 'IN_PROGRESS');
    assert.deepEqual(
      db.prepare('SELECT from_status, to_status FROM conversation_status_history WHERE conversation_id = 1 ORDER BY id DESC LIMIT 2').all()
        .map((item) => ({ ...item })),
      [
        { from_status: 'SNOOZED', to_status: 'IN_PROGRESS' },
        { from_status: 'IN_PROGRESS', to_status: 'SNOOZED' }
      ]
    );
  });
});

test('상담원은 본인이 WEB에서 보낸 메시지만 수정할 수 있고 수정 이력이 남는다', async () => {
  await withServer(async (baseUrl, db) => {
    const edited = await fetch(`${baseUrl}/api/messages/7`, jsonRequest('PATCH', {
      body: '상품 택 제거 여부와 착용 여부를 먼저 확인해 주세요.'
    }));
    assert.equal(edited.status, 200);
    const editedBody = await edited.json();
    const message = editedBody.conversation.messages.find((item) => item.id === 7);
    assert.match(message.editedAt, /\d{4}-\d{2}-\d{2}/);
    assert.equal(message.canEdit, 1);

    const otherAgent = await fetch(`${baseUrl}/api/messages/2`, jsonRequest('PATCH', { body: '수정 시도' }));
    assert.equal(otherAgent.status, 403);

    const externalMessageId = Number(db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, sender_user_id, body)
      VALUES (2, 'AGENT', 1, '외부 채널 답변')
    `).run().lastInsertRowid);
    const external = await fetch(`${baseUrl}/api/messages/${externalMessageId}`, jsonRequest('PATCH', { body: '외부 수정 시도' }));
    assert.equal(external.status, 409);
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM audit_events WHERE action = 'MESSAGE_EDITED'").get().count, 1);
  });
});

test('작성자와 운영 관리자는 상담원 메시지를 소프트 삭제하고 보호 메시지는 삭제하지 못한다', async () => {
  await withServer(async (baseUrl, db) => {
    const ownMessage = await fetch(`${baseUrl}/api/messages/7`, { method: 'DELETE' });
    assert.equal(ownMessage.status, 200);
    const ownBody = await ownMessage.json();
    const deleted = ownBody.conversation.messages.find((item) => item.id === 7);
    assert.equal(deleted.body, '');
    assert.match(deleted.deletedAt, /\d{4}-\d{2}-\d{2}/);
    assert.equal(deleted.canEdit, 0);
    assert.equal(deleted.canDelete, 0);

    const stored = db.prepare('SELECT body, deleted_at, deleted_by_user_id FROM messages WHERE id = 7').get();
    assert.notEqual(stored.body, '');
    assert.match(stored.deleted_at, /\d{4}-\d{2}-\d{2}/);
    assert.equal(stored.deleted_by_user_id, 1);

    const repeated = await fetch(`${baseUrl}/api/messages/7`, { method: 'DELETE' });
    assert.equal(repeated.status, 200);
    assert.equal((await repeated.json()).reused, true);

    const editDeleted = await fetch(`${baseUrl}/api/messages/7`, jsonRequest('PATCH', { body: '삭제 후 수정 시도' }));
    assert.equal(editDeleted.status, 409);

    const managerDeletesOtherAgent = await fetch(`${baseUrl}/api/messages/2`, { method: 'DELETE' });
    assert.equal(managerDeletesOtherAgent.status, 200);
    const customer = await fetch(`${baseUrl}/api/messages/1`, { method: 'DELETE' });
    assert.equal(customer.status, 403);

    const externalMessageId = Number(db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, sender_user_id, body)
      VALUES (2, 'AGENT', 1, '외부 채널 답변')
    `).run().lastInsertRowid);
    const externalBefore = await fetch(`${baseUrl}/api/conversations/2`).then((response) => response.json());
    assert.equal(externalBefore.messages.find((item) => item.id === externalMessageId).canDelete, 1);
    const external = await fetch(`${baseUrl}/api/messages/${externalMessageId}`, { method: 'DELETE' });
    assert.equal(external.status, 200);
    const deletedExternal = (await external.json()).conversation.messages.find((item) => item.id === externalMessageId);
    assert.match(deletedExternal.deletedAt, /\d{4}-\d{2}-\d{2}/);
    assert.equal(deletedExternal.body, '');

    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM audit_events WHERE action = 'MESSAGE_DELETED'").get().count, 3);
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM outbox_events WHERE event_type = 'message.deleted'").get().count, 3);
  });
});

test('운영 관리자는 승인 업무를 처리한 뒤 상담을 해결하고 종료 결과를 기록한다', async () => {
  await withServer(async (baseUrl, db) => {
    const assigned = await fetch(`${baseUrl}/api/conversations/1/assignee`, jsonRequest('PATCH', { userId: 1 }));
    assert.equal(assigned.status, 200);
    assert.equal((await assigned.json()).conversation.conversation.assignedUserId, 1);

    const requested = await fetch(`${baseUrl}/api/conversations/1/cancellation-requests`, jsonRequest('POST', {
      orderId: 1, reason: '고객 요청'
    }));
    assert.equal(requested.status, 201);
    const bootstrap = await fetch(`${baseUrl}/api/bootstrap`).then((response) => response.json());
    const row = bootstrap.conversations.find((item) => item.id === 1);
    assert.equal(row.status, 'IN_PROGRESS');
    assert.equal(row.pendingApprovalCount, 1);
    assert.equal(bootstrap.pendingApprovalQueue[0].conversationId, 1);

    const blockedResolve = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', { status: 'RESOLVED' }));
    assert.equal(blockedResolve.status, 409);

    const approvalId = bootstrap.pendingApprovalQueue[0].approvalId;
    const approved = await fetch(`${baseUrl}/api/approvals/${approvalId}/decision`, jsonRequest('POST', {
      decision: 'APPROVED', reason: '출고 전 취소 확인'
    }));
    assert.equal(approved.status, 200);

    const resolved = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', { status: 'RESOLVED' }));
    assert.equal(resolved.status, 200);
    assert.equal((await resolved.json()).conversation.conversation.status, 'RESOLVED');

    const missingOutcome = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', { status: 'CLOSED' }));
    assert.equal(missingOutcome.status, 400);

    const closed = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', {
      status: 'CLOSED', resolutionOutcome: 'CONFIRMED_RESOLVED'
    }));
    assert.equal(closed.status, 200);
    const closedBody = await closed.json();
    assert.equal(closedBody.conversation.conversation.status, 'CLOSED');
    assert.equal(closedBody.conversation.conversation.resolutionOutcome, 'CONFIRMED_RESOLVED');
    assert.match(closedBody.conversation.conversation.closedAt, /\d{4}-\d{2}-\d{2}/);

    const blockedReply = await fetch(`${baseUrl}/api/conversations/1/messages`, jsonRequest('POST', { body: '종료 후 답변' }));
    assert.equal(blockedReply.status, 409);
    const blockedReopen = await fetch(`${baseUrl}/api/conversations/1`, jsonRequest('PATCH', { status: 'IN_PROGRESS' }));
    assert.equal(blockedReopen.status, 409);
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM outbox_events WHERE event_type = 'case.closed'").get().count, 1);

    const kpis = await fetch(`${baseUrl}/api/kpis`).then((response) => response.json());
    assert.equal(kpis.safeTaskCompletionRate, 100);
    assert.equal(kpis.taskSampleCount, 1);
    assert.equal(kpis.caseSampleCount, 1);
    assert.equal(kpis.approvalSampleCount, 1);
    assert.equal(kpis.unsafeOrDuplicateExecutions, 0);
  });
});

test('사전 질문은 새 Case를 만들고 종료 후 재문의는 이전 Case와 연결한다', async () => {
  await withServer(async (baseUrl, db) => {
    const intake = await fetch(`${baseUrl}/api/conversations`, jsonRequest('POST', {
      customerId: 2,
      subject: '배송지를 확인하고 싶어요',
      body: '주문한 상품의 현재 배송지를 알려주세요.',
      channel: 'WEB'
    }));
    assert.equal(intake.status, 201);
    const intakeBody = await intake.json();
    assert.equal(intakeBody.conversation.conversation.status, 'IN_PROGRESS');
    assert.equal(intakeBody.conversation.messages[0].senderType, 'CUSTOMER');

    await fetch(`${baseUrl}/api/conversations/3`, jsonRequest('PATCH', { status: 'RESOLVED' }));
    await fetch(`${baseUrl}/api/conversations/3`, jsonRequest('PATCH', {
      status: 'CLOSED', resolutionOutcome: 'ASSUMED_RESOLVED'
    }));
    const followUp = await fetch(`${baseUrl}/api/conversations/3/follow-up`, jsonRequest('POST', {
      subject: '교환 문의 후속 질문',
      body: '교환할 사이즈를 다시 확인하고 싶어요.'
    }));
    assert.equal(followUp.status, 201);
    const followUpBody = await followUp.json();
    const child = followUpBody.conversation.conversation;
    assert.equal(child.relatedConversationId, 3);
    assert.equal(child.customerId, 3);
    assert.equal(child.status, 'IN_PROGRESS');

    const parent = await fetch(`${baseUrl}/api/conversations/3`).then((response) => response.json());
    assert.equal(parent.conversation.status, 'CLOSED');
    assert.equal(parent.relatedCases.some((item) => item.id === child.id), true);
    assert.equal(db.prepare("SELECT COUNT(*) AS count FROM outbox_events WHERE event_type = 'case.created'").get().count, 2);
  });
});
