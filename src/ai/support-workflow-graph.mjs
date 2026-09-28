import { randomUUID } from 'node:crypto';
import { Annotation, Command, END, MemorySaver, START, StateGraph, interrupt } from '@langchain/langgraph';
import { analyzeSupportConversation } from './support-analysis-service.mjs';

const WorkflowState = Annotation.Root({
  workflowRunId: Annotation(),
  threadId: Annotation(),
  conversationId: Annotation(),
  status: Annotation(),
  currentStep: Annotation(),
  analysis: Annotation(),
  approvalId: Annotation(),
  humanDecision: Annotation(),
  result: Annotation(),
  error: Annotation()
});

function getRun(db, workflowRunId) {
  return db.prepare(`
    SELECT id, conversation_id AS conversationId, thread_id AS threadId, status,
           current_step AS currentStep, analysis_run_id AS analysisRunId,
           approval_id AS approvalId, error_code AS errorCode,
           error_message AS errorMessage, started_at AS startedAt,
           finished_at AS finishedAt, updated_at AS updatedAt
    FROM ax_workflow_runs WHERE id = ? AND organization_id = 1
  `).get(workflowRunId);
}

function recordStep(db, state, { status, step, analysisRunId = null, approvalId = null, error = null, finished = false }) {
  db.exec('BEGIN IMMEDIATE');
  try {
    db.prepare(`
      UPDATE ax_workflow_runs SET
        status = ?, current_step = ?,
        analysis_run_id = COALESCE(?, analysis_run_id),
        approval_id = COALESCE(?, approval_id),
        error_code = ?, error_message = ?,
        finished_at = CASE WHEN ? THEN CURRENT_TIMESTAMP ELSE finished_at END,
        updated_at = CURRENT_TIMESTAMP
      WHERE id = ? AND organization_id = 1
    `).run(
      status,
      step,
      analysisRunId,
      approvalId,
      error?.code || null,
      error?.message || null,
      finished ? 1 : 0,
      state.workflowRunId
    );
    db.prepare(`
      INSERT INTO audit_events
        (organization_id, actor_type, actor_id, entity_type, entity_id, action, metadata_json)
      VALUES (1, 'SYSTEM', 'langgraph-orchestrator', 'AX_WORKFLOW_RUN', ?, 'AX_WORKFLOW_STEP', ?)
    `).run(String(state.workflowRunId), JSON.stringify({
      conversationId: state.conversationId,
      threadId: state.threadId,
      step,
      status,
      analysisRunId,
      approvalId,
      errorCode: error?.code || null
    }));
    db.exec('COMMIT');
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}

function findApprovalForAnalysis(db, analysisRunId) {
  return db.prepare(`
    SELECT a.id AS approvalId, a.status AS approvalStatus, tr.id AS taskRunId, tr.status AS taskStatus
    FROM task_runs tr
    JOIN cancellation_claims cc ON cc.task_run_id = tr.id
    JOIN approvals a ON a.cancellation_claim_id = cc.id
    WHERE tr.ai_analysis_run_id = ? AND tr.organization_id = 1
    ORDER BY a.id DESC LIMIT 1
  `).get(analysisRunId);
}

function findApprovalState(db, approvalId) {
  return db.prepare(`
    SELECT a.status AS approvalStatus, tr.status AS taskStatus
    FROM approvals a
    JOIN cancellation_claims cc ON cc.id = a.cancellation_claim_id
    JOIN task_runs tr ON tr.id = cc.task_run_id
    WHERE a.id = ? AND a.organization_id = 1
  `).get(approvalId);
}

function publicResult(db, workflowRunId, graphState = null) {
  const workflow = getRun(db, workflowRunId);
  return {
    workflow,
    interrupt: graphState?.__interrupt__?.[0]?.value || null,
    analysis: graphState?.analysis || null,
    result: graphState?.result || null
  };
}

export function createSupportWorkflowOrchestrator({
  db,
  provider,
  requestCancellation,
  decideApproval,
  // FR-114 자동 답변 경계. 주입하지 않으면 자동 전송 없이 분석만 하고 끝난다.
  evaluateAutoReply = null,
  sendAutoReply = null,
  escalateAutoReply = null,
  checkpointer = new MemorySaver()
}) {
  const analyzeNode = async (state) => {
    const response = await analyzeSupportConversation(db, provider, state.conversationId);
    if (response.status >= 400) {
      const error = { code: 'ANALYSIS_FAILED', message: response.body.error || '상담 분석에 실패했습니다.' };
      recordStep(db, state, { status: 'FAILED', step: 'ANALYSIS_FAILED', error, finished: true });
      return { status: 'FAILED', currentStep: 'ANALYSIS_FAILED', error, result: response.body };
    }
    const analysis = response.body;
    const nextStatus = analysis.recommendedAction === 'ESCALATE' ? 'ESCALATED' : 'RUNNING';
    recordStep(db, state, {
      status: nextStatus,
      step: 'ANALYSIS_COMPLETED',
      analysisRunId: analysis.runId,
      finished: nextStatus === 'ESCALATED'
    });
    return {
      status: nextStatus,
      currentStep: 'ANALYSIS_COMPLETED',
      analysis,
      result: nextStatus === 'ESCALATED' ? { outcome: 'ESCALATED' } : null
    };
  };

  const routeAfterAnalysis = (state) => {
    if (state.status === 'FAILED' || state.status === 'ESCALATED') return 'finish';
    if (state.analysis?.recommendedAction === 'REQUEST_CANCELLATION_APPROVAL' && state.analysis?.requiresApproval) {
      return 'request_approval';
    }
    return 'complete_without_write';
  };

  const requestApprovalNode = async (state) => {
    const response = requestCancellation(db, state.conversationId, {
      orderId: state.analysis.targetOrderId,
      analysisRunId: state.analysis.runId,
      reason: state.analysis.summary
    });
    if (response.status >= 400) {
      const error = { code: 'APPROVAL_REQUEST_FAILED', message: response.body.error || '승인 요청을 만들지 못했습니다.' };
      recordStep(db, state, { status: 'FAILED', step: 'APPROVAL_REQUEST_FAILED', error, finished: true });
      return { status: 'FAILED', currentStep: 'APPROVAL_REQUEST_FAILED', error, result: response.body };
    }
    const approval = findApprovalForAnalysis(db, state.analysis.runId);
    if (!approval) {
      const error = { code: 'APPROVAL_NOT_FOUND', message: '생성된 승인 요청을 찾을 수 없습니다.' };
      recordStep(db, state, { status: 'FAILED', step: 'APPROVAL_NOT_FOUND', error, finished: true });
      return { status: 'FAILED', currentStep: 'APPROVAL_NOT_FOUND', error };
    }
    if (approval.approvalStatus !== 'PENDING') {
      const status = approval.approvalStatus === 'REJECTED' ? 'REJECTED' : approval.taskStatus === 'SUCCEEDED' ? 'SUCCEEDED' : 'FAILED';
      recordStep(db, state, { status, step: 'EXISTING_APPROVAL_RESULT', approvalId: approval.approvalId, finished: true });
      return {
        status,
        currentStep: 'EXISTING_APPROVAL_RESULT',
        approvalId: approval.approvalId,
        result: { outcome: status, reused: true }
      };
    }
    recordStep(db, state, {
      status: 'WAITING_APPROVAL',
      step: 'WAITING_APPROVAL',
      approvalId: approval.approvalId
    });
    return { status: 'WAITING_APPROVAL', currentStep: 'WAITING_APPROVAL', approvalId: approval.approvalId };
  };

  const routeAfterApprovalRequest = (state) => state.status === 'WAITING_APPROVAL' ? 'await_approval' : 'finish';

  const awaitApprovalNode = (state) => {
    const humanDecision = interrupt({
      type: 'APPROVAL_REQUIRED',
      workflowRunId: state.workflowRunId,
      threadId: state.threadId,
      conversationId: state.conversationId,
      approvalId: state.approvalId,
      summary: state.analysis?.summary || '',
      evidence: state.analysis?.evidence || []
    });
    return { humanDecision, currentStep: 'APPROVAL_RECEIVED' };
  };

  const applyDecisionNode = async (state) => {
    const decision = String(state.humanDecision?.decision || '').toUpperCase();
    const reason = String(state.humanDecision?.reason || '').trim();
    if (!['APPROVED', 'REJECTED'].includes(decision)) {
      const error = { code: 'INVALID_APPROVAL_DECISION', message: '승인 또는 거절 결정이 필요합니다.' };
      recordStep(db, state, { status: 'FAILED', step: 'INVALID_APPROVAL_DECISION', error, finished: true });
      return { status: 'FAILED', currentStep: 'INVALID_APPROVAL_DECISION', error };
    }
    const response = await decideApproval(db, state.approvalId, { decision, reason });
    if (response.status >= 400) {
      const error = { code: 'APPROVAL_DECISION_FAILED', message: response.body.error || '승인 결정을 처리하지 못했습니다.' };
      recordStep(db, state, { status: 'FAILED', step: 'APPROVAL_DECISION_FAILED', error, finished: true });
      return { status: 'FAILED', currentStep: 'APPROVAL_DECISION_FAILED', error, result: response.body };
    }
    const persisted = findApprovalState(db, state.approvalId);
    const status = persisted.approvalStatus === 'REJECTED'
      ? 'REJECTED'
      : persisted.taskStatus === 'SUCCEEDED'
        ? 'SUCCEEDED'
        : persisted.taskStatus === 'FAILED'
          ? 'FAILED'
          : 'RUNNING';
    const finished = status !== 'RUNNING';
    recordStep(db, state, {
      status,
      step: status === 'REJECTED' ? 'APPROVAL_REJECTED' : status === 'SUCCEEDED' ? 'TOOL_SUCCEEDED' : 'TOOL_FAILED',
      approvalId: state.approvalId,
      finished
    });
    return {
      status,
      currentStep: status === 'REJECTED' ? 'APPROVAL_REJECTED' : status === 'SUCCEEDED' ? 'TOOL_SUCCEEDED' : 'TOOL_FAILED',
      result: { outcome: status, conversation: response.body.conversation }
    };
  };

  // 읽기 전용 경로. R1 조건을 모두 만족하면 AI가 고객에게 직접 답변하고,
  // 미달이면 자동 전송 없이 사유 코드와 함께 사람에게 넘긴다.
  const completeWithoutWriteNode = (state) => {
    if (!evaluateAutoReply || !sendAutoReply || !escalateAutoReply) {
      recordStep(db, state, { status: 'SUCCEEDED', step: 'READ_ONLY_COMPLETED', finished: true });
      return {
        status: 'SUCCEEDED',
        currentStep: 'READ_ONLY_COMPLETED',
        result: { outcome: 'READ_ONLY_COMPLETED', draftResponse: state.analysis?.draftResponse || '' }
      };
    }

    const gate = evaluateAutoReply(db, state.conversationId, state.analysis);
    if (!gate.allowed) {
      escalateAutoReply(db, state.conversationId, gate);
      recordStep(db, state, {
        status: 'ESCALATED',
        step: 'AUTO_REPLY_BLOCKED',
        error: { code: gate.reasonCode, message: gate.detail },
        finished: true
      });
      return {
        status: 'ESCALATED',
        currentStep: 'AUTO_REPLY_BLOCKED',
        result: { outcome: 'ESCALATED', reason: gate.reasonCode, failedCondition: gate.failedCondition }
      };
    }

    const sent = sendAutoReply(db, state.conversationId, { analysis: state.analysis, gate });
    if (sent.status >= 400) {
      const error = { code: 'AUTO_REPLY_SEND_FAILED', message: sent.body.error || '자동 답변 전송에 실패했습니다.' };
      escalateAutoReply(db, state.conversationId, {
        reasonCode: 'AUTO_REPLY_SEND_FAILED',
        failedCondition: 'SEND',
        detail: error.message
      });
      recordStep(db, state, { status: 'FAILED', step: 'AUTO_REPLY_SEND_FAILED', error, finished: true });
      return { status: 'FAILED', currentStep: 'AUTO_REPLY_SEND_FAILED', error, result: sent.body };
    }

    recordStep(db, state, { status: 'SUCCEEDED', step: 'AUTO_REPLY_SENT', finished: true });
    return {
      status: 'SUCCEEDED',
      currentStep: 'AUTO_REPLY_SENT',
      result: {
        outcome: 'AUTO_REPLY_SENT',
        messageId: sent.body.messageId,
        policySourceRefs: sent.body.policySourceRefs,
        draftResponse: state.analysis?.draftResponse || ''
      }
    };
  };

  const graph = new StateGraph(WorkflowState)
    .addNode('analyze', analyzeNode)
    .addNode('request_approval', requestApprovalNode)
    .addNode('await_approval', awaitApprovalNode)
    .addNode('apply_decision', applyDecisionNode)
    .addNode('complete_without_write', completeWithoutWriteNode)
    .addNode('finish', (state) => ({ status: state.status, currentStep: state.currentStep }))
    .addEdge(START, 'analyze')
    .addConditionalEdges('analyze', routeAfterAnalysis, {
      request_approval: 'request_approval',
      complete_without_write: 'complete_without_write',
      finish: 'finish'
    })
    .addConditionalEdges('request_approval', routeAfterApprovalRequest, {
      await_approval: 'await_approval',
      finish: 'finish'
    })
    .addEdge('await_approval', 'apply_decision')
    .addEdge('apply_decision', END)
    .addEdge('complete_without_write', END)
    .addEdge('finish', END)
    .compile({ checkpointer });

  return {
    async start(conversationId) {
      const existing = db.prepare(`
        SELECT id FROM ax_workflow_runs
        WHERE organization_id = 1 AND conversation_id = ? AND status IN ('RUNNING', 'WAITING_APPROVAL')
        ORDER BY id DESC LIMIT 1
      `).get(conversationId);
      if (existing) return { reused: true, ...publicResult(db, existing.id) };

      const threadId = `support:${conversationId}:${randomUUID()}`;
      const inserted = db.prepare(`
        INSERT INTO ax_workflow_runs (organization_id, conversation_id, thread_id, status, current_step)
        VALUES (1, ?, ?, 'RUNNING', 'STARTED')
      `).run(conversationId, threadId);
      const workflowRunId = Number(inserted.lastInsertRowid);
      const config = { configurable: { thread_id: threadId } };
      const result = await graph.invoke({
        workflowRunId,
        threadId,
        conversationId,
        status: 'RUNNING',
        currentStep: 'STARTED'
      }, config);
      return { reused: false, ...publicResult(db, workflowRunId, result) };
    },

    async resumeByApproval(approvalId, decision) {
      const workflow = db.prepare(`
        SELECT id, thread_id AS threadId FROM ax_workflow_runs
        WHERE organization_id = 1 AND approval_id = ? AND status = 'WAITING_APPROVAL'
        ORDER BY id DESC LIMIT 1
      `).get(approvalId);
      if (!workflow) return null;
      const result = await graph.invoke(
        new Command({ resume: decision }),
        { configurable: { thread_id: workflow.threadId } }
      );
      return publicResult(db, workflow.id, result);
    },

    getById(workflowRunId) {
      return publicResult(db, workflowRunId);
    }
  };
}
