import { ToolExecutionError } from './tool-error.mjs';

export class CommerceToolRunner {
  constructor({ db, adapter, maxAttempts = 3 }) {
    this.db = db;
    this.adapter = adapter;
    this.maxAttempts = maxAttempts;
  }

  startExecution({ organizationId, taskRunId, toolName, operationKey, attempt, request }) {
    const result = this.db.prepare(`
      INSERT INTO tool_executions
        (organization_id, task_run_id, tool_name, operation_key, attempt, status, request_json)
      VALUES (?, ?, ?, ?, ?, 'RUNNING', ?)
    `).run(organizationId, taskRunId, toolName, operationKey, attempt, JSON.stringify(request));
    return { id: Number(result.lastInsertRowid), startedAt: performance.now() };
  }

  finishExecution(execution, { status, response = null, error = null }) {
    const durationMs = Math.max(0, Math.round(performance.now() - execution.startedAt));
    this.db.prepare(`
      UPDATE tool_executions
      SET status = ?, response_json = ?, error_code = ?, error_message = ?,
          finished_at = CURRENT_TIMESTAMP, duration_ms = ?
      WHERE id = ?
    `).run(
      status,
      response ? JSON.stringify(response) : null,
      error?.code || null,
      error?.message || null,
      durationMs,
      execution.id
    );
  }

  nextAttempt(taskRunId, toolName) {
    const row = this.db.prepare(`
      SELECT COALESCE(MAX(attempt), 0) + 1 AS attempt
      FROM tool_executions WHERE task_run_id = ? AND tool_name = ?
    `).get(taskRunId, toolName);
    return row.attempt;
  }

  async reconcileCancellation(context) {
    const toolName = 'commerce.getCancellationResult';
    const firstAttempt = this.nextAttempt(context.taskRunId, toolName);
    for (let offset = 0; offset < this.maxAttempts; offset += 1) {
      const attempt = firstAttempt + offset;
      const execution = this.startExecution({
        ...context,
        toolName,
        attempt,
        request: { idempotencyKey: context.operationKey }
      });
      try {
        const result = await this.adapter.getCancellationResult({
          organizationId: context.organizationId,
          idempotencyKey: context.operationKey
        });
        this.finishExecution(execution, { status: 'SUCCEEDED', response: result });
        return result;
      } catch (error) {
        const toolError = error instanceof ToolExecutionError ? error : new ToolExecutionError(error.message);
        const canRetry = toolError.retryable && offset < this.maxAttempts - 1;
        this.finishExecution(execution, { status: canRetry ? 'RETRYABLE_ERROR' : 'PERMANENT_ERROR', error: toolError });
        if (!canRetry) throw toolError;
      }
    }
    throw new ToolExecutionError('외부 취소 결과 확인 횟수를 초과했습니다.', { code: 'RECONCILIATION_EXHAUSTED' });
  }

  async executeCancellation(context) {
    const toolName = 'commerce.cancelOrder';
    const firstAttempt = this.nextAttempt(context.taskRunId, toolName);
    for (let offset = 0; offset < this.maxAttempts; offset += 1) {
      const attempt = firstAttempt + offset;
      const request = {
        orderId: context.orderId,
        idempotencyKey: context.operationKey,
        reason: context.reason
      };
      const execution = this.startExecution({ ...context, toolName, attempt, request });
      try {
        const result = await this.adapter.cancelOrder({
          organizationId: context.organizationId,
          orderId: context.orderId,
          idempotencyKey: context.operationKey,
          reason: context.reason
        });
        this.finishExecution(execution, { status: 'SUCCEEDED', response: result });
        return result;
      } catch (error) {
        const toolError = error instanceof ToolExecutionError ? error : new ToolExecutionError(error.message);
        if (toolError.outcomeUnknown) {
          this.finishExecution(execution, { status: 'OUTCOME_UNKNOWN', error: toolError });
          return this.reconcileCancellation(context);
        }
        const canRetry = toolError.retryable && offset < this.maxAttempts - 1;
        this.finishExecution(execution, { status: canRetry ? 'RETRYABLE_ERROR' : 'PERMANENT_ERROR', error: toolError });
        if (!canRetry) throw toolError;
      }
    }
    throw new ToolExecutionError('Commerce Tool 재시도 횟수를 초과했습니다.', { code: 'TOOL_ATTEMPTS_EXHAUSTED' });
  }
}
