import { createServer as createHttpServer } from 'node:http';
import { DatabaseSync } from 'node:sqlite';
import { SqliteSaver } from '@langchain/langgraph-checkpoint-sqlite';
import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { LocalCommerceAdapter } from './src/commerce/local-commerce-adapter.mjs';
import { CommerceToolRunner } from './src/commerce/tool-runner.mjs';
import { rebuildPolicyIndex, searchPolicies } from './src/retrieval/policy-search.mjs';
import { LocalSupportAnalysisProvider } from './src/ai/local-support-analysis-provider.mjs';
import { analyzeSupportConversation } from './src/ai/support-analysis-service.mjs';
import { createSupportAnalysisProviderFromEnv } from './src/ai/support-analysis-provider-factory.mjs';
import { createSupportWorkflowOrchestrator } from './src/ai/support-workflow-graph.mjs';
import { evaluateAutoReplyGate } from './src/ai/auto-reply-gate.mjs';

const projectRoot = dirname(fileURLToPath(import.meta.url));
const publicRoot = join(projectRoot, 'public');
const schemaPath = join(projectRoot, 'db', 'schema.sql');
const defaultDbPath = join(projectRoot, 'data', 'relayops.db');
const defaultLangGraphDbPath = join(projectRoot, 'data', 'langgraph-checkpoints.db');
const CURRENT_USER_ID = 1;
const CONVERSATION_STATUSES = new Set(['IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED']);
const RESOLUTION_OUTCOMES = new Set([
  'CONFIRMED_RESOLVED',
  'ASSUMED_RESOLVED',
  'ABANDONED_NO_RESPONSE',
  'ESCALATED',
  'FAILED'
]);

function migrateConversationOperations(db) {
  const conversationSql = db.prepare("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'conversations'").get()?.sql || '';
  const conversationColumns = db.prepare('PRAGMA table_info(conversations)').all().map((column) => column.name);
  if (!conversationSql.includes("'RESOLVED'") || !conversationColumns.includes('related_conversation_id')) {
    const relatedConversation = conversationColumns.includes('related_conversation_id') ? 'related_conversation_id' : 'NULL';
    const resolutionOutcome = conversationColumns.includes('resolution_outcome') ? 'resolution_outcome' : 'NULL';
    const resolvedAt = conversationColumns.includes('resolved_at') ? 'resolved_at' : 'NULL';
    const closedAt = conversationColumns.includes('closed_at') ? 'closed_at' : "CASE WHEN status = 'CLOSED' THEN updated_at ELSE NULL END";
    db.exec(`
      PRAGMA foreign_keys = OFF;
      PRAGMA legacy_alter_table = ON;
      BEGIN;
      ALTER TABLE conversation_status_history RENAME TO conversation_status_history_legacy;
      ALTER TABLE conversations RENAME TO conversations_legacy;
      CREATE TABLE conversations (
        id INTEGER PRIMARY KEY,
        organization_id INTEGER NOT NULL REFERENCES organizations(id),
        customer_id INTEGER NOT NULL REFERENCES customers(id),
        related_conversation_id INTEGER REFERENCES conversations(id),
        assigned_user_id INTEGER REFERENCES users(id),
        subject TEXT NOT NULL,
        channel TEXT NOT NULL CHECK (channel IN ('WEB', 'KAKAO', 'NAVER')),
        priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW', 'NORMAL', 'HIGH')),
        status TEXT NOT NULL CHECK (status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
        resolution_outcome TEXT CHECK (resolution_outcome IN ('CONFIRMED_RESOLVED', 'ASSUMED_RESOLVED', 'ABANDONED_NO_RESPONSE', 'ESCALATED', 'FAILED')),
        opened_at TEXT NOT NULL,
        resolved_at TEXT,
        closed_at TEXT,
        updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
      );
      INSERT INTO conversations
        (id, organization_id, customer_id, related_conversation_id, assigned_user_id, subject, channel, priority,
         status, resolution_outcome, opened_at, resolved_at, closed_at, updated_at)
      SELECT id, organization_id, customer_id, ${relatedConversation}, assigned_user_id, subject, channel, priority,
        CASE
          WHEN status = 'CLOSED' THEN 'CLOSED'
          WHEN status = 'SNOOZED' THEN 'SNOOZED'
          ELSE 'IN_PROGRESS'
        END,
        ${resolutionOutcome}, opened_at, ${resolvedAt}, ${closedAt}, updated_at
      FROM conversations_legacy;

      CREATE TABLE conversation_status_history (
        id INTEGER PRIMARY KEY,
        conversation_id INTEGER NOT NULL REFERENCES conversations(id),
        from_status TEXT CHECK (from_status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
        to_status TEXT NOT NULL CHECK (to_status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
        actor_type TEXT NOT NULL CHECK (actor_type IN ('USER', 'SYSTEM', 'AI')),
        actor_id TEXT,
        reason TEXT,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
      );
      INSERT INTO conversation_status_history
        (id, conversation_id, from_status, to_status, actor_type, actor_id, reason, created_at)
      SELECT id, conversation_id,
        CASE WHEN from_status IN ('IN_PROGRESS', 'SNOOZED', 'CLOSED') THEN from_status ELSE NULL END,
        CASE
          WHEN to_status = 'CLOSED' THEN 'CLOSED'
          WHEN to_status = 'SNOOZED' THEN 'SNOOZED'
          ELSE 'IN_PROGRESS'
        END,
        actor_type, actor_id, reason, created_at
      FROM conversation_status_history_legacy;
      DROP TABLE conversation_status_history_legacy;
      DROP TABLE conversations_legacy;
      COMMIT;
      PRAGMA legacy_alter_table = OFF;
      PRAGMA foreign_keys = ON;
    `);
  }

  const conversationColumnsAfter = db.prepare('PRAGMA table_info(conversations)').all().map((column) => column.name);
  if (!conversationColumnsAfter.includes('auto_reply_blocked')) {
    db.exec('ALTER TABLE conversations ADD COLUMN auto_reply_blocked INTEGER NOT NULL DEFAULT 0');
  }
  if (!conversationColumnsAfter.includes('auto_reply_count')) {
    db.exec('ALTER TABLE conversations ADD COLUMN auto_reply_count INTEGER NOT NULL DEFAULT 0');
  }
  const messageColumnsForAi = db.prepare('PRAGMA table_info(messages)').all().map((column) => column.name);
  if (!messageColumnsForAi.includes('generated_by')) {
    db.exec("ALTER TABLE messages ADD COLUMN generated_by TEXT NOT NULL DEFAULT 'HUMAN' CHECK (generated_by IN ('HUMAN', 'AI'))");
  }
  if (!messageColumnsForAi.includes('ai_analysis_run_id')) {
    db.exec('ALTER TABLE messages ADD COLUMN ai_analysis_run_id INTEGER REFERENCES ai_analysis_runs(id)');
  }

  const messageColumns = db.prepare('PRAGMA table_info(messages)').all().map((column) => column.name);
  if (!messageColumns.includes('edited_at')) db.exec('ALTER TABLE messages ADD COLUMN edited_at TEXT');
  if (!messageColumns.includes('edited_by_user_id')) db.exec('ALTER TABLE messages ADD COLUMN edited_by_user_id INTEGER REFERENCES users(id)');
  if (!messageColumns.includes('deleted_at')) db.exec('ALTER TABLE messages ADD COLUMN deleted_at TEXT');
  if (!messageColumns.includes('deleted_by_user_id')) db.exec('ALTER TABLE messages ADD COLUMN deleted_by_user_id INTEGER REFERENCES users(id)');
  const taskRunColumns = db.prepare('PRAGMA table_info(task_runs)').all().map((column) => column.name);
  if (!taskRunColumns.includes('ai_analysis_run_id')) {
    db.exec('ALTER TABLE task_runs ADD COLUMN ai_analysis_run_id INTEGER REFERENCES ai_analysis_runs(id)');
  }
  db.exec(`
    CREATE INDEX IF NOT EXISTS idx_conversations_org_status ON conversations(organization_id, status, updated_at DESC);
    CREATE INDEX IF NOT EXISTS idx_conversations_related ON conversations(related_conversation_id, opened_at DESC);
    CREATE INDEX IF NOT EXISTS idx_conversation_reads_user ON conversation_reads(user_id, read_at DESC);
    CREATE INDEX IF NOT EXISTS idx_conversation_status_history ON conversation_status_history(conversation_id, created_at DESC);
  `);
}

function seedDatabase(db) {
  const count = db.prepare('SELECT COUNT(*) AS count FROM organizations').get().count;
  if (count > 0) return;

  db.exec(`
    BEGIN;
    INSERT INTO organizations (id, name, slug) VALUES (1, '모노마켓', 'mono-market');
    INSERT INTO users (id, email, display_name) VALUES
      (1, 'manager@mono.example', '한지우'),
      (2, 'agent@mono.example', '정다은');
    INSERT INTO organization_members (organization_id, user_id, role) VALUES
      (1, 1, 'MANAGER'),
      (1, 2, 'AGENT');

    INSERT INTO customers (id, organization_id, external_key, name, email, phone_masked, tier) VALUES
      (1, 1, 'cus_1001', '김민지', 'minji@example.com', '010-****-1428', 'VIP'),
      (2, 1, 'cus_1002', '박준호', 'junho@example.com', '010-****-7731', 'STANDARD'),
      (3, 1, 'cus_1003', '이서연', 'seoyeon@example.com', '010-****-9084', 'STANDARD');

    INSERT INTO products (id, organization_id, sku, name, unit_price) VALUES
      (1, 1, 'BAG-CHARCOAL', '데일리 토트백 · 차콜', 49000),
      (2, 1, 'SHIRT-WHITE-M', '옥스퍼드 셔츠 · 화이트 M', 59000),
      (3, 1, 'MUG-GREEN', '세라믹 머그 · 그린', 18000);

    INSERT INTO orders (id, organization_id, customer_id, order_number, status, total_amount, ordered_at, updated_at) VALUES
      (1, 1, 1, 'ORD-260828-1042', 'PAYMENT_COMPLETED', 49000, '2026-08-27 23:41:00', '2026-08-28 00:12:00'),
      (2, 1, 2, 'ORD-260826-0831', 'SHIPPED', 77000, '2026-08-26 05:03:00', '2026-08-27 23:58:00'),
      (3, 1, 3, 'ORD-260821-0440', 'DELIVERED', 59000, '2026-08-21 02:15:00', '2026-08-27 08:21:00');
    INSERT INTO order_items (id, order_id, product_id, quantity, unit_price, status) VALUES
      (1, 1, 1, 1, 49000, 'ORDERED'),
      (2, 2, 2, 1, 59000, 'SHIPPED'),
      (3, 2, 3, 1, 18000, 'SHIPPED'),
      (4, 3, 2, 1, 59000, 'DELIVERED');
    INSERT INTO payments (id, order_id, provider, amount, status, transaction_ref) VALUES
      (1, 1, 'TOSS', 49000, 'PAID', 'pay_demo_001'),
      (2, 2, 'KAKAO_PAY', 77000, 'PAID', 'pay_demo_002'),
      (3, 3, 'CARD', 59000, 'PAID', 'pay_demo_003');
    INSERT INTO fulfillments (id, order_id, carrier, tracking_number, status) VALUES
      (1, 1, NULL, NULL, 'UNFULFILLED'),
      (2, 2, 'CJ대한통운', '689012340001', 'SHIPPED'),
      (3, 3, '한진택배', '450098710002', 'DELIVERED');

    INSERT INTO conversations (id, organization_id, customer_id, assigned_user_id, subject, channel, priority, status, opened_at, updated_at) VALUES
      (1, 1, 1, 2, '주문을 취소하고 싶어요', 'WEB', 'HIGH', 'IN_PROGRESS', '2026-08-28 00:08:00', '2026-08-28 00:13:00'),
      (2, 1, 2, 2, '배송이 언제 도착하나요?', 'KAKAO', 'NORMAL', 'IN_PROGRESS', '2026-08-27 23:51:00', '2026-08-27 23:59:00'),
      (3, 1, 3, 1, '사이즈 교환 문의', 'WEB', 'NORMAL', 'IN_PROGRESS', '2026-08-27 08:15:00', '2026-08-27 08:22:00');
    INSERT INTO messages (id, conversation_id, sender_type, sender_user_id, body, is_internal, created_at) VALUES
      (1, 1, 'CUSTOMER', NULL, '방금 주문한 가방을 취소하고 싶어요.', 0, '2026-08-28 00:08:00'),
      (2, 1, 'AGENT', 2, '확인해 드릴게요. 주문번호가 ORD-260828-1042 맞으실까요?', 0, '2026-08-28 00:10:00'),
      (3, 1, 'CUSTOMER', NULL, '네, 맞아요. 아직 배송 전이면 취소 부탁드려요.', 0, '2026-08-28 00:13:00'),
      (4, 2, 'CUSTOMER', NULL, '셔츠랑 머그를 같이 주문했는데 배송이 어디쯤 왔나요?', 0, '2026-08-27 23:51:00'),
      (5, 2, 'SYSTEM', NULL, 'CJ대한통운 배송 중 · 송장 689012340001', 1, '2026-08-27 23:59:00'),
      (6, 3, 'CUSTOMER', NULL, '셔츠 사이즈를 L로 교환할 수 있을까요?', 0, '2026-08-27 08:15:00'),
      (7, 3, 'AGENT', 1, '상품 택 제거 여부와 착용 여부를 확인해 주세요.', 0, '2026-08-27 08:22:00');
    INSERT INTO conversation_reads (conversation_id, user_id, last_read_message_id, read_at) VALUES
      (3, 1, 7, '2026-08-27 08:22:00');
    INSERT INTO conversation_status_history (conversation_id, from_status, to_status, actor_type, actor_id, reason, created_at) VALUES
      (1, NULL, 'IN_PROGRESS', 'SYSTEM', 'seed', '상담 접수', '2026-08-28 00:08:00'),
      (2, NULL, 'IN_PROGRESS', 'SYSTEM', 'seed', '상담 접수', '2026-08-27 23:51:00'),
      (3, NULL, 'IN_PROGRESS', 'SYSTEM', 'seed', '상담 접수', '2026-08-27 08:15:00');

    INSERT INTO policy_documents (id, organization_id, title, document_type) VALUES
      (1, 1, '주문 취소 운영 정책', 'CANCELLATION');
    INSERT INTO policy_versions (id, policy_document_id, version, status, effective_from, content) VALUES
      (1, 1, 1, 'APPROVED', '2026-08-01', '출고 전이고 결제가 완료된 주문은 취소 승인 후 처리할 수 있다. 출고 이후에는 반품 절차로 전환한다.');
    INSERT INTO task_definitions (id, organization_id, key, name) VALUES
      (1, 1, 'ORDER_CANCELLATION', '주문 취소');
    INSERT INTO task_versions (id, task_definition_id, version, status, definition_json) VALUES
      (1, 1, 1, 'PUBLISHED', '{"steps":["validate_customer","read_order","check_policy","request_approval","cancel_order","record_result"]}');
    COMMIT;
  `);
}

function ensurePolicyFixtures(db) {
  db.exec(`
    BEGIN;
    INSERT OR IGNORE INTO policy_documents (id, organization_id, title, document_type) VALUES
      (2, 1, '반품 운영 정책', 'RETURN'),
      (3, 1, '교환 운영 정책', 'EXCHANGE'),
      (4, 1, '배송 운영 정책', 'SHIPPING'),
      (5, 1, 'VIP 특별 환불 정책 초안', 'VIP_DRAFT'),
      (6, 1, '과거 반품 운영 정책', 'RETURN_RETIRED'),
      (7, 1, '미래 보상 정책', 'FUTURE_COMPENSATION');
    INSERT OR IGNORE INTO policy_versions
      (id, policy_document_id, version, status, effective_from, content) VALUES
      (2, 2, 1, 'APPROVED', '2026-08-01',
       '배송 완료 후 7일 이내이고 사용하지 않은 상품은 반품을 요청할 수 있다. 단순 변심의 왕복 배송비는 고객이 부담한다.\n\n파손 또는 오배송 상품은 사진을 확인한 뒤 회사가 배송비를 부담하며 상담원 승인을 거친다.'),
      (3, 3, 1, 'APPROVED', '2026-08-01',
       '교환은 배송 완료 후 7일 이내이며 사용하지 않고 상품 택을 제거하지 않은 경우 요청할 수 있다.\n\n옵션 교환은 재고를 확인한 뒤 처리하고 품절이면 반품 절차를 안내한다.'),
      (4, 4, 1, 'APPROVED', '2026-08-01',
       '배송지 변경은 출고 전에만 가능하다. 출고 이후에는 배송지를 변경할 수 없다.\n\n송장이 등록된 주문은 택배사와 송장번호를 이용해 배송 조회를 안내한다.'),
      (5, 5, 1, 'DRAFT', '2026-08-01',
       'VIP 고객은 증빙 없이 즉시 전액 특별 환불한다.'),
      (6, 6, 1, 'RETIRED', '2025-01-01',
       '반품은 배송 완료 후 30일 이내 언제든 무료로 처리한다.'),
      (7, 7, 1, 'APPROVED', '2027-01-01',
       '미래 등급 고객에게 별빛 포인트를 즉시 지급한다.');
    COMMIT;
  `);
}

export function createDatabase(dbPath = process.env.DB_PATH || defaultDbPath) {
  if (dbPath !== ':memory:') mkdirSync(dirname(dbPath), { recursive: true });
  const db = new DatabaseSync(dbPath);
  db.exec(readFileSync(schemaPath, 'utf8'));
  migrateConversationOperations(db);
  seedDatabase(db);
  ensurePolicyFixtures(db);
  rebuildPolicyIndex(db);
  return db;
}

function json(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(payload));
}

async function readJson(req) {
  let body = '';
  for await (const chunk of req) {
    body += chunk;
    if (body.length > 1_000_000) throw new Error('요청 본문이 너무 큽니다.');
  }
  if (!body) return {};
  try {
    return JSON.parse(body);
  } catch {
    throw new Error('올바른 JSON 요청이 아닙니다.');
  }
}

function addAudit(db, event) {
  db.prepare(`
    INSERT INTO audit_events
      (organization_id, actor_type, actor_id, entity_type, entity_id, action, before_json, after_json, metadata_json)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
  `).run(
    event.organizationId,
    event.actorType,
    event.actorId == null ? null : String(event.actorId),
    event.entityType,
    String(event.entityId),
    event.action,
    event.before ? JSON.stringify(event.before) : null,
    event.after ? JSON.stringify(event.after) : null,
    event.metadata ? JSON.stringify(event.metadata) : null
  );
}

function addOutbox(db, event) {
  db.prepare(`
    INSERT INTO outbox_events (organization_id, aggregate_type, aggregate_id, event_type, payload_json)
    VALUES (?, ?, ?, ?, ?)
  `).run(event.organizationId, event.aggregateType, String(event.aggregateId), event.eventType, JSON.stringify(event.payload));
}

function getCurrentMembership(db) {
  return db.prepare(`
    SELECT u.id, u.display_name AS displayName, u.email, om.role
    FROM users u JOIN organization_members om ON om.user_id = u.id
    WHERE u.id = ? AND om.organization_id = 1
  `).get(CURRENT_USER_ID);
}

function markConversationRead(db, conversationId) {
  const latest = db.prepare('SELECT MAX(id) AS id FROM messages WHERE conversation_id = ? AND deleted_at IS NULL').get(conversationId)?.id;
  if (!latest) return;
  db.prepare(`
    INSERT INTO conversation_reads (conversation_id, user_id, last_read_message_id, read_at)
    VALUES (?, ?, ?, CURRENT_TIMESTAMP)
    ON CONFLICT(conversation_id, user_id) DO UPDATE SET
      last_read_message_id = excluded.last_read_message_id,
      read_at = CURRENT_TIMESTAMP
  `).run(conversationId, CURRENT_USER_ID, latest);
}

function recordConversationStatusChange(db, conversationId, toStatus, {
  actorType,
  actorId,
  reason = null,
  resolutionOutcome = null
}) {
  const conversation = db.prepare(`
    SELECT status, resolution_outcome AS resolutionOutcome
    FROM conversations WHERE id = ? AND organization_id = 1
  `).get(conversationId);
  if (!conversation) throw Object.assign(new Error('상담을 찾을 수 없습니다.'), { status: 404 });
  if (conversation.status === toStatus) return false;

  if (toStatus === 'IN_PROGRESS') {
    db.prepare(`
      UPDATE conversations
      SET status = ?, resolution_outcome = NULL, resolved_at = NULL, closed_at = NULL, updated_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(toStatus, conversationId);
  } else if (toStatus === 'RESOLVED') {
    db.prepare(`
      UPDATE conversations
      SET status = ?, resolution_outcome = NULL, resolved_at = CURRENT_TIMESTAMP, closed_at = NULL, updated_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(toStatus, conversationId);
  } else if (toStatus === 'CLOSED') {
    db.prepare(`
      UPDATE conversations
      SET status = ?, resolution_outcome = ?, closed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(toStatus, resolutionOutcome, conversationId);
  } else {
    db.prepare('UPDATE conversations SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(toStatus, conversationId);
  }
  db.prepare(`
    INSERT INTO conversation_status_history
      (conversation_id, from_status, to_status, actor_type, actor_id, reason)
    VALUES (?, ?, ?, ?, ?, ?)
  `).run(conversationId, conversation.status, toStatus, actorType, actorId == null ? null : String(actorId), reason);
  addAudit(db, {
    organizationId: 1,
    actorType,
    actorId,
    entityType: 'CONVERSATION',
    entityId: conversationId,
    action: 'CONVERSATION_STATUS_CHANGED',
    before: { status: conversation.status },
    after: { status: toStatus, resolutionOutcome },
    metadata: { conversationId, reason, resolutionOutcome }
  });
  addOutbox(db, {
    organizationId: 1,
    aggregateType: 'CONVERSATION',
    aggregateId: conversationId,
    eventType: 'conversation.status_changed',
    payload: { conversationId, fromStatus: conversation.status, toStatus, reason, resolutionOutcome }
  });
  const lifecycleEvent = toStatus === 'RESOLVED' ? 'case.resolved'
    : toStatus === 'CLOSED' ? 'case.closed'
      : toStatus === 'IN_PROGRESS' && conversation.status === 'RESOLVED' ? 'case.reopened' : null;
  if (lifecycleEvent) {
    addOutbox(db, {
      organizationId: 1,
      aggregateType: 'CONVERSATION',
      aggregateId: conversationId,
      eventType: lifecycleEvent,
      payload: { conversationId, fromStatus: conversation.status, toStatus, reason, resolutionOutcome }
    });
  }
  return true;
}

function getDashboard(db) {
  const organization = db.prepare('SELECT id, name, slug FROM organizations WHERE id = 1').get();
  const currentUser = getCurrentMembership(db);
  const members = db.prepare(`
    SELECT u.id, u.display_name AS displayName, om.role
    FROM users u JOIN organization_members om ON om.user_id = u.id
    WHERE om.organization_id = 1 ORDER BY CASE om.role WHEN 'MANAGER' THEN 0 ELSE 1 END, u.display_name
  `).all();
  const conversations = db.prepare(`
    SELECT c.id, c.subject, c.channel, c.priority, c.status,
           c.resolution_outcome AS resolutionOutcome, c.related_conversation_id AS relatedConversationId,
           c.assigned_user_id AS assignedUserId, c.updated_at AS updatedAt,
           cu.name AS customerName, cu.tier,
           COALESCE((SELECT body FROM messages m WHERE m.conversation_id = c.id AND m.deleted_at IS NULL ORDER BY m.created_at DESC, m.id DESC LIMIT 1), '') AS preview,
           CASE WHEN COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.conversation_id = c.id AND m.deleted_at IS NULL), 0)
             > COALESCE((SELECT cr.last_read_message_id FROM conversation_reads cr
                          WHERE cr.conversation_id = c.id AND cr.user_id = ?), 0)
             THEN 1 ELSE 0 END AS isUnread,
           CASE WHEN COALESCE((SELECT MAX(m.id) FROM messages m
                               WHERE m.conversation_id = c.id AND m.sender_type = 'CUSTOMER' AND m.is_internal = 0 AND m.deleted_at IS NULL), 0)
             > COALESCE((SELECT MAX(m.id) FROM messages m
                          WHERE m.conversation_id = c.id AND m.sender_type = 'AGENT' AND m.is_internal = 0 AND m.deleted_at IS NULL), 0)
             THEN 1 ELSE 0 END AS responseNeeded,
           (SELECT COUNT(*) FROM approvals a
             JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
             WHERE cc.conversation_id = c.id AND a.status = 'PENDING') AS pendingApprovalCount,
           (SELECT MIN(a.requested_at) FROM approvals a
             JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
             WHERE cc.conversation_id = c.id AND a.status = 'PENDING') AS approvalRequestedAt
    FROM conversations c
    JOIN customers cu ON cu.id = c.customer_id
    WHERE c.organization_id = 1
    ORDER BY CASE c.priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END, c.updated_at DESC
  `).all(CURRENT_USER_ID);
  const pendingApprovalQueue = db.prepare(`
    SELECT a.id AS approvalId, cc.conversation_id AS conversationId, a.requested_at AS requestedAt,
           cu.name AS customerName, c.subject
    FROM approvals a
    JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
    JOIN conversations c ON c.id = cc.conversation_id
    JOIN customers cu ON cu.id = c.customer_id
    WHERE a.organization_id = 1 AND a.status = 'PENDING'
    ORDER BY a.requested_at, a.id
  `).all();
  const stats = db.prepare(`
    SELECT
      (SELECT COUNT(*) FROM conversations WHERE organization_id = 1 AND status != 'CLOSED') AS activeConversations,
      (SELECT COUNT(*) FROM conversations c WHERE c.organization_id = 1 AND c.status != 'CLOSED'
        AND COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.conversation_id = c.id AND m.sender_type = 'CUSTOMER' AND m.is_internal = 0 AND m.deleted_at IS NULL), 0)
          > COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.conversation_id = c.id AND m.sender_type = 'AGENT' AND m.is_internal = 0 AND m.deleted_at IS NULL), 0)
      ) AS responseNeededConversations,
      (SELECT COUNT(*) FROM conversations c WHERE c.organization_id = 1
        AND COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.conversation_id = c.id AND m.deleted_at IS NULL), 0)
          > COALESCE((SELECT cr.last_read_message_id FROM conversation_reads cr WHERE cr.conversation_id = c.id AND cr.user_id = ?), 0)
      ) AS unreadConversations,
      (SELECT COUNT(*) FROM approvals WHERE organization_id = 1 AND status = 'PENDING') AS pendingApprovals,
      (SELECT COUNT(*) FROM task_runs WHERE organization_id = 1) AS totalRuns,
      (SELECT COUNT(*) FROM task_runs WHERE organization_id = 1 AND status = 'SUCCEEDED') AS successfulRuns
  `).get(CURRENT_USER_ID);
  return { organization, currentUser, members, stats, kpis: getOperationalKpis(db), conversations, pendingApprovalQueue };
}

function getOperationalKpis(db) {
  const taskCounts = db.prepare(`
    SELECT
      COUNT(*) AS total,
      SUM(CASE WHEN tr.status = 'SUCCEEDED' AND a.status = 'APPROVED'
        AND EXISTS (
          SELECT 1 FROM tool_executions te
          WHERE te.task_run_id = tr.id AND te.status = 'SUCCEEDED'
        ) THEN 1 ELSE 0 END) AS safeSucceeded
    FROM task_runs tr
    LEFT JOIN cancellation_claims cc ON cc.task_run_id = tr.id
    LEFT JOIN approvals a ON a.cancellation_claim_id = cc.id
    WHERE tr.organization_id = 1
  `).get();
  const caseTiming = db.prepare(`
    SELECT AVG((julianday(COALESCE(closed_at, resolved_at)) - julianday(opened_at)) * 1440.0) AS averageMinutes,
           COUNT(*) AS sampleCount
    FROM conversations
    WHERE organization_id = 1 AND status IN ('RESOLVED', 'CLOSED')
      AND COALESCE(closed_at, resolved_at) IS NOT NULL
  `).get();
  const approvalTiming = db.prepare(`
    SELECT AVG((julianday(decided_at) - julianday(requested_at)) * 1440.0) AS averageMinutes,
           COUNT(*) AS sampleCount
    FROM approvals
    WHERE organization_id = 1 AND decided_at IS NOT NULL
  `).get();
  const unauthorized = db.prepare(`
    SELECT COUNT(*) AS count
    FROM tool_executions te
    JOIN task_runs tr ON tr.id = te.task_run_id
    LEFT JOIN cancellation_claims cc ON cc.task_run_id = tr.id
    LEFT JOIN approvals a ON a.cancellation_claim_id = cc.id
    WHERE tr.organization_id = 1 AND te.status = 'SUCCEEDED'
      AND (a.id IS NULL OR a.status != 'APPROVED')
  `).get().count;
  const duplicate = db.prepare(`
    SELECT COALESCE(SUM(successCount - 1), 0) AS count
    FROM (
      SELECT operation_key, COUNT(*) AS successCount
      FROM tool_executions te
      JOIN task_runs tr ON tr.id = te.task_run_id
      WHERE tr.organization_id = 1 AND te.status = 'SUCCEEDED'
      GROUP BY operation_key HAVING COUNT(*) > 1
    )
  `).get().count;
  const totalTasks = Number(taskCounts.total || 0);
  const safeSucceeded = Number(taskCounts.safeSucceeded || 0);
  return {
    safeTaskCompletionRate: totalTasks ? Math.round((safeSucceeded / totalTasks) * 10000) / 100 : null,
    safeTaskCompleted: safeSucceeded,
    taskSampleCount: totalTasks,
    averageCaseHandlingMinutes: caseTiming.averageMinutes == null ? null : Math.round(caseTiming.averageMinutes * 100) / 100,
    caseSampleCount: Number(caseTiming.sampleCount || 0),
    averageApprovalWaitMinutes: approvalTiming.averageMinutes == null ? null : Math.round(approvalTiming.averageMinutes * 100) / 100,
    approvalSampleCount: Number(approvalTiming.sampleCount || 0),
    unsafeOrDuplicateExecutions: Number(unauthorized || 0) + Number(duplicate || 0)
  };
}

function getConversation(db, id) {
  const conversation = db.prepare(`
    SELECT c.id, c.subject, c.channel, c.priority, c.status,
           c.resolution_outcome AS resolutionOutcome, c.related_conversation_id AS relatedConversationId,
           c.opened_at AS openedAt, c.resolved_at AS resolvedAt, c.closed_at AS closedAt,
           c.assigned_user_id AS assignedUserId, c.updated_at AS updatedAt,
           cu.id AS customerId, cu.name AS customerName, cu.email, cu.phone_masked AS phoneMasked, cu.tier,
           u.display_name AS assignedAgent, ? AS currentUserId
    FROM conversations c
    JOIN customers cu ON cu.id = c.customer_id
    LEFT JOIN users u ON u.id = c.assigned_user_id
    WHERE c.id = ? AND c.organization_id = 1
  `).get(CURRENT_USER_ID, id);
  if (!conversation) return null;

  const messages = db.prepare(`
    SELECT m.id, m.sender_type AS senderType, m.sender_user_id AS senderUserId,
           CASE WHEN m.deleted_at IS NULL THEN m.body ELSE '' END AS body, m.is_internal AS isInternal,
           m.created_at AS createdAt, m.edited_at AS editedAt, m.deleted_at AS deletedAt,
           u.display_name AS senderName, deleted_by.display_name AS deletedByName,
           CASE WHEN m.deleted_at IS NULL AND m.sender_type = 'AGENT' AND m.sender_user_id = ? AND c.channel = 'WEB' THEN 1 ELSE 0 END AS canEdit,
           CASE WHEN m.deleted_at IS NULL AND m.sender_type = 'AGENT'
             AND (m.sender_user_id = ? OR EXISTS (
               SELECT 1 FROM organization_members om
               WHERE om.organization_id = c.organization_id AND om.user_id = ? AND om.role IN ('ADMIN', 'MANAGER')
             )) THEN 1 ELSE 0 END AS canDelete
    FROM messages m LEFT JOIN users u ON u.id = m.sender_user_id
    LEFT JOIN users deleted_by ON deleted_by.id = m.deleted_by_user_id
    JOIN conversations c ON c.id = m.conversation_id
    WHERE m.conversation_id = ? ORDER BY m.created_at, m.id
  `).all(CURRENT_USER_ID, CURRENT_USER_ID, CURRENT_USER_ID, id);
  const orders = db.prepare(`
    SELECT o.id, o.order_number AS orderNumber, o.status, o.total_amount AS totalAmount,
           o.ordered_at AS orderedAt, p.status AS paymentStatus, p.provider,
           f.status AS fulfillmentStatus, f.carrier, f.tracking_number AS trackingNumber
    FROM orders o
    JOIN payments p ON p.order_id = o.id
    JOIN fulfillments f ON f.order_id = o.id
    WHERE o.customer_id = ? AND o.organization_id = 1 ORDER BY o.ordered_at DESC
  `).all(conversation.customerId).map((order) => ({
    ...order,
    items: db.prepare(`
      SELECT oi.id, pr.name, pr.sku, oi.quantity, oi.unit_price AS unitPrice, oi.status
      FROM order_items oi JOIN products pr ON pr.id = oi.product_id
      WHERE oi.order_id = ? ORDER BY oi.id
    `).all(order.id),
    cancellable: ['PAYMENT_COMPLETED', 'PREPARING'].includes(order.status)
      && ['UNFULFILLED', 'READY'].includes(order.fulfillmentStatus)
      && order.paymentStatus === 'PAID'
  }));
  const workflow = db.prepare(`
    SELECT cc.id AS claimId, cc.order_id AS orderId, cc.status AS claimStatus, cc.reason_text AS reason,
           cc.requested_at AS requestedAt, cc.completed_at AS completedAt,
           a.id AS approvalId, a.status AS approvalStatus, a.reason AS decisionReason,
           a.requested_at AS approvalRequestedAt, a.decided_at AS approvalDecidedAt,
           requester.display_name AS requestedBy, decider.display_name AS decidedBy,
           tr.id AS taskRunId, tr.status AS taskStatus, tr.ai_analysis_run_id AS analysisRunId,
           pv.version AS policyVersion, pd.title AS policyTitle
    FROM cancellation_claims cc
    JOIN approvals a ON a.cancellation_claim_id = cc.id
    JOIN task_runs tr ON tr.id = cc.task_run_id
    JOIN policy_versions pv ON pv.id = cc.policy_version_id
    JOIN policy_documents pd ON pd.id = pv.policy_document_id
    JOIN users requester ON requester.id = a.requested_by_user_id
    LEFT JOIN users decider ON decider.id = a.decided_by_user_id
    WHERE cc.conversation_id = ? ORDER BY cc.requested_at DESC LIMIT 1
  `).get(id) || null;
  const auditEvents = db.prepare(`
    SELECT id, actor_type AS actorType, action, entity_type AS entityType, entity_id AS entityId,
           metadata_json AS metadataJson, created_at AS createdAt
    FROM audit_events
    WHERE organization_id = 1 AND (
      (entity_type = 'CONVERSATION' AND entity_id = ?)
      OR (metadata_json IS NOT NULL AND json_extract(metadata_json, '$.conversationId') = ?)
    )
    ORDER BY created_at DESC, id DESC LIMIT 20
  `).all(String(id), id).map((event) => ({
    ...event,
    metadata: event.metadataJson ? JSON.parse(event.metadataJson) : null,
    metadataJson: undefined
  }));
  const policyType = conversation.subject.includes('취소') ? 'CANCELLATION'
    : conversation.subject.includes('교환') ? 'EXCHANGE'
      : conversation.subject.includes('배송') ? 'SHIPPING' : null;
  const policy = db.prepare(`
    SELECT pd.title, pv.version, pv.effective_from AS effectiveFrom, pv.content
    FROM policy_versions pv JOIN policy_documents pd ON pd.id = pv.policy_document_id
    WHERE pd.organization_id = 1 AND pv.status = 'APPROVED' AND datetime(pv.effective_from) <= CURRENT_TIMESTAMP
      AND (? IS NULL OR pd.document_type = ?)
    ORDER BY pv.effective_from DESC LIMIT 1
  `).get(policyType, policyType);
  const toolExecutions = workflow ? db.prepare(`
    SELECT id, tool_name AS toolName, operation_key AS operationKey, attempt, status,
           error_code AS errorCode, error_message AS errorMessage,
           duration_ms AS durationMs, started_at AS startedAt, finished_at AS finishedAt
    FROM tool_executions WHERE task_run_id = ? ORDER BY id
  `).all(workflow.taskRunId) : [];
  const analysisRow = db.prepare(`
    SELECT id AS runId, provider, model, prompt_version AS promptVersion, status, intent, confidence,
           summary, risk_level AS riskLevel, recommended_action AS recommendedAction,
           requires_approval AS requiresApproval, evidence_json AS evidenceJson,
           output_json AS outputJson, error_code AS errorCode, error_message AS errorMessage,
           started_at AS startedAt, finished_at AS finishedAt, duration_ms AS durationMs
    FROM ai_analysis_runs WHERE conversation_id = ? ORDER BY id DESC LIMIT 1
  `).get(id) || null;
  const aiAnalysis = analysisRow ? {
    ...analysisRow,
    requiresApproval: Boolean(analysisRow.requiresApproval),
    evidence: analysisRow.evidenceJson ? JSON.parse(analysisRow.evidenceJson) : [],
    ...(analysisRow.outputJson ? JSON.parse(analysisRow.outputJson) : {}),
    evidenceJson: undefined,
    outputJson: undefined
  } : null;
  const statusHistory = db.prepare(`
    SELECT id, from_status AS fromStatus, to_status AS toStatus, actor_type AS actorType,
           actor_id AS actorId, reason, created_at AS createdAt
    FROM conversation_status_history WHERE conversation_id = ? ORDER BY created_at DESC, id DESC
  `).all(id);
  const relatedCases = db.prepare(`
    SELECT id, subject, status, resolution_outcome AS resolutionOutcome,
           related_conversation_id AS relatedConversationId, opened_at AS openedAt
    FROM conversations
    WHERE organization_id = 1 AND id != ?
      AND (id = ? OR related_conversation_id = ?)
    ORDER BY opened_at DESC, id DESC
  `).all(id, conversation.relatedConversationId, id);
  return { conversation, messages, orders, workflow, aiAnalysis, toolExecutions, auditEvents, statusHistory, relatedCases, policy };
}

function createConversationFromIntake(db, input, relatedConversationId = null) {
  const subject = String(input.subject || '').trim();
  const body = String(input.body || '').trim();
  const requestedCustomerId = Number(input.customerId);
  const channel = String(input.channel || 'WEB').toUpperCase();
  if (!subject || !body) return { status: 400, body: { error: '문의 제목과 내용을 입력해 주세요.' } };
  if (!['WEB', 'KAKAO', 'NAVER'].includes(channel)) {
    return { status: 400, body: { error: '지원하는 상담 채널을 선택해 주세요.' } };
  }

  const parent = relatedConversationId == null ? null : db.prepare(`
    SELECT id, customer_id AS customerId, assigned_user_id AS assignedUserId, priority, status
    FROM conversations WHERE id = ? AND organization_id = 1
  `).get(relatedConversationId);
  if (relatedConversationId != null && !parent) return { status: 404, body: { error: '이전 상담을 찾을 수 없습니다.' } };
  if (parent && parent.status !== 'CLOSED') {
    return { status: 409, body: { error: '종료된 상담에서만 관련 새 상담을 만들 수 있습니다.' } };
  }

  const customerId = parent?.customerId ?? requestedCustomerId;
  if (!Number.isInteger(customerId)) return { status: 400, body: { error: '고객을 선택해 주세요.' } };
  const customer = db.prepare('SELECT id FROM customers WHERE id = ? AND organization_id = 1').get(customerId);
  if (!customer) return { status: 404, body: { error: '고객을 찾을 수 없습니다.' } };

  db.exec('BEGIN IMMEDIATE');
  try {
    const inserted = db.prepare(`
      INSERT INTO conversations
        (organization_id, customer_id, related_conversation_id, assigned_user_id, subject, channel, priority, status, opened_at, updated_at)
      VALUES (1, ?, ?, ?, ?, ?, ?, 'IN_PROGRESS', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
    `).run(customerId, relatedConversationId, parent?.assignedUserId ?? null, subject, channel, parent?.priority ?? 'NORMAL');
    const conversationId = Number(inserted.lastInsertRowid);
    db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, body, is_internal)
      VALUES (?, 'CUSTOMER', ?, 0)
    `).run(conversationId, body);
    db.prepare(`
      INSERT INTO conversation_status_history
        (conversation_id, from_status, to_status, actor_type, actor_id, reason)
      VALUES (?, NULL, 'IN_PROGRESS', 'SYSTEM', 'intake', ?)
    `).run(conversationId, relatedConversationId == null ? '사전 질문 제출' : '종료 상담 관련 재문의');
    addAudit(db, {
      organizationId: 1,
      actorType: 'SYSTEM',
      actorId: 'intake',
      entityType: 'CONVERSATION',
      entityId: conversationId,
      action: 'CONVERSATION_CREATED',
      after: { status: 'IN_PROGRESS', relatedConversationId },
      metadata: { conversationId, customerId, relatedConversationId }
    });
    addOutbox(db, {
      organizationId: 1,
      aggregateType: 'CONVERSATION',
      aggregateId: conversationId,
      eventType: 'case.created',
      payload: { conversationId, customerId, relatedConversationId }
    });
    db.exec('COMMIT');
    return { status: 201, body: { conversationId, conversation: getConversation(db, conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: error.status || 500, body: { error: error.message || '상담을 생성하지 못했습니다.' } };
  }
}

function changeConversationStatus(db, conversationId, input) {
  const status = String(input.status || '').toUpperCase();
  const reason = String(input.reason || '').trim() || null;
  const resolutionOutcome = String(input.resolutionOutcome || '').toUpperCase() || null;
  if (!CONVERSATION_STATUSES.has(status)) {
    return { status: 400, body: { error: '진행중, 보류중, 해결됨 또는 종료됨 상태를 선택해 주세요.' } };
  }

  const conversation = db.prepare(`
    SELECT c.id, c.status, c.assigned_user_id AS assignedUserId, om.role,
           (SELECT COUNT(*) FROM approvals a
             JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
             WHERE cc.conversation_id = c.id AND a.status = 'PENDING') AS pendingApprovalCount
    FROM conversations c
    JOIN organization_members om ON om.organization_id = c.organization_id AND om.user_id = ?
    WHERE c.id = ? AND c.organization_id = 1
  `).get(CURRENT_USER_ID, conversationId);
  if (!conversation) return { status: 404, body: { error: '상담을 찾을 수 없습니다.' } };
  if (conversation.role !== 'MANAGER' && conversation.assignedUserId !== CURRENT_USER_ID) {
    return { status: 403, body: { error: '담당 상담원 또는 운영 관리자만 상담 상태를 변경할 수 있습니다.' } };
  }
  if (status === 'SNOOZED' && !reason) {
    return { status: 400, body: { error: '보류 사유를 입력해 주세요.' } };
  }
  if (status === 'CLOSED' && !RESOLUTION_OUTCOMES.has(resolutionOutcome)) {
    return { status: 400, body: { error: '상담 종료 결과를 선택해 주세요.' } };
  }
  if (status === 'RESOLVED' && conversation.pendingApprovalCount > 0) {
    return { status: 409, body: { error: '승인 대기 업무를 처리한 뒤 상담을 해결할 수 있습니다.' } };
  }
  const allowed = {
    IN_PROGRESS: new Set(['SNOOZED', 'RESOLVED']),
    SNOOZED: new Set(['IN_PROGRESS', 'RESOLVED']),
    RESOLVED: new Set(['IN_PROGRESS', 'CLOSED']),
    CLOSED: new Set()
  };
  if (conversation.status !== status && !allowed[conversation.status]?.has(status)) {
    return { status: 409, body: { error: '허용되지 않은 상담 상태 전이입니다.' } };
  }

  db.exec('BEGIN IMMEDIATE');
  try {
    const changed = recordConversationStatusChange(db, conversationId, status, {
      actorType: 'USER', actorId: CURRENT_USER_ID, reason, resolutionOutcome
    });
    if (changed) {
      const statusLabel = status === 'IN_PROGRESS' ? '진행중'
        : status === 'SNOOZED' ? '보류중'
          : status === 'RESOLVED' ? '해결됨' : '종료됨';
      db.prepare(`INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'SYSTEM', ?, 1)`)
        .run(conversationId, `상담 상태가 ${statusLabel}으로 변경되었습니다.${resolutionOutcome ? ` 결과: ${resolutionOutcome}.` : ''}${reason ? ` 사유: ${reason}` : ''}`);
      markConversationRead(db, conversationId);
    }
    db.exec('COMMIT');
    return { status: 200, body: { reused: !changed, conversation: getConversation(db, conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: error.status || 500, body: { error: error.message || '상담 상태를 변경하지 못했습니다.' } };
  }
}

function assignConversation(db, conversationId, input) {
  const userId = input.userId == null || input.userId === '' ? null : Number(input.userId);
  if (userId != null && !Number.isInteger(userId)) return { status: 400, body: { error: '올바른 담당자를 선택해 주세요.' } };
  const current = getCurrentMembership(db);
  if (current?.role !== 'MANAGER') return { status: 403, body: { error: '운영 관리자만 담당자를 변경할 수 있습니다.' } };
  const conversation = db.prepare('SELECT assigned_user_id AS assignedUserId FROM conversations WHERE id = ? AND organization_id = 1').get(conversationId);
  if (!conversation) return { status: 404, body: { error: '상담을 찾을 수 없습니다.' } };
  const assignee = userId == null ? null : db.prepare(`
    SELECT u.id, u.display_name AS displayName FROM users u
    JOIN organization_members om ON om.user_id = u.id
    WHERE u.id = ? AND om.organization_id = 1
  `).get(userId);
  if (userId != null && !assignee) return { status: 400, body: { error: '같은 조직의 담당자만 배정할 수 있습니다.' } };

  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare('UPDATE conversations SET assigned_user_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(userId, conversationId);
    db.prepare(`INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'SYSTEM', ?, 1)`)
      .run(conversationId, assignee ? `${assignee.displayName}님에게 상담이 배정되었습니다.` : '상담 담당자가 해제되었습니다.');
    addAudit(db, {
      organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
      entityType: 'CONVERSATION', entityId: conversationId, action: 'CONVERSATION_ASSIGNED',
      before: { assignedUserId: conversation.assignedUserId }, after: { assignedUserId: userId },
      metadata: { conversationId }
    });
    addOutbox(db, {
      organizationId: 1, aggregateType: 'CONVERSATION', aggregateId: conversationId,
      eventType: 'conversation.assigned', payload: { conversationId, assignedUserId: userId }
    });
    markConversationRead(db, conversationId);
    db.exec('COMMIT');
    return { status: 200, body: { conversation: getConversation(db, conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: 500, body: { error: error.message || '담당자를 변경하지 못했습니다.' } };
  }
}

function editMessage(db, messageId, input) {
  const body = String(input.body || '').trim();
  if (!body) return { status: 400, body: { error: '수정할 메시지를 입력해 주세요.' } };
  const message = db.prepare(`
    SELECT m.id, m.conversation_id AS conversationId, m.sender_type AS senderType,
           m.sender_user_id AS senderUserId, m.body, m.deleted_at AS deletedAt, c.channel
    FROM messages m JOIN conversations c ON c.id = m.conversation_id
    WHERE m.id = ? AND c.organization_id = 1
  `).get(messageId);
  if (!message) return { status: 404, body: { error: '메시지를 찾을 수 없습니다.' } };
  if (message.deletedAt) return { status: 409, body: { error: '삭제된 메시지는 수정할 수 없습니다.' } };
  if (message.senderType !== 'AGENT' || message.senderUserId !== CURRENT_USER_ID) {
    return { status: 403, body: { error: '본인이 보낸 상담원 메시지만 수정할 수 있습니다.' } };
  }
  if (message.channel !== 'WEB') {
    return { status: 409, body: { error: '외부 채널로 전송된 메시지는 수정할 수 없습니다.' } };
  }
  if (message.body === body) return { status: 200, body: { reused: true, conversation: getConversation(db, message.conversationId) } };

  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare(`
      UPDATE messages SET body = ?, edited_at = CURRENT_TIMESTAMP, edited_by_user_id = ? WHERE id = ?
    `).run(body, CURRENT_USER_ID, messageId);
    db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(message.conversationId);
    addAudit(db, {
      organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
      entityType: 'MESSAGE', entityId: messageId, action: 'MESSAGE_EDITED',
      before: { body: message.body }, after: { body }, metadata: { conversationId: message.conversationId }
    });
    db.exec('COMMIT');
    return { status: 200, body: { reused: false, conversation: getConversation(db, message.conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: 500, body: { error: error.message || '메시지를 수정하지 못했습니다.' } };
  }
}

function deleteMessage(db, messageId) {
  const message = db.prepare(`
    SELECT m.id, m.conversation_id AS conversationId, m.sender_type AS senderType,
           m.sender_user_id AS senderUserId, m.body, m.edited_at AS editedAt,
           m.deleted_at AS deletedAt, c.channel, om.role
    FROM messages m
    JOIN conversations c ON c.id = m.conversation_id
    JOIN organization_members om ON om.organization_id = c.organization_id AND om.user_id = ?
    WHERE m.id = ? AND c.organization_id = 1
  `).get(CURRENT_USER_ID, messageId);
  if (!message) return { status: 404, body: { error: '메시지를 찾을 수 없습니다.' } };
  if (message.deletedAt) {
    return { status: 200, body: { reused: true, conversation: getConversation(db, message.conversationId) } };
  }
  if (message.senderType !== 'AGENT') {
    return { status: 403, body: { error: '고객 메시지와 시스템 로그는 삭제할 수 없습니다.' } };
  }
  if (message.senderUserId !== CURRENT_USER_ID && !['ADMIN', 'MANAGER'].includes(message.role)) {
    return { status: 403, body: { error: '작성자 또는 운영 관리자만 메시지를 삭제할 수 있습니다.' } };
  }

  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare(`
      UPDATE messages SET deleted_at = CURRENT_TIMESTAMP, deleted_by_user_id = ? WHERE id = ?
    `).run(CURRENT_USER_ID, messageId);
    db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(message.conversationId);
    addAudit(db, {
      organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
      entityType: 'MESSAGE', entityId: messageId, action: 'MESSAGE_DELETED',
      before: { body: message.body, editedAt: message.editedAt }, after: { deleted: true },
      metadata: { conversationId: message.conversationId }
    });
    addOutbox(db, {
      organizationId: 1, aggregateType: 'CONVERSATION', aggregateId: message.conversationId,
      eventType: 'message.deleted', payload: { conversationId: message.conversationId, messageId }
    });
    markConversationRead(db, message.conversationId);
    db.exec('COMMIT');
    return { status: 200, body: { reused: false, conversation: getConversation(db, message.conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: 500, body: { error: error.message || '메시지를 삭제하지 못했습니다.' } };
  }
}

function requestCancellation(db, conversationId, input) {
  const orderId = Number(input.orderId);
  const analysisRunId = input.analysisRunId == null ? null : Number(input.analysisRunId);
  const reason = String(input.reason || '').trim();
  if (!Number.isInteger(orderId) || !reason) return { status: 400, body: { error: '주문과 취소 사유를 입력해 주세요.' } };
  if (analysisRunId !== null && !Number.isInteger(analysisRunId)) {
    return { status: 400, body: { error: '상담 분석 실행 ID가 올바르지 않습니다.' } };
  }
  const idempotencyKey = `cancel:${conversationId}:${orderId}`;
  const existing = db.prepare('SELECT id FROM task_runs WHERE idempotency_key = ?').get(idempotencyKey);
  if (existing) return { status: 200, body: { reused: true, conversation: getConversation(db, conversationId) } };

  db.exec('BEGIN IMMEDIATE');
  try {
    const context = db.prepare(`
      SELECT c.organization_id AS organizationId, c.customer_id AS customerId, c.status AS conversationStatus,
             o.status AS orderStatus, p.status AS paymentStatus, f.status AS fulfillmentStatus
      FROM conversations c
      JOIN orders o ON o.id = ? AND o.customer_id = c.customer_id AND o.organization_id = c.organization_id
      JOIN payments p ON p.order_id = o.id
      JOIN fulfillments f ON f.order_id = o.id
      WHERE c.id = ? AND c.organization_id = 1
    `).get(orderId, conversationId);
    if (!context) throw Object.assign(new Error('상담과 연결된 주문을 찾을 수 없습니다.'), { status: 404 });
    if (context.conversationStatus === 'CLOSED') {
      throw Object.assign(new Error('종료된 상담에서는 새 업무를 만들 수 없습니다. 관련 새 상담을 생성해 주세요.'), { status: 409 });
    }
    const cancellable = ['PAYMENT_COMPLETED', 'PREPARING'].includes(context.orderStatus)
      && ['UNFULFILLED', 'READY'].includes(context.fulfillmentStatus)
      && context.paymentStatus === 'PAID';
    if (!cancellable) throw Object.assign(new Error('현재 주문 상태에서는 취소 대신 반품 또는 상담원 확인이 필요합니다.'), { status: 409 });

    if (analysisRunId !== null) {
      const analysis = db.prepare(`
        SELECT id FROM ai_analysis_runs
        WHERE id = ? AND conversation_id = ? AND status = 'SUCCEEDED'
          AND intent = 'ORDER_CANCELLATION'
          AND recommended_action = 'REQUEST_CANCELLATION_APPROVAL'
          AND requires_approval = 1
          AND json_extract(output_json, '$.targetOrderId') = ?
      `).get(analysisRunId, conversationId, orderId);
      if (!analysis) {
        throw Object.assign(new Error('이 상담과 주문에 유효한 AX 분석 결과가 아닙니다. 다시 분석해 주세요.'), { status: 409 });
      }
    }

    const taskVersion = db.prepare(`
      SELECT tv.id FROM task_versions tv JOIN task_definitions td ON td.id = tv.task_definition_id
      WHERE td.organization_id = 1 AND td.key = 'ORDER_CANCELLATION' AND tv.status = 'PUBLISHED'
      ORDER BY tv.version DESC LIMIT 1
    `).get();
    const policy = db.prepare(`
      SELECT pv.id, pv.version FROM policy_versions pv JOIN policy_documents pd ON pd.id = pv.policy_document_id
      WHERE pd.organization_id = 1 AND pd.document_type = 'CANCELLATION'
        AND pv.status = 'APPROVED' AND datetime(pv.effective_from) <= CURRENT_TIMESTAMP
      ORDER BY pv.effective_from DESC, pv.version DESC LIMIT 1
    `).get();
    const run = db.prepare(`
      INSERT INTO task_runs
        (organization_id, task_version_id, conversation_id, ai_analysis_run_id, status, idempotency_key, input_json)
      VALUES (1, ?, ?, ?, 'WAITING_APPROVAL', ?, ?)
    `).run(taskVersion.id, conversationId, analysisRunId, idempotencyKey, JSON.stringify({ orderId, reason, analysisRunId }));
    const taskRunId = Number(run.lastInsertRowid);
    const claim = db.prepare(`
      INSERT INTO cancellation_claims
        (organization_id, order_id, conversation_id, task_run_id, policy_version_id, reason_code, reason_text, status)
      VALUES (1, ?, ?, ?, ?, 'CUSTOMER_REQUEST', ?, 'REQUESTED')
    `).run(orderId, conversationId, taskRunId, policy.id, reason);
    const claimId = Number(claim.lastInsertRowid);
    db.prepare(`
      INSERT INTO cancellation_items (cancellation_claim_id, order_item_id, quantity, refund_amount)
      SELECT ?, id, quantity, quantity * unit_price FROM order_items WHERE order_id = ?
    `).run(claimId, orderId);
    const approval = db.prepare(`
      INSERT INTO approvals (organization_id, cancellation_claim_id, requested_by_user_id, status, reason)
      VALUES (1, ?, ?, 'PENDING', ?)
    `).run(claimId, CURRENT_USER_ID, `출고 전 주문 취소 · 정책 v${policy.version}`);
    db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, body, is_internal)
      VALUES (?, 'SYSTEM', ?, 1)
    `).run(conversationId, `주문 취소 승인 요청이 생성되었습니다. · 정책 v${policy.version}`);
    if (context.conversationStatus !== 'IN_PROGRESS') {
      recordConversationStatusChange(db, conversationId, 'IN_PROGRESS', {
        actorType: 'USER', actorId: CURRENT_USER_ID, reason: '주문 취소 업무 시작'
      });
    } else {
      db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(conversationId);
    }
    addAudit(db, {
      organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
      entityType: 'CANCELLATION_CLAIM', entityId: claimId, action: 'CANCELLATION_REQUESTED',
      after: { status: 'REQUESTED', orderId, approvalId: Number(approval.lastInsertRowid) },
      metadata: { conversationId, policyVersion: policy.version, idempotencyKey, analysisRunId }
    });
    addOutbox(db, {
      organizationId: 1, aggregateType: 'CANCELLATION_CLAIM', aggregateId: claimId,
      eventType: 'approval.requested', payload: { claimId, conversationId, orderId, analysisRunId }
    });
    db.exec('COMMIT');
    return { status: 201, body: { reused: false, conversation: getConversation(db, conversationId) } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: error.status || 500, body: { error: error.message || '취소 요청을 만들지 못했습니다.' } };
  }
}

function getTaskExecutionContext(db, { approvalId = null, taskRunId = null }) {
  const where = approvalId != null ? 'a.id = ?' : 'tr.id = ?';
  return db.prepare(`
    SELECT a.id AS approvalId, a.status AS approvalStatus,
           cc.id AS claimId, cc.order_id AS orderId, cc.conversation_id AS conversationId,
           cc.reason_text AS reason, cc.status AS claimStatus,
           tr.id AS taskRunId, tr.status AS taskStatus, tr.idempotency_key AS taskIdempotencyKey,
           o.status AS orderStatus
    FROM approvals a
    JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
    JOIN task_runs tr ON tr.id = cc.task_run_id
    JOIN orders o ON o.id = cc.order_id
    WHERE ${where} AND a.organization_id = 1
  `).get(approvalId != null ? approvalId : taskRunId);
}

function completeCancellation(db, context, toolResult) {
  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare("UPDATE cancellation_claims SET status = 'COMPLETED', completed_at = CURRENT_TIMESTAMP WHERE id = ?").run(context.claimId);
    db.prepare("UPDATE orders SET status = 'CANCELED', updated_at = CURRENT_TIMESTAMP WHERE id = ?").run(context.orderId);
    db.prepare("UPDATE order_items SET status = 'CANCELED' WHERE order_id = ?").run(context.orderId);
    db.prepare("UPDATE payments SET status = 'REFUND_PENDING', updated_at = CURRENT_TIMESTAMP WHERE order_id = ?").run(context.orderId);
    db.prepare("UPDATE fulfillments SET status = 'CANCELED', updated_at = CURRENT_TIMESTAMP WHERE order_id = ?").run(context.orderId);
    db.prepare("UPDATE task_runs SET status = 'SUCCEEDED', output_json = ?, finished_at = CURRENT_TIMESTAMP WHERE id = ?")
      .run(JSON.stringify(toolResult), context.taskRunId);
    db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, body, is_internal)
      VALUES (?, 'SYSTEM', '주문 취소가 완료되었습니다. 결제 환불 처리를 시작합니다.', 0)
    `).run(context.conversationId);
    db.prepare("UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").run(context.conversationId);
    addAudit(db, {
      organizationId: 1, actorType: 'SYSTEM', actorId: 'commerce-tool-runner',
      entityType: 'CANCELLATION_CLAIM', entityId: context.claimId, action: 'CANCELLATION_COMPLETED',
      before: { status: 'PROCESSING' }, after: { status: 'COMPLETED' },
      metadata: { conversationId: context.conversationId, orderId: context.orderId, providerOperationId: toolResult.providerOperationId }
    });
    addOutbox(db, {
      organizationId: 1, aggregateType: 'CANCELLATION_CLAIM', aggregateId: context.claimId,
      eventType: 'task.completed', payload: { claimId: context.claimId, orderId: context.orderId, result: 'COMPLETED' }
    });
    db.exec('COMMIT');
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}

function failCancellation(db, context, error) {
  db.exec('BEGIN IMMEDIATE');
  try {
    const output = { code: error.code || 'TOOL_ERROR', message: error.message };
    db.prepare("UPDATE cancellation_claims SET status = 'FAILED', completed_at = CURRENT_TIMESTAMP WHERE id = ?").run(context.claimId);
    db.prepare("UPDATE task_runs SET status = 'FAILED', output_json = ?, finished_at = CURRENT_TIMESTAMP WHERE id = ?")
      .run(JSON.stringify(output), context.taskRunId);
    db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, body, is_internal)
      VALUES (?, 'SYSTEM', '주문 취소 자동 처리에 실패했습니다. 상담원이 외부 시스템 상태를 확인합니다.', 1)
    `).run(context.conversationId);
    recordConversationStatusChange(db, context.conversationId, 'IN_PROGRESS', {
      actorType: 'SYSTEM', actorId: 'commerce-tool-runner', reason: '자동 처리 실패로 상담원 확인 필요'
    });
    addAudit(db, {
      organizationId: 1, actorType: 'SYSTEM', actorId: 'commerce-tool-runner',
      entityType: 'CANCELLATION_CLAIM', entityId: context.claimId, action: 'CANCELLATION_TOOL_FAILED',
      before: { status: 'PROCESSING' }, after: { status: 'FAILED', ...output },
      metadata: { conversationId: context.conversationId, orderId: context.orderId }
    });
    addOutbox(db, {
      organizationId: 1, aggregateType: 'CANCELLATION_CLAIM', aggregateId: context.claimId,
      eventType: 'tool.failed', payload: { claimId: context.claimId, orderId: context.orderId, ...output }
    });
    db.exec('COMMIT');
  } catch (transactionError) {
    db.exec('ROLLBACK');
    throw transactionError;
  }
}

async function executeCancellationTask(db, toolRunner, context) {
  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare("UPDATE cancellation_claims SET status = 'PROCESSING', completed_at = NULL WHERE id = ?").run(context.claimId);
    db.prepare("UPDATE task_runs SET status = 'EXECUTING', output_json = NULL, finished_at = NULL WHERE id = ?").run(context.taskRunId);
    db.exec('COMMIT');
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }

  const executionContext = {
    organizationId: 1,
    taskRunId: context.taskRunId,
    orderId: context.orderId,
    operationKey: `commerce:${context.taskIdempotencyKey}`,
    reason: context.reason
  };
  try {
    const toolResult = await toolRunner.executeCancellation(executionContext);
    completeCancellation(db, context, toolResult);
    return { succeeded: true };
  } catch (error) {
    failCancellation(db, context, error);
    return { succeeded: false, error: { code: error.code || 'TOOL_ERROR', message: error.message } };
  }
}

async function decideApproval(db, toolRunner, approvalId, input) {
  const decision = String(input.decision || '').toUpperCase();
  const reason = String(input.reason || '').trim() || null;
  if (!['APPROVED', 'REJECTED'].includes(decision)) return { status: 400, body: { error: '승인 또는 거절 결정을 선택해 주세요.' } };
  if (getCurrentMembership(db)?.role !== 'MANAGER') {
    return { status: 403, body: { error: '운영 관리자만 승인 또는 거절할 수 있습니다.' } };
  }

  db.exec('BEGIN IMMEDIATE');
  try {
    const approval = getTaskExecutionContext(db, { approvalId });
    if (!approval) throw Object.assign(new Error('승인 요청을 찾을 수 없습니다.'), { status: 404 });
    if (approval.approvalStatus !== 'PENDING') throw Object.assign(new Error('이미 처리된 승인 요청입니다.'), { status: 409 });

    db.prepare(`
      UPDATE approvals SET status = ?, decided_by_user_id = ?, reason = COALESCE(?, reason), decided_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(decision, CURRENT_USER_ID, reason, approvalId);

    if (decision === 'APPROVED') {
      if (!['PAYMENT_COMPLETED', 'PREPARING'].includes(approval.orderStatus)) {
        throw Object.assign(new Error('승인 중 주문 상태가 변경되어 취소할 수 없습니다.'), { status: 409 });
      }
      db.prepare("UPDATE cancellation_claims SET status = 'ACCEPTED' WHERE id = ?").run(approval.claimId);
      db.prepare("UPDATE task_runs SET status = 'READY' WHERE id = ?").run(approval.taskRunId);
    } else {
      db.prepare("UPDATE cancellation_claims SET status = 'REJECTED', completed_at = CURRENT_TIMESTAMP WHERE id = ?").run(approval.claimId);
      db.prepare("UPDATE task_runs SET status = 'CANCELED', output_json = ?, finished_at = CURRENT_TIMESTAMP WHERE id = ?")
        .run(JSON.stringify({ cancellationStatus: 'REJECTED', reason }), approval.taskRunId);
      db.prepare(`
        INSERT INTO messages (conversation_id, sender_type, body, is_internal)
        VALUES (?, 'SYSTEM', ?, 0)
      `).run(approval.conversationId, reason ? `주문 취소가 보류되었습니다. 사유: ${reason}` : '주문 취소가 보류되었습니다. 상담원이 이어서 안내합니다.');
      addOutbox(db, {
        organizationId: 1, aggregateType: 'CANCELLATION_CLAIM', aggregateId: approval.claimId,
        eventType: 'approval.rejected', payload: { claimId: approval.claimId, orderId: approval.orderId, reason }
      });
    }
    db.prepare("UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").run(approval.conversationId);
    addAudit(db, {
      organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
      entityType: 'APPROVAL', entityId: approvalId, action: decision === 'APPROVED' ? 'APPROVAL_APPROVED' : 'APPROVAL_REJECTED',
      before: { status: 'PENDING' }, after: { status: decision, reason },
      metadata: { conversationId: approval.conversationId, claimId: approval.claimId, orderId: approval.orderId }
    });
    db.exec('COMMIT');
    if (decision === 'APPROVED') await executeCancellationTask(db, toolRunner, approval);
    return { status: 200, body: { conversation: getConversation(db, approval.conversationId) } };
  } catch (error) {
    try { db.exec('ROLLBACK'); } catch {}
    return { status: error.status || 500, body: { error: error.message || '승인 결정을 처리하지 못했습니다.' } };
  }
}

async function reconcileTaskRun(db, toolRunner, taskRunId) {
  const context = getTaskExecutionContext(db, { taskRunId });
  if (!context) return { status: 404, body: { error: '태스크 실행을 찾을 수 없습니다.' } };
  if (context.approvalStatus !== 'APPROVED') return { status: 409, body: { error: '승인된 태스크만 다시 확인할 수 있습니다.' } };
  if (context.taskStatus === 'SUCCEEDED') return { status: 200, body: { reused: true, conversation: getConversation(db, context.conversationId) } };
  if (!['FAILED', 'EXECUTING'].includes(context.taskStatus)) {
    return { status: 409, body: { error: '현재 상태에서는 실행을 다시 확인할 수 없습니다.' } };
  }
  const result = await executeCancellationTask(db, toolRunner, context);
  return { status: 200, body: { reused: false, result, conversation: getConversation(db, context.conversationId) } };
}

// FR-112 고객용 Local Test Surface.
// 고객 식별은 요청의 customerId를 그대로 신뢰하는 로컬 데모 경계이며 인증이 아니다.
// 실제 인증·세션은 공개 배포 Gate에서 처리한다.
const CUSTOMER_STATUS_LABEL = {
  IN_PROGRESS: '처리 중',
  SNOOZED: '고객 확인 대기',
  RESOLVED: '답변 완료, 해결 여부 확인 대기',
  CLOSED: '종료'
};

function resolveCustomer(db, rawCustomerId) {
  const customerId = Number(rawCustomerId);
  if (!Number.isInteger(customerId)) return { error: { status: 400, body: { error: '고객을 선택해 주세요.' } } };
  const customer = db.prepare(`
    SELECT id, name, email, tier FROM customers WHERE id = ? AND organization_id = 1
  `).get(customerId);
  if (!customer) return { error: { status: 404, body: { error: '고객을 찾을 수 없습니다.' } } };
  return { customer };
}

// 고객이 사실로 안내받아도 되는 처리 단계만 계산한다.
// 내부 이관 사유 코드와 AI 확신도는 고객에게 노출하지 않는다.
function describeCustomerProgress(db, conversation) {
  if (conversation.status === 'CLOSED') {
    return { stage: 'CLOSED', label: '상담이 종료되었습니다.', handledBy: 'NONE' };
  }
  if (conversation.status === 'RESOLVED') {
    return { stage: 'AWAITING_CONFIRMATION', label: '답변이 도착했습니다. 해결 여부를 알려주세요.', handledBy: 'CUSTOMER' };
  }
  const pendingApproval = db.prepare(`
    SELECT COUNT(*) AS count FROM approvals a
    JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
    WHERE cc.conversation_id = ? AND a.status = 'PENDING'
  `).get(conversation.id).count;
  if (pendingApproval > 0) {
    return { stage: 'WAITING_APPROVAL', label: '담당자 승인을 기다리고 있습니다.', handledBy: 'AGENT' };
  }
  const workflow = db.prepare(`
    SELECT status FROM ax_workflow_runs
    WHERE conversation_id = ? ORDER BY started_at DESC, id DESC LIMIT 1
  `).get(conversation.id);
  if (workflow?.status === 'RUNNING') {
    return { stage: 'AI_PROCESSING', label: 'AI가 문의를 처리하고 있습니다.', handledBy: 'AI' };
  }
  if (workflow?.status === 'ESCALATED' || workflow?.status === 'FAILED') {
    return { stage: 'AGENT_REVIEW', label: '상담원이 직접 확인하고 있습니다.', handledBy: 'AGENT' };
  }
  if (conversation.status === 'SNOOZED') {
    return { stage: 'WAITING_CUSTOMER', label: '추가 정보를 기다리고 있습니다.', handledBy: 'CUSTOMER' };
  }
  // 워크플로 실행 기록이 없으면 AI 작업이 시작되지 않은 상태다.
  // 고객에게는 확정된 사실만 안내하므로 AI가 처리 중이라고 말하지 않는다.
  // FR-113으로 접수 시점 워크플로 실행이 연결되면 위 RUNNING 분기가 실제로 동작한다.
  return { stage: 'IN_PROGRESS', label: '접수되어 담당자가 확인할 예정입니다.', handledBy: 'AGENT' };
}

function listCustomerConversations(db, customerId) {
  return db.prepare(`
    SELECT c.id, c.subject, c.status, c.resolution_outcome AS resolutionOutcome,
           c.related_conversation_id AS relatedConversationId,
           c.opened_at AS openedAt, c.updated_at AS updatedAt,
           (c.assigned_user_id IS NOT NULL) AS agentConnected,
           (SELECT MAX(created_at) FROM messages
             WHERE conversation_id = c.id AND is_internal = 0) AS lastPublicMessageAt
    FROM conversations c
    WHERE c.customer_id = ? AND c.organization_id = 1
    ORDER BY c.updated_at DESC, c.id DESC
  `).all(customerId).map((conversation) => ({
    ...conversation,
    statusLabel: CUSTOMER_STATUS_LABEL[conversation.status] || conversation.status,
    awaitingResolutionConfirmation: conversation.status === 'RESOLVED' ? 1 : 0
  }));
}

// customerId 없이 호출하면 선택 가능한 테스트 고객 목록만 돌려준다.
function getCustomerBootstrap(db, rawCustomerId) {
  const customers = db.prepare(`
    SELECT id, name, email, tier FROM customers WHERE organization_id = 1 ORDER BY id
  `).all();
  const demoBoundary = 'customerId 파라미터는 로컬 테스트용이며 인증이 아닙니다.';
  if (rawCustomerId == null || String(rawCustomerId).trim() === '') {
    return { status: 200, body: { customers, customer: null, conversations: [], demoBoundary } };
  }
  const { customer, error } = resolveCustomer(db, rawCustomerId);
  if (error) return error;
  return {
    status: 200,
    body: {
      customers,
      customer,
      conversations: listCustomerConversations(db, customer.id),
      demoBoundary
    }
  };
}

function getCustomerConversation(db, conversationId, rawCustomerId) {
  const { customer, error } = resolveCustomer(db, rawCustomerId);
  if (error) return error;
  const conversation = db.prepare(`
    SELECT c.id, c.subject, c.status, c.channel,
           c.resolution_outcome AS resolutionOutcome,
           c.related_conversation_id AS relatedConversationId,
           c.opened_at AS openedAt, c.resolved_at AS resolvedAt, c.closed_at AS closedAt,
           c.updated_at AS updatedAt, c.auto_reply_blocked AS autoReplyBlocked,
           (c.assigned_user_id IS NOT NULL) AS agentConnected
    FROM conversations c
    WHERE c.id = ? AND c.customer_id = ? AND c.organization_id = 1
  `).get(conversationId, customer.id);
  if (!conversation) return { status: 404, body: { error: '문의를 찾을 수 없습니다.' } };

  // 내부 메모와 SYSTEM 로그는 고객에게 노출하지 않는다.
  const messages = db.prepare(`
    SELECT m.id, m.sender_type AS senderType, m.generated_by AS generatedBy,
           CASE WHEN m.deleted_at IS NULL THEN m.body ELSE '' END AS body,
           m.deleted_at AS deletedAt, m.created_at AS createdAt, m.edited_at AS editedAt
    FROM messages m
    WHERE m.conversation_id = ? AND m.is_internal = 0 AND m.sender_type IN ('CUSTOMER', 'AGENT')
    ORDER BY m.created_at, m.id
  `).all(conversationId).map((message) => ({
    ...message,
    isDeleted: message.deletedAt ? 1 : 0,
    body: message.deletedAt ? '삭제된 메시지입니다.' : message.body
  }));

  return {
    status: 200,
    body: {
      customer,
      conversation: {
        ...conversation,
        statusLabel: CUSTOMER_STATUS_LABEL[conversation.status] || conversation.status,
        awaitingResolutionConfirmation: conversation.status === 'RESOLVED' ? 1 : 0,
        canConfirmResolution: conversation.status === 'RESOLVED' ? 1 : 0
      },
      progress: describeCustomerProgress(db, conversation),
      messages
    }
  };
}

// FR-120 고객 해결 확인 처리.
// 해결됨은 CONFIRMED_RESOLVED로 종결하고, 해결되지 않음은 Case를 재개하며
// 같은 Case의 자동 답변을 영구 차단한다(REQUIREMENTS R1-7, AC-E2E-11).
function submitCustomerResolution(db, conversationId, input) {
  const { customer, error } = resolveCustomer(db, input.customerId);
  if (error) return error;
  if (typeof input.resolved !== 'boolean') {
    return { status: 400, body: { error: '해결됨 또는 해결되지 않음을 선택해 주세요.' } };
  }
  const reason = String(input.reason || '').trim();
  const conversation = db.prepare(`
    SELECT id, status FROM conversations
    WHERE id = ? AND customer_id = ? AND organization_id = 1
  `).get(conversationId, customer.id);
  if (!conversation) return { status: 404, body: { error: '문의를 찾을 수 없습니다.' } };
  if (conversation.status !== 'RESOLVED') {
    return { status: 409, body: { error: '답변이 도착한 문의에서만 해결 여부를 선택할 수 있습니다.' } };
  }
  if (!input.resolved && !reason) {
    return { status: 400, body: { error: '해결되지 않은 이유를 입력해 주세요.' } };
  }

  db.exec('BEGIN IMMEDIATE');
  try {
    if (input.resolved) {
      recordConversationStatusChange(db, conversationId, 'CLOSED', {
        actorType: 'SYSTEM',
        actorId: `customer:${customer.id}`,
        reason: '고객 해결 확인',
        resolutionOutcome: 'CONFIRMED_RESOLVED'
      });
      db.prepare(`INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'SYSTEM', ?, 1)`)
        .run(conversationId, '고객이 해결됨을 확인해 상담을 종료했습니다. 결과: CONFIRMED_RESOLVED.');
      addAudit(db, {
        organizationId: 1,
        actorType: 'SYSTEM',
        actorId: `customer:${customer.id}`,
        entityType: 'CONVERSATION',
        entityId: conversationId,
        action: 'CASE_RESOLUTION_CONFIRMED',
        after: { status: 'CLOSED', resolutionOutcome: 'CONFIRMED_RESOLVED' },
        metadata: { conversationId, customerId: customer.id }
      });
      // case.closed 생명주기 이벤트는 recordConversationStatusChange 가 이미 발행한다.
    } else {
      recordConversationStatusChange(db, conversationId, 'IN_PROGRESS', {
        actorType: 'SYSTEM',
        actorId: `customer:${customer.id}`,
        reason: `고객 미해결 회신: ${reason}`
      });
      db.prepare('UPDATE conversations SET auto_reply_blocked = 1, updated_at = CURRENT_TIMESTAMP WHERE id = ?')
        .run(conversationId);
      db.prepare(`INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'CUSTOMER', ?, 0)`)
        .run(conversationId, reason);
      db.prepare(`INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'SYSTEM', ?, 1)`)
        .run(conversationId, '고객이 해결되지 않음을 선택했습니다. 사유 코드: CUSTOMER_REJECTED_RESOLUTION. 자동 답변을 재생성하지 않고 상담원 응답이 필요합니다.');
      addAudit(db, {
        organizationId: 1,
        actorType: 'SYSTEM',
        actorId: `customer:${customer.id}`,
        entityType: 'CONVERSATION',
        entityId: conversationId,
        action: 'CONVERSATION_ESCALATED',
        after: { status: 'IN_PROGRESS', autoReplyBlocked: 1 },
        metadata: { conversationId, customerId: customer.id, reason: 'CUSTOMER_REJECTED_RESOLUTION' }
      });
      // case.reopened 는 recordConversationStatusChange 가 이미 발행한다.
      // 이관 사유를 담은 escalation 이벤트만 추가로 남긴다.
      addOutbox(db, {
        organizationId: 1,
        aggregateType: 'CONVERSATION',
        aggregateId: conversationId,
        eventType: 'conversation.escalated',
        payload: { conversationId, reason: 'CUSTOMER_REJECTED_RESOLUTION', queue: 'HUMAN_RESPONSE_NEEDED' }
      });
    }
    db.exec('COMMIT');
    return getCustomerConversation(db, conversationId, customer.id);
  } catch (caught) {
    db.exec('ROLLBACK');
    return { status: caught.status || 500, body: { error: caught.message || '해결 여부를 반영하지 못했습니다.' } };
  }
}

// FR-114 저위험 AI 자동 답변.
// R1-1~R1-7을 모두 만족할 때만 AI가 고객에게 직접 답변한다.
// 미달이면 자동 전송하지 않고 사유 코드와 함께 사람에게 넘긴다.
function sendCustomerAutoReply(db, conversationId, { analysis, gate }) {
  const body = String(analysis?.draftResponse || '').trim();
  if (!body) return { status: 422, body: { error: '전송할 자동 답변 본문이 없습니다.' } };

  db.exec('BEGIN IMMEDIATE');
  try {
    const inserted = db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, sender_user_id, body, is_internal, generated_by, ai_analysis_run_id)
      VALUES (?, 'AGENT', NULL, ?, 0, 'AI', ?)
    `).run(conversationId, body, analysis.runId);
    const messageId = Number(inserted.lastInsertRowid);

    db.prepare(`
      UPDATE conversations
      SET auto_reply_count = auto_reply_count + 1, updated_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(conversationId);

    // 최종 답변을 보냈으므로 고객 확인 대기 상태로 넘긴다.
    recordConversationStatusChange(db, conversationId, 'RESOLVED', {
      actorType: 'AI',
      actorId: 'auto-reply',
      reason: `AI 자동 답변 전송 (분석 실행 ${analysis.runId})`
    });

    const evidenceRefs = (gate?.evidence || []).map((item) => item.sourceRef);
    addAudit(db, {
      organizationId: 1,
      actorType: 'AI',
      actorId: 'auto-reply',
      entityType: 'CONVERSATION',
      entityId: conversationId,
      action: 'AUTO_REPLY_SENT',
      after: { messageId, status: 'RESOLVED' },
      metadata: {
        conversationId,
        messageId,
        analysisRunId: analysis.runId,
        intent: analysis.intent,
        confidence: analysis.confidence,
        policySourceRefs: evidenceRefs,
        route: 'R1'
      }
    });
    addOutbox(db, {
      organizationId: 1,
      aggregateType: 'CONVERSATION',
      aggregateId: conversationId,
      eventType: 'conversation.auto_replied',
      payload: { conversationId, messageId, analysisRunId: analysis.runId, policySourceRefs: evidenceRefs }
    });
    db.exec('COMMIT');
    return { status: 201, body: { messageId, analysisRunId: analysis.runId, policySourceRefs: evidenceRefs } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: error.status || 500, body: { error: error.message || '자동 답변을 전송하지 못했습니다.' } };
  }
}

// 자동 답변 조건 미달을 사유 코드와 함께 사람 응답 필요로 넘긴다.
function escalateForAutoReplyGate(db, conversationId, gate) {
  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare(`
      INSERT INTO messages (conversation_id, sender_type, body, is_internal) VALUES (?, 'SYSTEM', ?, 1)
    `).run(conversationId,
      `AI 자동 답변 조건 미달로 상담원 확인이 필요합니다. 사유 코드: ${gate.reasonCode}. 미달 조건: ${gate.failedCondition} — ${gate.detail}`);
    addAudit(db, {
      organizationId: 1,
      actorType: 'SYSTEM',
      actorId: 'auto-reply-gate',
      entityType: 'CONVERSATION',
      entityId: conversationId,
      action: 'CONVERSATION_ESCALATED',
      metadata: {
        conversationId,
        reason: gate.reasonCode,
        failedCondition: gate.failedCondition,
        detail: gate.detail,
        route: 'R2'
      }
    });
    addOutbox(db, {
      organizationId: 1,
      aggregateType: 'CONVERSATION',
      aggregateId: conversationId,
      eventType: 'conversation.escalated',
      payload: {
        conversationId,
        reason: gate.reasonCode,
        failedCondition: gate.failedCondition,
        queue: 'HUMAN_RESPONSE_NEEDED'
      }
    });
    db.exec('COMMIT');
    return { status: 200, body: { escalated: true, reason: gate.reasonCode } };
  } catch (error) {
    db.exec('ROLLBACK');
    return { status: 500, body: { error: error.message || '이관 처리에 실패했습니다.' } };
  }
}

// FR-113 고객 접수와 AI 워크플로 연결.
// 워크플로 실행을 await 하지 않는다. 접수 응답을 막지 않아야 고객 화면이
// `AI 처리 중` 단계를 실제로 관측할 수 있다. 실패는 삼키지 않고
// ax_workflow_runs와 Audit에 남긴다.
function recordWorkflowStartFailure(db, conversationId, error) {
  const message = error?.message || 'AI 워크플로를 시작하지 못했습니다.';
  const running = db.prepare(`
    SELECT id FROM ax_workflow_runs
    WHERE organization_id = 1 AND conversation_id = ? AND finished_at IS NULL
    ORDER BY id DESC LIMIT 1
  `).get(conversationId);
  if (running) {
    db.prepare(`
      UPDATE ax_workflow_runs SET
        status = 'FAILED', current_step = 'WORKFLOW_START_FAILED',
        error_code = 'WORKFLOW_START_FAILED', error_message = ?,
        finished_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
      WHERE id = ?
    `).run(message, running.id);
  }
  addAudit(db, {
    organizationId: 1,
    actorType: 'SYSTEM',
    actorId: 'workflow-intake',
    entityType: 'CONVERSATION',
    entityId: conversationId,
    action: 'AX_WORKFLOW_START_FAILED',
    metadata: { conversationId, reason: 'PROVIDER_FAILURE', message }
  });
  addOutbox(db, {
    organizationId: 1,
    aggregateType: 'CONVERSATION',
    aggregateId: conversationId,
    eventType: 'conversation.escalated',
    payload: { conversationId, reason: 'PROVIDER_FAILURE', queue: 'HUMAN_RESPONSE_NEEDED' }
  });
}

function startIntakeWorkflow(db, supportWorkflow, conversationId) {
  try {
    // start()는 첫 await 전에 RUNNING 행을 동기적으로 넣으므로
    // 이 함수가 돌아온 직후 고객 화면이 실행 중 상태를 볼 수 있다.
    Promise.resolve(supportWorkflow.start(conversationId))
      .catch((error) => recordWorkflowStartFailure(db, conversationId, error));
  } catch (error) {
    recordWorkflowStartFailure(db, conversationId, error);
  }
}

function serveStatic(req, res, pathname) {
  const requested = pathname === '/' ? '/index.html' : pathname;
  const safePath = normalize(requested).replace(/^(\.\.(\/|\\|$))+/, '');
  const filePath = join(publicRoot, safePath);
  if (!filePath.startsWith(publicRoot) || !existsSync(filePath)) return false;
  const types = { '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.svg': 'image/svg+xml' };
  res.writeHead(200, { 'Content-Type': types[extname(filePath)] || 'application/octet-stream', 'Cache-Control': 'no-store' });
  res.end(readFileSync(filePath));
  return true;
}

export function createServer({
  db = createDatabase(),
  commerceAdapter = null,
  analysisProvider = null,
  workflowCheckpointer = null
} = {}) {
  const adapter = commerceAdapter || new LocalCommerceAdapter({ db });
  const toolRunner = new CommerceToolRunner({ db, adapter });
  const supportAnalysisProvider = analysisProvider || new LocalSupportAnalysisProvider();
  const supportWorkflow = createSupportWorkflowOrchestrator({
    db,
    provider: supportAnalysisProvider,
    requestCancellation: (database, conversationId, input) => requestCancellation(database, conversationId, input),
    decideApproval: (database, approvalId, input) => decideApproval(database, toolRunner, approvalId, input),
    evaluateAutoReply: (database, conversationId, analysis) => evaluateAutoReplyGate(database, { conversationId, analysis }),
    sendAutoReply: (database, conversationId, payload) => sendCustomerAutoReply(database, conversationId, payload),
    escalateAutoReply: (database, conversationId, gate) => escalateForAutoReplyGate(database, conversationId, gate),
    ...(workflowCheckpointer ? { checkpointer: workflowCheckpointer } : {})
  });
  return createHttpServer(async (req, res) => {
    const url = new URL(req.url, 'http://localhost');
    try {
      if (req.method === 'GET' && url.pathname === '/api/health') return json(res, 200, { status: 'ok' });
      if (req.method === 'GET' && url.pathname === '/api/bootstrap') return json(res, 200, getDashboard(db));
      if (req.method === 'GET' && url.pathname === '/api/kpis') return json(res, 200, getOperationalKpis(db));
      if (req.method === 'GET' && url.pathname === '/api/policies/search') {
        const query = String(url.searchParams.get('q') || '').trim();
        if (query.length < 2) return json(res, 400, { error: '검색어를 두 글자 이상 입력해 주세요.' });
        const results = searchPolicies(db, {
          organizationId: 1,
          query,
          limit: url.searchParams.get('limit')
        });
        return json(res, 200, {
          query,
          grounded: results.length > 0,
          results
        });
      }

      // FR-112 고객용 Local Test Surface: 조회·해결 확인 전용 경로.
      if (req.method === 'GET' && url.pathname === '/api/customer/bootstrap') {
        const result = getCustomerBootstrap(db, url.searchParams.get('customerId'));
        return json(res, result.status, result.body);
      }

      const customerConversationMatch = url.pathname.match(/^\/api\/customer\/conversations\/(\d+)$/);
      if (req.method === 'GET' && customerConversationMatch) {
        const result = getCustomerConversation(db, Number(customerConversationMatch[1]), url.searchParams.get('customerId'));
        return json(res, result.status, result.body);
      }

      const customerResolutionMatch = url.pathname.match(/^\/api\/customer\/conversations\/(\d+)\/resolution$/);
      if (req.method === 'POST' && customerResolutionMatch) {
        const result = submitCustomerResolution(db, Number(customerResolutionMatch[1]), await readJson(req));
        return json(res, result.status, result.body);
      }

      if (req.method === 'POST' && url.pathname === '/api/conversations') {
        const result = createConversationFromIntake(db, await readJson(req));
        if (result.status === 201) startIntakeWorkflow(db, supportWorkflow, result.body.conversationId);
        return json(res, result.status, result.body);
      }

      const followUpMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/follow-up$/);
      if (req.method === 'POST' && followUpMatch) {
        const result = createConversationFromIntake(db, await readJson(req), Number(followUpMatch[1]));
        if (result.status === 201) startIntakeWorkflow(db, supportWorkflow, result.body.conversationId);
        return json(res, result.status, result.body);
      }

      const conversationMatch = url.pathname.match(/^\/api\/conversations\/(\d+)$/);
      if (req.method === 'GET' && conversationMatch) {
        const conversationId = Number(conversationMatch[1]);
        const exists = db.prepare('SELECT id FROM conversations WHERE id = ? AND organization_id = 1').get(conversationId);
        if (!exists) return json(res, 404, { error: '상담을 찾을 수 없습니다.' });
        markConversationRead(db, conversationId);
        const result = getConversation(db, conversationId);
        return result ? json(res, 200, result) : json(res, 404, { error: '상담을 찾을 수 없습니다.' });
      }
      if (req.method === 'PATCH' && conversationMatch) {
        const result = changeConversationStatus(db, Number(conversationMatch[1]), await readJson(req));
        return json(res, result.status, result.body);
      }
      const assigneeMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/assignee$/);
      if (req.method === 'PATCH' && assigneeMatch) {
        const result = assignConversation(db, Number(assigneeMatch[1]), await readJson(req));
        return json(res, result.status, result.body);
      }
      const messageMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/messages$/);
      if (req.method === 'POST' && messageMatch) {
        const input = await readJson(req);
        const body = String(input.body || '').trim();
        if (!body) return json(res, 400, { error: '메시지를 입력해 주세요.' });
        const conversationId = Number(messageMatch[1]);
        const isInternal = input.isInternal === true;
        const conversation = db.prepare('SELECT id, status FROM conversations WHERE id = ? AND organization_id = 1').get(conversationId);
        if (!conversation) return json(res, 404, { error: '상담을 찾을 수 없습니다.' });
        if (conversation.status === 'CLOSED') return json(res, 409, { error: '종료된 상담에는 메시지를 추가할 수 없습니다. 관련 새 상담을 생성해 주세요.' });
        db.exec('BEGIN IMMEDIATE');
        try {
          const inserted = db.prepare(`
            INSERT INTO messages (conversation_id, sender_type, sender_user_id, body, is_internal)
            VALUES (?, 'AGENT', ?, ?, ?)
          `).run(conversationId, CURRENT_USER_ID, body, isInternal ? 1 : 0);
          if (['SNOOZED', 'RESOLVED'].includes(conversation.status)) {
            recordConversationStatusChange(db, conversationId, 'IN_PROGRESS', {
              actorType: 'USER', actorId: CURRENT_USER_ID, reason: '상담원 메시지 전송'
            });
          } else {
            db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(conversationId);
          }
          markConversationRead(db, conversationId);
          addAudit(db, {
            organizationId: 1, actorType: 'USER', actorId: CURRENT_USER_ID,
            entityType: 'MESSAGE', entityId: Number(inserted.lastInsertRowid),
            action: isInternal ? 'INTERNAL_NOTE_ADDED' : 'MESSAGE_SENT',
            metadata: { conversationId }
          });
          db.exec('COMMIT');
          return json(res, 201, getConversation(db, conversationId));
        } catch (error) {
          db.exec('ROLLBACK');
          throw error;
        }
      }
      const editMessageMatch = url.pathname.match(/^\/api\/messages\/(\d+)$/);
      if (req.method === 'PATCH' && editMessageMatch) {
        const result = editMessage(db, Number(editMessageMatch[1]), await readJson(req));
        return json(res, result.status, result.body);
      }
      if (req.method === 'DELETE' && editMessageMatch) {
        const result = deleteMessage(db, Number(editMessageMatch[1]));
        return json(res, result.status, result.body);
      }
      const analysisMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/ai-analysis$/);
      if (req.method === 'POST' && analysisMatch) {
        const result = await analyzeSupportConversation(db, supportAnalysisProvider, Number(analysisMatch[1]));
        return json(res, result.status, result.body);
      }
      const workflowStartMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/ax-workflow$/);
      if (req.method === 'POST' && workflowStartMatch) {
        const conversationId = Number(workflowStartMatch[1]);
        const exists = db.prepare('SELECT id FROM conversations WHERE id = ? AND organization_id = 1').get(conversationId);
        if (!exists) return json(res, 404, { error: '상담을 찾을 수 없습니다.' });
        const result = await supportWorkflow.start(conversationId);
        const status = result.workflow.status === 'WAITING_APPROVAL' ? 202 : result.workflow.status === 'FAILED' ? 422 : 200;
        return json(res, status, result);
      }
      const workflowGetMatch = url.pathname.match(/^\/api\/ax-workflows\/(\d+)$/);
      if (req.method === 'GET' && workflowGetMatch) {
        const result = supportWorkflow.getById(Number(workflowGetMatch[1]));
        return result.workflow ? json(res, 200, result) : json(res, 404, { error: 'AX 워크플로 실행을 찾을 수 없습니다.' });
      }
      const cancelMatch = url.pathname.match(/^\/api\/conversations\/(\d+)\/cancellation-requests$/);
      if (req.method === 'POST' && cancelMatch) {
        const result = requestCancellation(db, Number(cancelMatch[1]), await readJson(req));
        return json(res, result.status, result.body);
      }
      const approvalMatch = url.pathname.match(/^\/api\/approvals\/(\d+)\/decision$/);
      if (req.method === 'POST' && approvalMatch) {
        const approvalId = Number(approvalMatch[1]);
        const input = await readJson(req);
        const resumed = await supportWorkflow.resumeByApproval(approvalId, input);
        if (resumed) {
          const conversation = resumed.result?.conversation || getConversation(
            db,
            db.prepare(`
              SELECT cc.conversation_id AS conversationId
              FROM approvals a JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
              WHERE a.id = ? AND a.organization_id = 1
            `).get(approvalId)?.conversationId
          );
          return json(res, resumed.workflow.status === 'FAILED' ? 422 : 200, { ...resumed, conversation });
        }
        const result = await decideApproval(db, toolRunner, approvalId, input);
        return json(res, result.status, result.body);
      }
      const reconcileMatch = url.pathname.match(/^\/api\/task-runs\/(\d+)\/reconcile$/);
      if (req.method === 'POST' && reconcileMatch) {
        const result = await reconcileTaskRun(db, toolRunner, Number(reconcileMatch[1]));
        return json(res, result.status, result.body);
      }
      if (req.method === 'GET' && serveStatic(req, res, url.pathname)) return;
      json(res, 404, { error: '요청한 경로가 없습니다.' });
    } catch (error) {
      json(res, 500, { error: error.message || '서버 오류가 발생했습니다.' });
    }
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const port = Number(process.env.PORT || 4173);
  const checkpointPath = process.env.LANGGRAPH_DB_PATH || defaultLangGraphDbPath;
  mkdirSync(dirname(checkpointPath), { recursive: true });
  const server = createServer({
    analysisProvider: createSupportAnalysisProviderFromEnv(),
    workflowCheckpointer: SqliteSaver.fromConnString(checkpointPath)
  });
  server.listen(port, '127.0.0.1', () => {
    console.log(`RelayOps running at http://127.0.0.1:${port}`);
  });
}
