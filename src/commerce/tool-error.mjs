export class ToolExecutionError extends Error {
  constructor(message, { code = 'TOOL_ERROR', retryable = false, outcomeUnknown = false } = {}) {
    super(message);
    this.name = 'ToolExecutionError';
    this.code = code;
    this.retryable = retryable;
    this.outcomeUnknown = outcomeUnknown;
  }
}
