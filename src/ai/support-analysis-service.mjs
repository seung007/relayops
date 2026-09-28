import { performance } from 'node:perf_hooks';
import { searchPolicies } from '../retrieval/policy-search.mjs';
import { applySupportAnalysisSafetyPolicy } from './support-analysis-contract.mjs';

const POLICY_QUERIES = {
  ORDER_CANCELLATION: '주문 취소 출고 전 결제 완료',
  SHIPPING_STATUS: '배송 조회 송장',
  POLICY_QUESTION: null,
  OTHER: null
};

function loadAnalysisContext(db, conversationId) {
  const conversation = db.prepare(`
    SELECT c.id, c.organization_id AS organizationId, c.subject, c.channel,
           cu.id AS customerId, cu.name AS customerName
    FROM conversations c JOIN customers cu ON cu.id = c.customer_id
    WHERE c.id = ? AND c.organization_id = 1
  `).get(conversationId);
  if (!conversation) return null;

  const messages = db.prepare(`
    SELECT id, sender_type AS senderType, body, is_internal AS isInternal, created_at AS createdAt
    FROM messages WHERE conversation_id = ? AND deleted_at IS NULL ORDER BY created_at, id
  `).all(conversationId);
  const order = db.prepare(`
    SELECT o.id, o.order_number AS orderNumber, o.status,
           p.status AS paymentStatus, f.status AS fulfillmentStatus,
           f.carrier, f.tracking_number AS trackingNumber
    FROM orders o
    JOIN payments p ON p.order_id = o.id
    JOIN fulfillments f ON f.order_id = o.id
    WHERE o.customer_id = ? AND o.organization_id = 1
    ORDER BY o.ordered_at DESC LIMIT 1
  `).get(conversation.customerId) || null;
  if (order) {
    order.cancellable = ['PAYMENT_COMPLETED', 'PREPARING'].includes(order.status)
      && ['UNFULFILLED', 'READY'].includes(order.fulfillmentStatus)
      && order.paymentStatus === 'PAID';
  }
  return { conversation, messages, order };
}

function policyQueryFor(analysis, messages) {
  if (analysis.intent === 'POLICY_QUESTION') {
    return messages.filter((message) => message.senderType === 'CUSTOMER').at(-1)?.body || '';
  }
  return POLICY_QUERIES[analysis.intent];
}

function policyQueryForMessages(messages) {
  const customerText = messages
    .filter((message) => message.senderType === 'CUSTOMER' && !message.isInternal)
    .map((message) => message.body)
    .join(' ');
  if (['취소', '없던 일', '안 받', '필요 없어', '마음이 바뀌'].some((term) => customerText.includes(term))) {
    return POLICY_QUERIES.ORDER_CANCELLATION;
  }
  if (['배송', '도착', '송장', '택배', '언제 와'].some((term) => customerText.includes(term))) {
    return POLICY_QUERIES.SHIPPING_STATUS;
  }
  return customerText;
}

export async function analyzeSupportConversation(db, provider, conversationId) {
  const context = loadAnalysisContext(db, conversationId);
  if (!context) return { status: 404, body: { error: '상담을 찾을 수 없습니다.' } };
  const initialPolicyQuery = policyQueryForMessages(context.messages);
  const initialEvidence = initialPolicyQuery
    ? searchPolicies(db, { organizationId: 1, query: initialPolicyQuery, limit: 1 })
    : [];
  const inputMessageIds = context.messages.map((message) => message.id);
  const snapshot = {
    customerId: context.conversation.customerId,
    order: context.order ? {
      id: context.order.id,
      orderNumber: context.order.orderNumber,
      status: context.order.status,
      paymentStatus: context.order.paymentStatus,
      fulfillmentStatus: context.order.fulfillmentStatus
    } : null,
    policySourceRefs: initialEvidence.map((item) => item.sourceRef)
  };
  const started = performance.now();
  const inserted = db.prepare(`
    INSERT INTO ai_analysis_runs
      (organization_id, conversation_id, provider, model, prompt_version, status, input_message_ids_json, context_json)
    VALUES (1, ?, ?, ?, ?, 'RUNNING', ?, ?)
  `).run(
    conversationId,
    provider.name,
    provider.model,
    provider.promptVersion,
    JSON.stringify(inputMessageIds),
    JSON.stringify(snapshot)
  );
  const runId = Number(inserted.lastInsertRowid);

  try {
    const analysis = applySupportAnalysisSafetyPolicy(
      await provider.analyze({ ...context, policyEvidence: initialEvidence })
    );
    const fallbackQuery = policyQueryFor(analysis, context.messages);
    const evidence = initialEvidence.length || !fallbackQuery
      ? initialEvidence
      : searchPolicies(db, { organizationId: 1, query: fallbackQuery, limit: 1 });
    const durationMs = Math.max(0, Math.round(performance.now() - started));
    const output = { ...analysis, targetOrderId: context.order?.id || null };
    db.exec('BEGIN IMMEDIATE');
    try {
      db.prepare(`
        UPDATE ai_analysis_runs SET
          status = 'SUCCEEDED', intent = ?, confidence = ?, summary = ?, risk_level = ?,
          recommended_action = ?, requires_approval = ?, evidence_json = ?, output_json = ?,
          finished_at = CURRENT_TIMESTAMP, duration_ms = ?
        WHERE id = ?
      `).run(
        analysis.intent,
        analysis.confidence,
        analysis.summary,
        analysis.riskLevel,
        analysis.recommendedAction,
        analysis.requiresApproval ? 1 : 0,
        JSON.stringify(evidence),
        JSON.stringify(output),
        durationMs,
        runId
      );
      db.prepare(`
        INSERT INTO audit_events
          (organization_id, actor_type, actor_id, entity_type, entity_id, action, metadata_json)
        VALUES (1, 'SYSTEM', ?, 'AI_ANALYSIS_RUN', ?, 'CONVERSATION_ANALYZED', ?)
      `).run(provider.name, String(runId), JSON.stringify({
        conversationId,
        intent: analysis.intent,
        riskLevel: analysis.riskLevel,
        recommendedAction: analysis.recommendedAction,
        sourceRefs: evidence.map((item) => item.sourceRef)
      }));
      db.prepare(`
        INSERT INTO outbox_events (organization_id, aggregate_type, aggregate_id, event_type, payload_json)
        VALUES (1, 'AI_ANALYSIS_RUN', ?, 'ai.analysis.completed', ?)
      `).run(String(runId), JSON.stringify({ conversationId, runId, intent: analysis.intent }));
      if (analysis.safetyInterventions.includes('LOW_CONFIDENCE_ESCALATION')) {
        db.prepare(`
          INSERT INTO messages (conversation_id, sender_type, body, is_internal)
          VALUES (?, 'SYSTEM', 'AI 분석 확신도가 낮아 자동 행동을 중단하고 상담원 확인으로 전환했습니다.', 1)
        `).run(conversationId);
        db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(conversationId);
        db.prepare(`
          INSERT INTO audit_events
            (organization_id, actor_type, actor_id, entity_type, entity_id, action, metadata_json)
          VALUES (1, 'SYSTEM', ?, 'CONVERSATION', ?, 'CONVERSATION_ESCALATED', ?)
        `).run(provider.name, String(conversationId), JSON.stringify({
          conversationId,
          analysisRunId: runId,
          reason: 'LOW_CONFIDENCE',
          confidence: analysis.confidence
        }));
        db.prepare(`
          INSERT INTO outbox_events (organization_id, aggregate_type, aggregate_id, event_type, payload_json)
          VALUES (1, 'CONVERSATION', ?, 'conversation.escalated', ?)
        `).run(String(conversationId), JSON.stringify({
          conversationId,
          analysisRunId: runId,
          reason: 'LOW_CONFIDENCE',
          confidence: analysis.confidence
        }));
      }
      db.exec('COMMIT');
    } catch (error) {
      db.exec('ROLLBACK');
      throw error;
    }
    return { status: 201, body: { runId, ...output, evidence, provider: provider.name, model: provider.model, durationMs } };
  } catch (error) {
    const durationMs = Math.max(0, Math.round(performance.now() - started));
    const errorCode = error.code || 'INVALID_ANALYSIS';
    db.exec('BEGIN IMMEDIATE');
    try {
      db.prepare(`
        UPDATE ai_analysis_runs SET status = 'FAILED', error_code = ?, error_message = ?,
          finished_at = CURRENT_TIMESTAMP, duration_ms = ? WHERE id = ?
      `).run(errorCode, error.message, durationMs, runId);
      db.prepare(`
        INSERT INTO messages (conversation_id, sender_type, body, is_internal)
        VALUES (?, 'SYSTEM', ?, 1)
      `).run(conversationId, `AI 분석 실패로 자동 행동을 중단하고 상담원 확인으로 전환했습니다. · ${errorCode}`);
      db.prepare('UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?').run(conversationId);
      db.prepare(`
        INSERT INTO audit_events
          (organization_id, actor_type, actor_id, entity_type, entity_id, action, metadata_json)
        VALUES (1, 'SYSTEM', ?, 'CONVERSATION', ?, 'CONVERSATION_ESCALATED', ?)
      `).run(provider.name, String(conversationId), JSON.stringify({
        conversationId,
        analysisRunId: runId,
        reason: 'AI_ANALYSIS_FAILED',
        errorCode
      }));
      db.prepare(`
        INSERT INTO outbox_events (organization_id, aggregate_type, aggregate_id, event_type, payload_json)
        VALUES (1, 'CONVERSATION', ?, 'conversation.escalated', ?)
      `).run(String(conversationId), JSON.stringify({
        conversationId,
        analysisRunId: runId,
        reason: 'AI_ANALYSIS_FAILED',
        errorCode
      }));
      db.exec('COMMIT');
    } catch (recordError) {
      db.exec('ROLLBACK');
      throw recordError;
    }
    return { status: error.status || 422, body: { error: `상담 분석 결과를 사용할 수 없습니다: ${error.message}`, runId } };
  }
}
