import { ToolExecutionError } from './tool-error.mjs';

const BEHAVIOR = Object.freeze({
  SUCCESS: 'SUCCESS',
  RETRYABLE_TIMEOUT: 'RETRYABLE_TIMEOUT',
  OUTCOME_UNKNOWN: 'OUTCOME_UNKNOWN',
  PERMANENT_REJECTED: 'PERMANENT_REJECTED'
});

export class LocalCommerceAdapter {
  constructor({ db, behaviors = {} }) {
    this.db = db;
    this.behaviors = new Map(
      Object.entries(behaviors).map(([key, values]) => [key, Array.isArray(values) ? [...values] : [values]])
    );
  }

  nextBehavior(operationKey) {
    const queue = this.behaviors.get(operationKey);
    return queue?.length ? queue.shift() : BEHAVIOR.SUCCESS;
  }

  async readOrder({ organizationId, orderId }) {
    const order = this.db.prepare(`
      SELECT o.id, o.order_number AS orderNumber, o.status,
             p.status AS paymentStatus, f.status AS fulfillmentStatus
      FROM orders o
      JOIN payments p ON p.order_id = o.id
      JOIN fulfillments f ON f.order_id = o.id
      WHERE o.id = ? AND o.organization_id = ?
    `).get(orderId, organizationId);
    if (!order) {
      throw new ToolExecutionError('Commerce Provider에서 주문을 찾을 수 없습니다.', {
        code: 'ORDER_NOT_FOUND'
      });
    }
    return order;
  }

  storedOperation(operationKey) {
    const row = this.db.prepare(`
      SELECT id, organization_id AS organizationId, provider, operation_key AS operationKey, operation_type AS operationType,
             resource_ref AS resourceRef, status, result_json AS resultJson
      FROM external_operations WHERE operation_key = ?
    `).get(operationKey);
    return row ? { ...row, result: JSON.parse(row.resultJson) } : null;
  }

  persistOperation({ organizationId, operationKey, orderId, status, result }) {
    const inserted = this.db.prepare(`
      INSERT INTO external_operations
        (organization_id, provider, operation_key, operation_type, resource_ref, status, result_json)
      VALUES (?, 'LOCAL_COMMERCE', ?, 'CANCEL_ORDER', ?, ?, ?)
    `).run(organizationId, operationKey, String(orderId), status, JSON.stringify(result));
    const providerOperationId = `local-cancel-${inserted.lastInsertRowid}`;
    const storedResult = { ...result, providerOperationId };
    this.db.prepare('UPDATE external_operations SET result_json = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?')
      .run(JSON.stringify(storedResult), inserted.lastInsertRowid);
    return storedResult;
  }

  async cancelOrder({ organizationId, orderId, idempotencyKey }) {
    const existing = this.storedOperation(idempotencyKey);
    if (existing?.status === 'SUCCEEDED') return { ...existing.result, reused: true };
    if (existing?.status === 'FAILED') {
      throw new ToolExecutionError(existing.result.message || 'Commerce Provider가 취소를 거절했습니다.', {
        code: existing.result.code || 'PROVIDER_REJECTED'
      });
    }

    const order = await this.readOrder({ organizationId, orderId });
    if (!['PAYMENT_COMPLETED', 'PREPARING'].includes(order.status)
      || !['UNFULFILLED', 'READY'].includes(order.fulfillmentStatus)
      || order.paymentStatus !== 'PAID') {
      throw new ToolExecutionError('Commerce Provider의 최신 주문 상태에서 취소할 수 없습니다.', {
        code: 'ORDER_NOT_CANCELLABLE'
      });
    }

    const behavior = this.nextBehavior(idempotencyKey);
    if (behavior === BEHAVIOR.RETRYABLE_TIMEOUT) {
      throw new ToolExecutionError('Commerce Provider 연결 시간이 초과되었습니다.', {
        code: 'PROVIDER_TIMEOUT', retryable: true
      });
    }
    if (behavior === BEHAVIOR.PERMANENT_REJECTED) {
      const result = { code: 'PROVIDER_REJECTED', message: 'Commerce Provider가 주문 취소를 거절했습니다.' };
      this.persistOperation({ organizationId, operationKey: idempotencyKey, orderId, status: 'FAILED', result });
      throw new ToolExecutionError(result.message, { code: result.code });
    }

    const result = this.persistOperation({
      organizationId,
      operationKey: idempotencyKey,
      orderId,
      status: 'SUCCEEDED',
      result: {
        orderId,
        orderStatus: 'CANCELED',
        paymentStatus: 'REFUND_PENDING',
        fulfillmentStatus: 'CANCELED'
      }
    });

    if (behavior === BEHAVIOR.OUTCOME_UNKNOWN) {
      throw new ToolExecutionError('외부 취소 후 응답을 받지 못해 결과 확인이 필요합니다.', {
        code: 'RESPONSE_LOST', outcomeUnknown: true
      });
    }
    return result;
  }

  async getCancellationResult({ organizationId, idempotencyKey }) {
    const operation = this.storedOperation(idempotencyKey);
    if (!operation || operation.organizationId !== organizationId) {
      throw new ToolExecutionError('아직 외부 취소 결과를 확인할 수 없습니다.', {
        code: 'RESULT_NOT_FOUND', retryable: true
      });
    }
    if (operation.status === 'FAILED') {
      throw new ToolExecutionError(operation.result.message || '외부 취소가 실패했습니다.', {
        code: operation.result.code || 'PROVIDER_REJECTED'
      });
    }
    return { ...operation.result, reconciled: true };
  }
}

export { BEHAVIOR as LocalCommerceBehavior };
