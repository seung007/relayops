const state = {
  dashboard: null,
  detail: null,
  selectedId: null,
  filter: 'ALL',
  selectedStep: 'CASE',
  mobileView: 'CHAT',
  selectionRequest: 0,
  composerMode: 'REPLY',
  search: '',
  railView: 'INBOX',
  // 고객용 Local Test Surface 상태. 상담원 콘솔 상태와 섞지 않는다.
  customer: {
    id: null,
    selectedId: null,
    requestSeq: 0,
    pollTimer: null
  }
};

const CUSTOMER_POLL_INTERVAL_MS = 3000;

const $ = (selector) => document.querySelector(selector);
const money = new Intl.NumberFormat('ko-KR', { style: 'currency', currency: 'KRW', maximumFractionDigits: 0 });
const dateTime = new Intl.DateTimeFormat('ko-KR', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });

const labels = {
  IN_PROGRESS: '진행중', SNOOZED: '보류중', RESOLVED: '해결됨', CLOSED: '종료됨',
  CONFIRMED_RESOLVED: '고객 해결 확인', ASSUMED_RESOLVED: '확인 유예 종료',
  ABANDONED_NO_RESPONSE: '추가 정보 무응답', ESCALATED: '별도 절차 이관',
  PAYMENT_COMPLETED: '결제 완료', PREPARING: '상품 준비', SHIPPED: '배송 중', DELIVERED: '배송 완료', CANCELED: '취소 완료',
  PAID: '결제 완료', REFUND_PENDING: '환불 처리 중', REFUNDED: '환불 완료', FAILED: '실패',
  UNFULFILLED: '출고 전', READY: '출고 준비',
  REQUESTED: '승인 요청', COMPLETED: '취소 완료', REJECTED: '거절', WITHDRAWN: '철회', PROCESSING: '처리 중',
  PENDING: '대기 중', APPROVED: '승인',
  CREATED: '생성', READY: '실행 준비', EXECUTING: '실행 중', WAITING_APPROVAL: '승인 대기', SUCCEEDED: '성공', CANCELED: '취소됨',
  RUNNING: '호출 중', RETRYABLE_ERROR: '재시도 오류', PERMANENT_ERROR: '영구 오류', OUTCOME_UNKNOWN: '결과 미확인'
};

const auditLabels = {
  CANCELLATION_REQUESTED: '취소 승인 요청 생성',
  APPROVAL_APPROVED: '취소 요청 승인',
  APPROVAL_REJECTED: '취소 요청 거절',
  CANCELLATION_COMPLETED: '외부 취소 완료',
  CANCELLATION_TOOL_FAILED: '외부 Tool 실행 실패',
  MESSAGE_SENT: '상담 답변 전송',
  INTERNAL_NOTE_ADDED: '내부 메모 작성',
  MESSAGE_EDITED: '메시지 수정',
  CONVERSATION_STATUS_CHANGED: '상담 상태 변경',
  CONVERSATION_ASSIGNED: '담당자 변경',
  CONVERSATION_ANALYZED: '상담 자동 분석'
};

const toolLabels = {
  'commerce.cancelOrder': '주문 취소',
  'commerce.getCancellationResult': '취소 결과 확인'
};

const intentLabels = {
  ORDER_CANCELLATION: '주문 취소',
  SHIPPING_STATUS: '배송 조회',
  POLICY_QUESTION: '정책 문의',
  OTHER: '상담원 확인'
};

const actionLabels = {
  REQUEST_CANCELLATION_APPROVAL: '취소 승인 요청',
  ANSWER_WITH_ORDER_STATUS: '배송 정보 답변',
  ANSWER_WITH_POLICY: '정책 근거 답변',
  ESCALATE: '상담원 이관'
};

const riskLabels = { LOW: '낮음', MEDIUM: '보통', HIGH: '높음' };

const flowSteps = [
  { key: 'CASE', label: '상담·주문', shortLabel: '상담', icon: 'messages-square' },
  { key: 'ANALYSIS', label: 'AX 분석', shortLabel: '분석', icon: 'sparkles' },
  { key: 'POLICY', label: '정책·판단', shortLabel: '정책', icon: 'book-check' },
  { key: 'ACTION', label: '승인·실행', shortLabel: '실행', icon: 'workflow' },
  { key: 'HISTORY', label: '결과·이력', shortLabel: '이력', icon: 'history' }
];

function escapeHtml(value) {
  return String(value ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#039;');
}

function formatDate(value) {
  if (!value) return '-';
  const normalized = value.includes('T') ? value : `${value.replace(' ', 'T')}Z`;
  const date = new Date(normalized);
  return Number.isNaN(date.getTime()) ? value : dateTime.format(date);
}

function formatMinutes(value) {
  if (value == null) return '측정 전';
  if (value < 60) return `${Math.round(value * 10) / 10}분`;
  return `${Math.round((value / 60) * 10) / 10}시간`;
}

function statusBadge(value, extra = '') {
  const tone = ['HIGH', 'PENDING', 'WAITING_APPROVAL'].includes(value) ? 'badge-pending'
    : ['COMPLETED', 'SUCCEEDED', 'APPROVED', 'RESOLVED'].includes(value) ? 'badge-ok' : 'badge-neutral';
  return `<span class="badge ${tone} ${extra}">${escapeHtml(labels[value] || value)}</span>`;
}

async function api(path, options) {
  const response = await fetch(path, {
    headers: { 'Content-Type': 'application/json' },
    ...options
  });
  const payload = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(payload.error || '요청을 처리하지 못했습니다.');
  return payload;
}

function requestDecision({
  title,
  message,
  confirmLabel = '확인',
  tone = 'default',
  inputLabel = null,
  inputValue = ''
}) {
  const dialog = $('#actionDialog');
  const field = $('#actionDialogField');
  const input = $('#actionDialogInput');
  $('#actionDialogTitle').textContent = title;
  $('#actionDialogMessage').textContent = message;
  $('#actionDialogConfirm').textContent = confirmLabel;
  $('#actionDialogConfirm').className = tone === 'danger' ? 'danger-button' : 'primary-button';
  field.hidden = !inputLabel;
  $('#actionDialogInputLabel').textContent = inputLabel || '';
  input.value = inputValue;

  return new Promise((resolve) => {
    const finish = (value) => {
      dialog.close();
      resolve(value);
    };
    $('#actionDialogCancel').onclick = () => finish(null);
    $('#actionDialogConfirm').onclick = () => {
      const value = inputLabel ? input.value.trim() : true;
      if (inputLabel && !value) {
        input.focus();
        return;
      }
      finish(value);
    };
    dialog.oncancel = (event) => {
      event.preventDefault();
      finish(null);
    };
    dialog.showModal();
    (inputLabel ? input : $('#actionDialogConfirm')).focus();
  });
}

function showToast(message, type = 'success') {
  const toast = $('#toast');
  toast.textContent = message;
  toast.className = `toast is-visible${type === 'error' ? ' is-error' : ''}`;
  clearTimeout(showToast.timer);
  showToast.timer = setTimeout(() => { toast.className = 'toast'; }, 2600);
}

function refreshIcons() {
  window.lucide?.createIcons({ attrs: { 'aria-hidden': 'true' } });
}

function filteredConversations() {
  if (!state.dashboard) return [];
  const term = state.search.trim().toLowerCase();
  const approvalOrder = new Map(state.dashboard.pendingApprovalQueue.map((item, index) => [item.conversationId, index]));
  return state.dashboard.conversations.filter((item) => {
    const filterMatch = (state.filter === 'ALL' && item.status !== 'CLOSED')
      || (state.filter === 'UNREAD' && item.isUnread && item.status !== 'CLOSED')
      || (state.filter === 'NEEDS_ACTION' && item.responseNeeded && item.status !== 'CLOSED')
      || (state.filter === 'APPROVAL' && item.pendingApprovalCount > 0)
      || (state.filter === 'CLOSED' && item.status === 'CLOSED');
    const searchMatch = !term || [item.customerName, item.subject, item.preview].some((value) => value.toLowerCase().includes(term));
    return filterMatch && searchMatch;
  }).sort((a, b) => state.filter === 'APPROVAL'
    ? (approvalOrder.get(a.id) ?? Number.MAX_SAFE_INTEGER) - (approvalOrder.get(b.id) ?? Number.MAX_SAFE_INTEGER)
    : 0);
}

function renderSummary() {
  const { organization, currentUser, stats } = state.dashboard;
  if (state.railView !== 'CUSTOMER') {
    $('#organizationName').textContent = `${organization.name} · 상담 운영`;
  }
  $('#agentName').textContent = `${currentUser.displayName} · ${currentUser.role}`;
  $('#activeCount').textContent = stats.responseNeededConversations;
  $('#approvalCount').textContent = stats.pendingApprovals;
  $('#runCount').textContent = stats.totalRuns;
  const rate = stats.totalRuns ? Math.round((stats.successfulRuns / stats.totalRuns) * 100) : 0;
  $('#successRate').textContent = `${rate}%`;
}

function renderConversationList() {
  const list = filteredConversations();
  $('#conversationList').innerHTML = list.length ? list.map((item) => `
    <button class="conversation-row ${item.id === state.selectedId ? 'is-active' : ''} ${item.isUnread ? 'is-unread' : ''}" type="button" data-conversation-id="${item.id}">
      <span class="row-top">
        <strong>${item.isUnread ? '<span class="unread-dot" title="안 읽음"></span>' : ''}${escapeHtml(item.customerName)} ${item.tier === 'VIP' ? '<span class="badge badge-vip">VIP</span>' : ''}</strong>
        <span class="row-time">${formatDate(item.updatedAt)}</span>
      </span>
      <span class="row-subject">${escapeHtml(item.subject)}</span>
      <span class="row-preview">${escapeHtml(item.preview)}</span>
      <span class="row-meta">
        <span>${escapeHtml(item.channel)}</span>
        <span class="row-badges">${item.responseNeeded ? '<span class="badge badge-response">응답 필요</span>' : ''}${item.pendingApprovalCount ? '<span class="badge badge-pending">승인 대기</span>' : ''}${statusBadge(item.status)}</span>
      </span>
    </button>
  `).join('') : '<div class="empty-state">조건에 맞는 상담이 없습니다.</div>';
  document.querySelectorAll('[data-conversation-id]').forEach((button) => {
    button.addEventListener('click', () => selectConversation(Number(button.dataset.conversationId)));
  });
}

function getFlowState(stepKey) {
  const { aiAnalysis, workflow, auditEvents = [], policy } = state.detail || {};
  if (stepKey === 'CASE') return { key: 'complete', label: '확인됨' };
  if (stepKey === 'ANALYSIS') {
    if (!aiAnalysis) return { key: 'ready', label: '분석 전' };
    if (aiAnalysis.status === 'FAILED') return { key: 'failed', label: '실패' };
    if (aiAnalysis.status === 'RUNNING') return { key: 'active', label: '분석 중' };
    return { key: 'complete', label: '분석 완료' };
  }
  if (stepKey === 'POLICY') return policy
    ? { key: 'complete', label: '근거 확인' }
    : { key: 'ready', label: '확인 전' };
  if (stepKey === 'ACTION') {
    if (!workflow) return { key: 'ready', label: '대기' };
    if (workflow.taskStatus === 'FAILED') return { key: 'failed', label: '복구 필요' };
    if (workflow.approvalStatus === 'PENDING') return { key: 'waiting', label: '승인 대기' };
    if (['SUCCEEDED', 'CANCELED'].includes(workflow.taskStatus) || ['APPROVED', 'REJECTED'].includes(workflow.approvalStatus)) {
      return { key: 'complete', label: '처리됨' };
    }
    return { key: 'active', label: labels[workflow.taskStatus] || '진행 중' };
  }
  return auditEvents.length
    ? { key: 'complete', label: `${auditEvents.length}건` }
    : { key: 'ready', label: '기록 전' };
}

function renderFlowNavigation() {
  if (!state.detail) return;
  const { conversation, orders, workflow, aiAnalysis } = state.detail;
  const selectedConversation = state.dashboard?.conversations.find((item) => item.id === state.selectedId);
  const order = orders[0];
  const chips = [
    `<span class="flow-status-chip"><i data-lucide="circle-dot"></i>${escapeHtml(labels[conversation.status] || conversation.status)}</span>`,
    order ? `<span class="flow-status-chip"><i data-lucide="package"></i>${escapeHtml(labels[order.status] || order.status)}</span>` : ''
  ];
  if (selectedConversation?.responseNeeded) chips.push('<button class="flow-status-chip is-attention" type="button" data-mobile-jump="CHAT"><i data-lucide="message-circle-reply"></i>응답 필요</button>');
  if (workflow?.approvalStatus === 'PENDING') chips.push('<button class="flow-status-chip is-warning" type="button" data-jump-step="ACTION"><i data-lucide="clipboard-check"></i>승인 대기</button>');
  if (aiAnalysis?.status === 'FAILED') chips.push('<button class="flow-status-chip is-danger" type="button" data-jump-step="ANALYSIS"><i data-lucide="triangle-alert"></i>분석 실패</button>');
  if (aiAnalysis?.riskLevel === 'HIGH') chips.push('<button class="flow-status-chip is-warning" type="button" data-jump-step="ANALYSIS"><i data-lucide="shield-alert"></i>고위험</button>');
  if (workflow?.taskStatus === 'FAILED') chips.push('<button class="flow-status-chip is-danger" type="button" data-jump-step="ACTION"><i data-lucide="refresh-cw-off"></i>실행 복구 필요</button>');
  $('#flowStatusStrip').innerHTML = chips.filter(Boolean).join('');
  $('#flowStepper').innerHTML = flowSteps.map((step, index) => {
    const stepState = getFlowState(step.key);
    const active = state.selectedStep === step.key;
    return `
      <button class="flow-step is-${stepState.key} ${active ? 'is-active' : ''}" type="button" role="tab"
        aria-selected="${active}" data-flow-step="${step.key}">
        <span class="flow-step-icon"><i data-lucide="${step.icon}"></i></span>
        <span class="flow-step-copy"><strong><span>${index + 1}.</span> ${step.label}</strong><small>${stepState.label}</small></span>
      </button>
    `;
  }).join('');
  $('#workspace').dataset.mobileView = state.mobileView;
  document.querySelectorAll('button[data-mobile-view]').forEach((button) => {
    button.classList.toggle('is-active', button.dataset.mobileView === state.mobileView);
  });
  const activeStep = flowSteps.find((step) => step.key === state.selectedStep) || flowSteps[0];
  const activeState = getFlowState(activeStep.key);
  $('#contextEyebrow').textContent = `Flow ${flowSteps.indexOf(activeStep) + 1}`;
  $('#contextTitle').textContent = activeStep.label;
  $('#contextStepState').textContent = activeState.label;
  $('#contextStepState').className = `badge flow-state-badge is-${activeState.key}`;
  refreshIcons();
}

function selectFlowStep(stepKey, { openDetailOnMobile = true } = {}) {
  if (!flowSteps.some((step) => step.key === stepKey)) return;
  state.selectedStep = stepKey;
  if (openDetailOnMobile && window.matchMedia('(max-width: 760px)').matches) state.mobileView = 'DETAIL';
  renderFlowNavigation();
  renderContext();
}

function renderConversation() {
  if (!state.detail) return;
  const { conversation, messages, workflow } = state.detail;
  const isClosed = conversation.status === 'CLOSED';
  const isResolved = conversation.status === 'RESOLVED';
  const isSnoozed = conversation.status === 'SNOOZED';
  const assigneeOptions = [
    '<option value="">미배정</option>',
    ...state.dashboard.members.map((member) => `<option value="${member.id}" ${member.id === conversation.assignedUserId ? 'selected' : ''}>${escapeHtml(member.displayName)} · ${escapeHtml(member.role)}</option>`)
  ].join('');
  $('#conversationHeader').innerHTML = `
    <div class="conversation-heading">
      <h2>${escapeHtml(conversation.subject)}</h2>
      <div><span>${escapeHtml(conversation.customerName)}</span><span>·</span><span>${escapeHtml(conversation.channel)}</span>${statusBadge(conversation.status)}${workflow?.approvalStatus === 'PENDING' ? '<span class="badge badge-pending">승인 대기</span>' : ''}</div>
    </div>
    <div class="header-actions">
      <label class="assignee-control" title="상담 담당자"><i data-lucide="user-round-cog"></i><select id="assigneeSelect" aria-label="상담 담당자" ${state.dashboard.currentUser.role !== 'MANAGER' ? 'disabled' : ''}>${assigneeOptions}</select></label>
      ${!isClosed && !isResolved ? `<button class="icon-button" id="toggleSnooze" type="button" title="${isSnoozed ? '상담 다시 진행' : '상담 보류'}" aria-label="${isSnoozed ? '상담 다시 진행' : '상담 보류'}"><i data-lucide="${isSnoozed ? 'play' : 'clock-3'}"></i></button>` : ''}
      ${!isClosed && !isResolved ? '<button class="icon-button" id="resolveConversation" type="button" title="상담 해결" aria-label="상담 해결"><i data-lucide="circle-check"></i></button>' : ''}
      ${isResolved ? '<button class="icon-button" id="reopenResolved" type="button" title="해결 취소 후 다시 진행" aria-label="해결 취소 후 다시 진행"><i data-lucide="rotate-ccw"></i></button>' : ''}
      ${isResolved ? `<label class="assignee-control" title="종료 결과"><i data-lucide="list-checks"></i><select id="resolutionOutcomeSelect" aria-label="상담 종료 결과"><option value="CONFIRMED_RESOLVED">고객 해결 확인</option><option value="ASSUMED_RESOLVED">확인 유예 종료</option><option value="ABANDONED_NO_RESPONSE">추가 정보 무응답</option><option value="ESCALATED">별도 절차 이관</option><option value="FAILED">처리 실패</option></select></label><button class="icon-button" id="closeResolved" type="button" title="상담 종결" aria-label="상담 종결"><i data-lucide="archive"></i></button>` : ''}
      ${isClosed ? '<button class="icon-button" id="createFollowUp" type="button" title="관련 새 상담 생성" aria-label="관련 새 상담 생성"><i data-lucide="copy-plus"></i></button>' : ''}
    </div>
  `;
  const approvalBanner = workflow?.approvalStatus === 'PENDING' ? `
    <div class="approval-banner">
      <div><strong>상담사 승인이 필요합니다</strong><span>${formatDate(workflow.approvalRequestedAt)} 요청 · 오래된 요청부터 처리</span></div>
      <button class="secondary-button" type="button" id="reviewApproval"><i data-lucide="clipboard-check"></i><span>승인 검토</span></button>
    </div>
  ` : '';
  $('#messageList').innerHTML = approvalBanner + messages.map((message) => {
    const roleClass = message.senderType === 'CUSTOMER' ? 'is-customer' : message.senderType === 'AGENT' ? 'is-agent' : 'is-system';
    const sender = message.senderType === 'CUSTOMER' ? conversation.customerName : message.senderType === 'AGENT' ? message.senderName : '시스템';
    const actions = message.canEdit || message.canDelete ? `<span class="message-actions">
      ${message.canEdit ? `<button class="message-action" type="button" data-edit-message="${message.id}" title="메시지 수정" aria-label="메시지 수정"><i data-lucide="pencil"></i></button>` : ''}
      ${message.canDelete ? `<button class="message-action is-danger" type="button" data-delete-message="${message.id}" title="메시지 삭제" aria-label="메시지 삭제"><i data-lucide="trash-2"></i></button>` : ''}
    </span>` : '';
    return `
      <article class="message ${roleClass} ${message.isInternal ? 'is-internal' : ''} ${message.deletedAt ? 'is-deleted' : ''}">
        <div class="message-meta"><strong>${escapeHtml(sender)}</strong><span>${formatDate(message.createdAt)}</span>${message.deletedAt ? `<span title="${escapeHtml(message.deletedByName || '알 수 없음')} · ${formatDate(message.deletedAt)}">삭제됨</span>` : message.editedAt ? `<span title="${formatDate(message.editedAt)}">수정됨</span>` : ''}${message.isInternal ? '<span>내부 메모</span>' : ''}${actions}</div>
        <div class="message-bubble">${message.deletedAt ? '삭제된 메시지입니다.' : escapeHtml(message.body)}</div>
      </article>
    `;
  }).join('');
  $('#replyInput').disabled = isClosed;
  $('#replyInput').placeholder = isClosed ? '종료된 상담입니다. 후속 문의는 관련 새 상담으로 생성합니다.' : state.composerMode === 'INTERNAL' ? '상담원만 볼 수 있는 메모 입력' : '고객에게 답변 입력';
  $('#replyForm button[type="submit"]').disabled = isClosed;
  $('#assigneeSelect')?.addEventListener('change', (event) => changeAssignee(event.target.value));
  $('#toggleSnooze')?.addEventListener('click', () => changeConversationStatus(isSnoozed ? 'IN_PROGRESS' : 'SNOOZED'));
  $('#resolveConversation')?.addEventListener('click', () => changeConversationStatus('RESOLVED'));
  $('#reopenResolved')?.addEventListener('click', () => changeConversationStatus('IN_PROGRESS'));
  $('#closeResolved')?.addEventListener('click', () => changeConversationStatus('CLOSED'));
  $('#createFollowUp')?.addEventListener('click', createFollowUpCase);
  $('#reviewApproval')?.addEventListener('click', () => {
    selectFlowStep('ACTION');
    $('#contextContent').scrollTo({ top: 0, behavior: 'smooth' });
  });
  document.querySelectorAll('[data-edit-message]').forEach((button) => {
    button.addEventListener('click', () => editMessage(Number(button.dataset.editMessage)));
  });
  document.querySelectorAll('[data-delete-message]').forEach((button) => {
    button.addEventListener('click', () => deleteMessage(Number(button.dataset.deleteMessage)));
  });
  $('#messageList').scrollTop = workflow?.approvalStatus === 'PENDING' ? 0 : $('#messageList').scrollHeight;
  renderFlowNavigation();
  renderContext();
  refreshIcons();
}

function renderCaseContext() {
  const { conversation, orders, relatedCases = [] } = state.detail;
  const order = orders[0];
  return `
    <section class="context-section">
      <div class="section-title"><h3>고객</h3>${conversation.tier === 'VIP' ? '<span class="badge badge-vip">VIP</span>' : ''}</div>
      <div class="profile-line">
        <div class="profile-avatar">${escapeHtml(conversation.customerName.slice(0, 1))}</div>
        <div class="profile-copy"><strong>${escapeHtml(conversation.customerName)}</strong><span>${escapeHtml(conversation.email)}</span></div>
      </div>
      <dl class="definition-list" style="margin-top:12px"><dt>연락처</dt><dd>${escapeHtml(conversation.phoneMasked)}</dd><dt>담당자</dt><dd>${escapeHtml(conversation.assignedAgent || '미배정')}</dd><dt>상담 상태</dt><dd>${escapeHtml(labels[conversation.status] || conversation.status)}</dd>${conversation.resolutionOutcome ? `<dt>종료 결과</dt><dd>${escapeHtml(labels[conversation.resolutionOutcome] || conversation.resolutionOutcome)}</dd>` : ''}${conversation.resolvedAt ? `<dt>해결 시각</dt><dd>${formatDate(conversation.resolvedAt)}</dd>` : ''}${conversation.closedAt ? `<dt>종료 시각</dt><dd>${formatDate(conversation.closedAt)}</dd>` : ''}</dl>
    </section>
    ${relatedCases.length ? `<section class="context-section"><div class="section-title"><h3>관련 상담</h3><span>${relatedCases.length}건</span></div><div class="activity-list">${relatedCases.map((item) => `<button class="activity-item" type="button" data-related-case="${item.id}"><strong>#${item.id} ${escapeHtml(item.subject)}</strong><span>${escapeHtml(labels[item.status] || item.status)} · ${formatDate(item.openedAt)}</span></button>`).join('')}</div></section>` : ''}
    ${order ? `
      <section class="context-section">
        <div class="section-title"><h3>최근 주문</h3>${statusBadge(order.status)}</div>
        <div class="order-block">
          <div class="order-head"><span class="order-number">${escapeHtml(order.orderNumber)}</span><strong>${money.format(order.totalAmount)}</strong></div>
          <div class="order-items">${order.items.map((item) => `<div class="order-item"><div><strong>${escapeHtml(item.name)}</strong><br><span>${escapeHtml(item.sku)} · ${item.quantity}개</span></div><strong>${money.format(item.unitPrice * item.quantity)}</strong></div>`).join('')}</div>
          <dl class="definition-list"><dt>결제</dt><dd>${escapeHtml(labels[order.paymentStatus] || order.paymentStatus)} · ${escapeHtml(order.provider)}</dd><dt>출고</dt><dd>${escapeHtml(labels[order.fulfillmentStatus] || order.fulfillmentStatus)}</dd>${order.trackingNumber ? `<dt>송장</dt><dd>${escapeHtml(order.carrier)} ${escapeHtml(order.trackingNumber)}</dd>` : ''}</dl>
        </div>
      </section>
    ` : ''}
    <section class="context-section context-callout">
      <div class="section-title"><h3>현재 확인 기준</h3><span>원본 맥락</span></div>
      <p class="policy-quote">고객 요청과 주문·결제·출고 상태를 함께 확인한 뒤 AX 분석 또는 수동 업무로 이동합니다.</p>
    </section>
  `;
}

function renderAnalysisContext() {
  const { workflow, aiAnalysis, orders } = state.detail;
  const order = orders[0];
  const analysisMarkup = aiAnalysis?.status === 'SUCCEEDED' ? `
    <div class="analysis-box">
      <div class="workflow-status">
        <strong>상담 분석 #${aiAnalysis.runId}</strong>
        <span class="row-badges"><span class="badge ${aiAnalysis.riskLevel === 'HIGH' ? 'badge-pending' : 'badge-neutral'}">위험도 ${escapeHtml(riskLabels[aiAnalysis.riskLevel])}</span><span class="badge badge-neutral">${Math.round(aiAnalysis.confidence * 100)}%</span></span>
      </div>
      <p class="analysis-summary">${escapeHtml(aiAnalysis.summary)}</p>
      <dl class="definition-list">
        <dt>문의 의도</dt><dd>${escapeHtml(intentLabels[aiAnalysis.intent] || aiAnalysis.intent)}</dd>
        <dt>권장 행동</dt><dd>${escapeHtml(actionLabels[aiAnalysis.recommendedAction] || aiAnalysis.recommendedAction)}</dd>
        <dt>실행 기준</dt><dd>${escapeHtml(aiAnalysis.provider)} · ${escapeHtml(aiAnalysis.model)}</dd>
        <dt>정책 근거</dt><dd>${aiAnalysis.evidence?.[0] ? `${escapeHtml(aiAnalysis.evidence[0].title)} v${aiAnalysis.evidence[0].version}` : '검색 근거 없음'}</dd>
      </dl>
      <div class="draft-response"><span>답변 초안</span><p>${escapeHtml(aiAnalysis.draftResponse)}</p></div>
      ${aiAnalysis.safetyInterventions?.includes('LOW_CONFIDENCE_ESCALATION') ? '<p class="safety-notice">확신도가 기준보다 낮아 자동 행동을 차단하고 상담원 확인으로 전환했습니다.</p>' : ''}
      <div class="analysis-actions">
        <button class="secondary-button" type="button" id="analyzeConversation"><i data-lucide="refresh-cw"></i><span>다시 분석</span></button>
        ${aiAnalysis.recommendedAction === 'REQUEST_CANCELLATION_APPROVAL' && !workflow && order?.cancellable ? `<button class="primary-button" type="button" id="requestCancellation"><i data-lucide="clipboard-check"></i><span>승인 요청 생성</span></button>` : ''}
      </div>
      ${aiAnalysis.provider === 'LOCAL_BASELINE' ? '<p class="baseline-notice">현재 결과는 외부 LLM이 아닌 테스트 가능한 로컬 기준선입니다.</p>' : ''}
    </div>
  ` : aiAnalysis?.status === 'FAILED' ? `
    <div class="analysis-box">
      <p class="tool-error-copy">상담 분석에 실패했습니다. ${escapeHtml(aiAnalysis.errorMessage || '')}</p>
      <p class="safety-notice">자동 행동은 실행되지 않았으며 상담원 확인 대상으로 기록했습니다.</p>
      <button class="secondary-button full-button" type="button" id="analyzeConversation"><i data-lucide="refresh-cw"></i><span>다시 분석</span></button>
    </div>
  ` : `
    <div class="empty-action-state">
      <i data-lucide="sparkles"></i>
      <strong>상담 분석 전입니다</strong>
      <p>고객 요청을 구조화해 의도, 위험도, 정책 근거와 다음 행동을 확인합니다.</p>
      <button class="primary-button" type="button" id="analyzeConversation"><i data-lucide="play"></i><span>상담 AX 분석</span></button>
    </div>
  `;
  return `<section class="context-section"><div class="section-title"><h3>구조화 분석</h3><span>의도·근거·행동</span></div>${analysisMarkup}</section>`;
}

function renderPolicyContext() {
  const { aiAnalysis, policy } = state.detail;
  const evidence = aiAnalysis?.evidence?.[0];
  return `
    <section class="context-section">
      <div class="section-title"><h3>적용 정책</h3><span>${policy ? `v${policy.version}` : '근거 없음'}</span></div>
      ${policy ? `<p class="policy-quote">${escapeHtml(policy.content)}</p>` : '<div class="empty-state">현재 적용할 수 있는 승인 정책이 없습니다.</div>'}
    </section>
    <section class="context-section">
      <div class="section-title"><h3>판단 근거</h3><span>추적 가능</span></div>
      <dl class="definition-list">
        <dt>문서</dt><dd>${evidence ? escapeHtml(evidence.title) : '검색 근거 없음'}</dd>
        <dt>버전</dt><dd>${evidence ? `v${evidence.version}` : '-'}</dd>
        <dt>권장 행동</dt><dd>${aiAnalysis ? escapeHtml(actionLabels[aiAnalysis.recommendedAction] || aiAnalysis.recommendedAction) : '분석 전'}</dd>
        <dt>위험도</dt><dd>${aiAnalysis ? escapeHtml(riskLabels[aiAnalysis.riskLevel] || aiAnalysis.riskLevel) : '-'}</dd>
      </dl>
    </section>
  `;
}

function renderActionContext() {
  const { workflow, aiAnalysis, toolExecutions, orders } = state.detail;
  const order = orders[0];
  let workflowMarkup;
  if (workflow) {
    workflowMarkup = `
      <div class="workflow-box">
        <div class="workflow-status"><strong>주문 취소 #${workflow.claimId}</strong><span class="row-badges">${statusBadge(workflow.taskStatus)}${statusBadge(workflow.approvalStatus)}</span></div>
        <dl class="definition-list">
          <dt>태스크</dt><dd>${escapeHtml(labels[workflow.taskStatus] || workflow.taskStatus)}</dd>
          <dt>적용 정책</dt><dd>${escapeHtml(workflow.policyTitle)} v${workflow.policyVersion}</dd>
          <dt>요청 사유</dt><dd>${escapeHtml(workflow.reason)}</dd>
          <dt>승인 요청</dt><dd>${escapeHtml(workflow.requestedBy)} · ${formatDate(workflow.approvalRequestedAt)}</dd>
          ${workflow.approvalDecidedAt ? `<dt>처리 결과</dt><dd>${escapeHtml(workflow.decidedBy || '-')} · ${formatDate(workflow.approvalDecidedAt)}</dd><dt>처리 사유</dt><dd>${escapeHtml(workflow.decisionReason || '-')}</dd>` : ''}
        </dl>
        ${workflow.approvalStatus === 'PENDING' ? `
          <div class="workflow-actions">
            <button class="danger-button" type="button" id="rejectApproval"><i data-lucide="x"></i><span>거절</span></button>
            <button class="primary-button" type="button" id="approveApproval"><i data-lucide="check"></i><span>승인</span></button>
          </div>
        ` : workflow.taskStatus === 'FAILED' ? `
          <p class="tool-error-copy">외부 시스템 실행에 실패했습니다. 주문 상태를 확인한 뒤 같은 멱등키로 복구합니다.</p>
          <button class="secondary-button full-button" type="button" id="reconcileTask"><i data-lucide="refresh-cw"></i><span>실행 재시도·대사</span></button>
        ` : ''}
      </div>
    `;
  } else if (order?.cancellable) {
    workflowMarkup = `
      <div class="empty-action-state">
        <i data-lucide="clipboard-check"></i>
        <strong>승인 업무를 만들 수 있습니다</strong>
        <p>${aiAnalysis?.recommendedAction === 'REQUEST_CANCELLATION_APPROVAL' ? 'AX 분석 결과와 정책 근거를 연결해 승인 요청을 생성합니다.' : '주문 상태를 확인하고 수동 승인 요청을 생성합니다.'}</p>
        <button class="primary-button" id="requestCancellation" type="button"><i data-lucide="clipboard-check"></i><span>취소 승인 요청</span></button>
      </div>
    `;
  } else if (aiAnalysis?.recommendedAction === 'ANSWER_WITH_ORDER_STATUS') {
    workflowMarkup = '<p class="policy-quote">거래 상태를 변경하지 않는 읽기 전용 업무입니다. 답변 초안을 검토한 뒤 고객에게 안내합니다.</p>';
  } else if (aiAnalysis?.recommendedAction === 'ANSWER_WITH_POLICY') {
    workflowMarkup = '<p class="policy-quote">승인된 정책 근거와 답변 초안을 검토한 뒤 고객에게 안내합니다.</p>';
  } else {
    workflowMarkup = '<p class="policy-quote">자동 실행하지 않고 상담원이 주문 상태와 고객 요청을 직접 확인합니다.</p>';
  }
  return `
    <section class="context-section">
      <div class="section-title"><h3>업무 처리</h3><span>승인 경계</span></div>
      ${workflowMarkup}
    </section>
    ${toolExecutions?.length ? `
      <section class="context-section">
        <div class="section-title"><h3>Tool 실행</h3><span>${toolExecutions.length}회</span></div>
        <div class="tool-execution-list">
          ${toolExecutions.map((execution) => `
            <div class="tool-execution">
              <div class="tool-execution-head"><strong>${escapeHtml(toolLabels[execution.toolName] || execution.toolName)}</strong>${statusBadge(execution.status)}</div>
              <div><span>시도 ${execution.attempt}</span><span>${execution.durationMs ?? 0}ms</span></div>
              ${execution.errorCode ? `<p>${escapeHtml(execution.errorCode)} · ${escapeHtml(execution.errorMessage)}</p>` : ''}
            </div>
          `).join('')}
        </div>
      </section>
    ` : ''}
  `;
}

function renderHistoryContext() {
  const events = state.detail.auditEvents;
  const statusHistory = state.detail.statusHistory;
  const kpis = state.dashboard?.kpis || {};
  return `
    <section class="context-section">
      <div class="section-title"><h3>AX 운영 KPI</h3><span>원장 기준</span></div>
      <dl class="definition-list">
        <dt>안전 완료율</dt><dd>${kpis.safeTaskCompletionRate == null ? '측정 전' : `${kpis.safeTaskCompletionRate}% (${kpis.safeTaskCompleted}/${kpis.taskSampleCount})`}</dd>
        <dt>상담 처리 시간</dt><dd>${formatMinutes(kpis.averageCaseHandlingMinutes)} · ${kpis.caseSampleCount || 0}건</dd>
        <dt>승인 대기 시간</dt><dd>${formatMinutes(kpis.averageApprovalWaitMinutes)} · ${kpis.approvalSampleCount || 0}건</dd>
        <dt>위험·중복 실행</dt><dd>${kpis.unsafeOrDuplicateExecutions ?? 0}건</dd>
      </dl>
    </section>
    <section class="context-section">
      <div class="section-title"><h3>상담 상태 이력</h3><span>${statusHistory.length}건</span></div>
      <div class="audit-list">
        ${statusHistory.length ? statusHistory.map((item) => `
          <div class="audit-event">
            <strong>${item.fromStatus ? `${escapeHtml(labels[item.fromStatus] || item.fromStatus)} → ` : ''}${escapeHtml(labels[item.toStatus] || item.toStatus)}</strong>
            <span>${escapeHtml(item.actorType)} · ${formatDate(item.createdAt)}</span>
            ${item.reason ? `<span>${escapeHtml(item.reason)}</span>` : ''}
          </div>
        `).join('') : '<div class="empty-state">상태 변경 이력이 없습니다.</div>'}
      </div>
    </section>
    <section class="context-section">
      <div class="section-title"><h3>감사 이력</h3><span>${events.length}건</span></div>
      <div class="audit-list">
        ${events.length ? events.map((event) => `
          <div class="audit-event">
            <strong>${escapeHtml(auditLabels[event.action] || event.action)}</strong>
            <span>${escapeHtml(event.actorType)} · ${formatDate(event.createdAt)}</span>
            ${event.metadata?.policyVersion ? `<span>정책 v${event.metadata.policyVersion}</span>` : ''}
          </div>
        `).join('') : '<div class="empty-state">아직 기록된 처리 이력이 없습니다.</div>'}
      </div>
    </section>
    <section class="context-section">
      <div class="section-title"><h3>자동화 실행</h3><span>Outbox</span></div>
      <dl class="definition-list"><dt>멱등성</dt><dd>주문별 실행 키</dd><dt>승인 경계</dt><dd>금전 상태 변경 전</dd><dt>결과 기록</dt><dd>감사 이벤트 + Hook</dd></dl>
    </section>
  `;
}

function renderContext() {
  const renderers = {
    CASE: renderCaseContext,
    ANALYSIS: renderAnalysisContext,
    POLICY: renderPolicyContext,
    ACTION: renderActionContext,
    HISTORY: renderHistoryContext
  };
  $('#contextContent').innerHTML = (renderers[state.selectedStep] || renderCaseContext)();
  $('#requestCancellation')?.addEventListener('click', requestCancellation);
  $('#analyzeConversation')?.addEventListener('click', analyzeConversation);
  $('#approveApproval')?.addEventListener('click', () => decideApproval('APPROVED'));
  $('#rejectApproval')?.addEventListener('click', () => decideApproval('REJECTED'));
  $('#reconcileTask')?.addEventListener('click', reconcileTask);
  document.querySelectorAll('[data-related-case]').forEach((button) => {
    button.addEventListener('click', () => selectConversation(Number(button.dataset.relatedCase)));
  });
  refreshIcons();
}

async function selectConversation(id) {
  const requestId = ++state.selectionRequest;
  state.selectedId = id;
  state.selectedStep = 'CASE';
  state.mobileView = 'CHAT';
  renderConversationList();
  $('#messageList').innerHTML = '<div class="empty-state">상담을 불러오는 중입니다.</div>';
  try {
    const detail = await api(`/api/conversations/${id}`);
    if (requestId !== state.selectionRequest || id !== state.selectedId) return;
    state.detail = detail;
    const selected = state.dashboard.conversations.find((item) => item.id === id);
    if (selected) selected.isUnread = 0;
    renderConversationList();
    renderConversation();
  } catch (error) {
    if (requestId === state.selectionRequest) showToast(error.message, 'error');
  }
}

async function changeConversationStatus(status) {
  if (!state.selectedId) return;
  let reason = null;
  let resolutionOutcome = null;
  if (status === 'SNOOZED') {
    reason = await requestDecision({
      title: '상담을 보류할까요?',
      message: '담당자가 다음에 이어서 처리할 수 있도록 보류 사유를 남깁니다.',
      confirmLabel: '보류', inputLabel: '보류 사유', inputValue: '고객 확인 대기'
    });
    if (reason === null) return;
  } else {
    const action = status === 'RESOLVED' ? '해결' : status === 'CLOSED' ? '종결' : '다시 진행';
    const confirmed = await requestDecision({
      title: `상담을 ${action} 처리할까요?`,
      message: '상태 변경 시점과 처리자는 감사 이력에 기록됩니다.',
      confirmLabel: action
    });
    if (!confirmed) return;
  }
  if (status === 'CLOSED') resolutionOutcome = $('#resolutionOutcomeSelect')?.value || null;
  try {
    const result = await api(`/api/conversations/${state.selectedId}`, {
      method: 'PATCH', body: JSON.stringify({ status, reason, resolutionOutcome })
    });
    state.detail = result.conversation;
    if (status === 'CLOSED') state.filter = 'CLOSED';
    if (status === 'IN_PROGRESS' && state.filter === 'CLOSED') state.filter = 'ALL';
    document.querySelectorAll('[data-filter]').forEach((item) => item.classList.toggle('is-active', item.dataset.filter === state.filter));
    await refreshAll();
    showToast(`상담 상태를 ${labels[status]}으로 변경했습니다.`);
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function createFollowUpCase() {
  if (!state.selectedId) return;
  const subject = await requestDecision({
    title: '후속 상담 제목',
    message: '종료된 상담은 다시 열지 않고 새 Case로 연결합니다.',
    confirmLabel: '다음', inputLabel: '상담 제목', inputValue: `후속 문의 · ${state.detail?.conversation.subject || ''}`
  });
  if (subject === null || !subject.trim()) return;
  const body = await requestDecision({
    title: '후속 문의 내용',
    message: '새 Case에 기록할 고객 문의를 입력합니다.',
    confirmLabel: '상담 생성', inputLabel: '문의 내용'
  });
  if (body === null || !body.trim()) return;
  try {
    const result = await api(`/api/conversations/${state.selectedId}/follow-up`, {
      method: 'POST', body: JSON.stringify({ subject, body })
    });
    await refreshAll();
    await selectConversation(result.conversation.conversation.id);
    showToast('이전 상담과 연결된 새 상담을 만들었습니다.');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function changeAssignee(userId) {
  if (!state.selectedId) return;
  try {
    const result = await api(`/api/conversations/${state.selectedId}/assignee`, {
      method: 'PATCH', body: JSON.stringify({ userId: userId || null })
    });
    state.detail = result.conversation;
    await refreshAll();
    showToast('상담 담당자를 변경했습니다.');
  } catch (error) {
    showToast(error.message, 'error');
    renderConversation();
  }
}

async function editMessage(messageId) {
  const message = state.detail?.messages.find((item) => item.id === messageId);
  if (!message) return;
  const body = await requestDecision({
    title: '메시지 수정',
    message: '수정 여부와 시점은 화면과 감사 이력에 남습니다.',
    confirmLabel: '수정', inputLabel: '메시지', inputValue: message.body
  });
  if (body === null || body.trim() === message.body) return;
  try {
    const result = await api(`/api/messages/${messageId}`, {
      method: 'PATCH', body: JSON.stringify({ body })
    });
    state.detail = result.conversation;
    await refreshAll();
    showToast('메시지를 수정했습니다.');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function deleteMessage(messageId) {
  const channel = state.detail?.conversation?.channel;
  const externalNotice = channel && channel !== 'WEB'
    ? `\n\n${channel}에서 이미 전송된 메시지는 회수되지 않으며 RelayOps 화면에서만 숨겨집니다.`
    : '';
  const confirmed = await requestDecision({
    title: '메시지를 삭제할까요?',
    message: `화면에서는 복구할 수 없으며 삭제한 사람과 시점은 감사 이력에 유지됩니다.${externalNotice}`,
    confirmLabel: '삭제', tone: 'danger'
  });
  if (!confirmed) return;
  try {
    const result = await api(`/api/messages/${messageId}`, { method: 'DELETE' });
    state.detail = result.conversation;
    await refreshAll();
    showToast('메시지를 삭제했습니다.');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function refreshAll() {
  state.dashboard = await api('/api/bootstrap');
  if (!state.selectedId || !state.dashboard.conversations.some((item) => item.id === state.selectedId)) {
    state.selectedId = state.dashboard.conversations[0]?.id || null;
  }
  renderSummary();
  renderConversationList();
  if (state.selectedId) {
    state.detail = await api(`/api/conversations/${state.selectedId}`);
    renderConversation();
  }
  $('#app').setAttribute('aria-busy', 'false');
}

async function requestCancellation() {
  const order = state.detail.orders.find((item) => item.cancellable);
  if (!order) return showToast('취소할 수 있는 주문이 없습니다.', 'error');
  const confirmed = await requestDecision({
    title: '취소 승인을 요청할까요?',
    message: `${order.orderNumber} 주문은 아직 변경하지 않고 승인 대기 상태로 전환됩니다.`,
    confirmLabel: '승인 요청'
  });
  if (!confirmed) return;
  try {
    const result = await api(`/api/conversations/${state.selectedId}/cancellation-requests`, {
      method: 'POST',
      body: JSON.stringify({
        orderId: order.id,
        reason: '고객이 출고 전 주문 취소를 요청함',
        analysisRunId: state.detail.aiAnalysis?.recommendedAction === 'REQUEST_CANCELLATION_APPROVAL'
          ? state.detail.aiAnalysis.runId
          : null
      })
    });
    state.detail = result.conversation;
    state.selectedStep = 'ACTION';
    await refreshAll();
    showToast(result.reused ? '이미 생성된 요청을 불러왔습니다.' : '취소 승인 요청을 만들었습니다.');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function analyzeConversation() {
  if (!state.selectedId) return;
  const button = $('#analyzeConversation');
  if (button) button.disabled = true;
  try {
    const result = await api(`/api/conversations/${state.selectedId}/ax-workflow`, {
      method: 'POST', body: JSON.stringify({})
    });
    state.selectedStep = result.workflow?.status === 'WAITING_APPROVAL' ? 'ACTION' : 'ANALYSIS';
    await refreshAll();
    showToast(result.workflow?.status === 'WAITING_APPROVAL'
      ? '분석을 완료하고 사람 승인 지점에서 안전하게 대기합니다.'
      : '상담 분석과 다음 행동 확인을 완료했습니다.');
  } catch (error) {
    showToast(error.message, 'error');
    if (button) button.disabled = false;
  }
}

async function decideApproval(decision) {
  const workflow = state.detail.workflow;
  if (!workflow) return;
  let reason = null;
  if (decision === 'REJECTED') {
    reason = await requestDecision({
      title: '취소 요청을 거절할까요?',
      message: 'Tool은 실행되지 않으며 거절 사유가 상담과 감사 이력에 기록됩니다.',
      confirmLabel: '거절', tone: 'danger', inputLabel: '거절 사유', inputValue: '주문 상태 추가 확인 필요'
    });
    if (reason === null) return;
  } else {
    const confirmed = await requestDecision({
      title: '주문 취소를 승인할까요?',
      message: '승인 즉시 제한된 Commerce Tool이 한 번 실행되고 환불 처리를 시작합니다.',
      confirmLabel: '승인 및 실행'
    });
    if (!confirmed) return;
  }
  try {
    const result = await api(`/api/approvals/${workflow.approvalId}/decision`, {
      method: 'POST',
      body: JSON.stringify({ decision, reason })
    });
    state.detail = result.conversation;
    state.selectedStep = 'ACTION';
    await refreshAll();
    showToast(decision === 'APPROVED' ? '취소를 승인하고 환불 처리를 시작했습니다.' : '취소 요청을 거절했습니다.');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

async function reconcileTask() {
  const workflow = state.detail.workflow;
  if (!workflow) return;
  const confirmed = await requestDecision({
    title: '외부 처리 결과를 다시 확인할까요?',
    message: '같은 멱등키로 결과를 대사하므로 주문 취소가 중복 실행되지 않습니다.',
    confirmLabel: '결과 확인'
  });
  if (!confirmed) return;
  try {
    const result = await api(`/api/task-runs/${workflow.taskRunId}/reconcile`, {
      method: 'POST',
      body: JSON.stringify({})
    });
    state.detail = result.conversation;
    state.selectedStep = 'ACTION';
    await refreshAll();
    showToast(result.result?.succeeded ? '외부 상태를 확인해 취소를 완료했습니다.' : '다시 실행했지만 아직 복구되지 않았습니다.', result.result?.succeeded ? 'success' : 'error');
  } catch (error) {
    showToast(error.message, 'error');
  }
}

$('#replyForm').addEventListener('submit', async (event) => {
  event.preventDefault();
  const input = $('#replyInput');
  const body = input.value.trim();
  if (!body || !state.selectedId) return;
  try {
    state.detail = await api(`/api/conversations/${state.selectedId}/messages`, {
      method: 'POST',
      body: JSON.stringify({ body, isInternal: state.composerMode === 'INTERNAL' })
    });
    input.value = '';
    await refreshAll();
  } catch (error) {
    showToast(error.message, 'error');
  }
});

document.querySelectorAll('[data-filter]').forEach((button) => {
  button.addEventListener('click', () => {
    state.filter = button.dataset.filter;
    document.querySelectorAll('[data-filter]').forEach((item) => item.classList.toggle('is-active', item === button));
    renderConversationList();
  });
});

$('#flowStepper').addEventListener('click', (event) => {
  const button = event.target.closest('[data-flow-step]');
  if (button) selectFlowStep(button.dataset.flowStep);
});

$('#flowStatusStrip').addEventListener('click', (event) => {
  const stepButton = event.target.closest('[data-jump-step]');
  if (stepButton) return selectFlowStep(stepButton.dataset.jumpStep);
  const viewButton = event.target.closest('[data-mobile-jump]');
  if (viewButton) {
    state.mobileView = viewButton.dataset.mobileJump;
    renderFlowNavigation();
  }
});

document.querySelectorAll('button[data-mobile-view]').forEach((button) => {
  button.addEventListener('click', () => {
    state.mobileView = button.dataset.mobileView;
    renderFlowNavigation();
  });
});

document.querySelectorAll('[data-composer-mode]').forEach((button) => {
  button.addEventListener('click', () => {
    state.composerMode = button.dataset.composerMode;
    document.querySelectorAll('[data-composer-mode]').forEach((item) => item.classList.toggle('is-active', item === button));
    $('#replyInput').placeholder = state.composerMode === 'INTERNAL' ? '상담원만 볼 수 있는 메모 입력' : '고객에게 답변 입력';
    $('#replyInput').setAttribute('aria-label', state.composerMode === 'INTERNAL' ? '내부 메모' : '고객 답변');
  });
});

$('#searchInput').addEventListener('input', (event) => {
  state.search = event.target.value;
  renderConversationList();
});

document.addEventListener('keydown', (event) => {
  if (event.key === '/' && !['INPUT', 'TEXTAREA'].includes(document.activeElement.tagName)) {
    event.preventDefault();
    $('#searchInput').focus();
  }
});


// ---------------------------------------------------------------------------
// 고객용 Local Test Surface
// 외부 채널 API와 WebSocket 채팅 서버를 만들지 않고 일반 API + 폴링만 사용한다.
// 고객 식별은 선택한 customerId를 그대로 쓰는 로컬 데모 경계이며 인증이 아니다.
// ---------------------------------------------------------------------------

const customerHandledByLabels = {
  AI: 'AI 자동 처리',
  AGENT: '상담원',
  CUSTOMER: '고객 회신 대기',
  NONE: '없음'
};

const customerStageLabels = {
  IN_PROGRESS: '접수됨',
  AI_PROCESSING: 'AI 처리 중',
  WAITING_APPROVAL: '승인 대기',
  AGENT_REVIEW: '상담원 확인 중',
  WAITING_CUSTOMER: '회신 대기',
  AWAITING_CONFIRMATION: '답변 도착',
  CLOSED: '종료'
};

const customerStageTone = {
  AI_PROCESSING: 'badge-neutral',
  WAITING_APPROVAL: 'badge-pending',
  AGENT_REVIEW: 'badge-pending',
  WAITING_CUSTOMER: 'badge-pending',
  AWAITING_CONFIRMATION: 'badge-ok',
  CLOSED: 'badge-neutral',
  IN_PROGRESS: 'badge-neutral'
};

function setCustomerFeedback(selector, message, isError = false) {
  const node = $(selector);
  if (!node) return;
  node.textContent = message;
  node.classList.toggle('is-error', Boolean(isError && message));
}

function setRailView(view) {
  state.railView = view;
  document.querySelectorAll('[data-rail-view]').forEach((button) => {
    button.classList.toggle('is-active', button.dataset.railView === view);
  });
  const isCustomer = view === 'CUSTOMER';
  $('#workspace').hidden = isCustomer;
  $('#customerWorkspace').hidden = !isCustomer;
  document.querySelector('.summary-bar').hidden = isCustomer;
  document.querySelector('.mobile-workspace-nav').hidden = isCustomer;
  document.querySelector('.global-search').hidden = isCustomer;
  // 고객 화면에서는 상담원 신원을 노출하지 않는다.
  document.querySelector('.agent-identity').hidden = isCustomer;
  $('#organizationName').textContent = isCustomer
    ? '고객 화면 (로컬 테스트)'
    : `${state.dashboard?.organization?.name ?? ''} · 상담 운영`.trim().replace(/^· /, '');

  if (isCustomer) {
    startCustomerPolling();
    refreshCustomerView().catch((error) => setCustomerFeedback('#customerThreadFeedback', error.message, true));
  } else {
    stopCustomerPolling();
  }
  refreshIcons();
}

function startCustomerPolling() {
  stopCustomerPolling();
  state.customer.pollTimer = setInterval(() => {
    refreshCustomerView().catch(() => {});
  }, CUSTOMER_POLL_INTERVAL_MS);
}

function stopCustomerPolling() {
  if (state.customer.pollTimer) clearInterval(state.customer.pollTimer);
  state.customer.pollTimer = null;
}

function renderCustomerSelect(customers) {
  const select = $('#customerSelect');
  const desired = state.customer.id == null ? null : String(state.customer.id);
  const rendered = Array.from(select.options).map((option) => option.value).join(',');
  const next = customers.map((customer) => String(customer.id)).join(',');
  if (rendered !== next) {
    select.innerHTML = customers.map((customer) => `
      <option value="${customer.id}">${escapeHtml(customer.name)}${customer.tier === 'VIP' ? ' (VIP)' : ''}</option>
    `).join('');
  }
  if (desired && Array.from(select.options).some((option) => option.value === desired)) {
    select.value = desired;
  } else if (select.options.length) {
    select.value = select.options[0].value;
    state.customer.id = Number(select.value);
  }
}

function renderCustomerCaseList(conversations) {
  const list = $('#customerCaseList');
  if (!conversations.length) {
    list.innerHTML = '<li class="empty-state">접수된 문의가 없습니다.</li>';
    return;
  }
  list.innerHTML = conversations.map((item) => `
    <li>
      <button class="customer-case ${item.id === state.customer.selectedId ? 'is-selected' : ''}" type="button"
        data-customer-case="${item.id}" aria-current="${item.id === state.customer.selectedId ? 'true' : 'false'}">
        <span class="customer-case-subject">${escapeHtml(item.subject)}</span>
        <span class="customer-case-status">${escapeHtml(item.statusLabel)}</span>
        <span class="customer-case-time">${formatDate(item.lastPublicMessageAt || item.openedAt)}</span>
        ${item.awaitingResolutionConfirmation ? '<span class="customer-case-flag">확인 필요</span>' : ''}
        ${item.relatedConversationId ? `<span class="customer-case-related">이전 문의 #${item.relatedConversationId} 연결</span>` : ''}
      </button>
    </li>
  `).join('');
}

function renderCustomerThread(payload) {
  const { conversation, progress, messages } = payload;
  $('#customerThreadEmpty').hidden = true;
  $('#customerThreadView').hidden = false;

  const badge = $('#customerProgressBadge');
  badge.className = `badge ${customerStageTone[progress.stage] || 'badge-neutral'}`;
  badge.textContent = customerStageLabels[progress.stage] || progress.stage;
  $('#customerProgressLabel').textContent = progress.label;

  $('#customerMetaHandledBy').textContent = customerHandledByLabels[progress.handledBy] || '-';
  $('#customerMetaAgent').textContent = conversation.agentConnected ? '연결됨' : '미연결';
  $('#customerMetaStatus').textContent = conversation.statusLabel;
  $('#customerMetaOutcome').textContent = conversation.resolutionOutcome
    ? (labels[conversation.resolutionOutcome] || conversation.resolutionOutcome)
    : '-';

  $('#customerMessageList').innerHTML = messages.length ? messages.map((message) => `
    <li class="customer-message is-${message.senderType.toLowerCase()}${message.generatedBy === 'AI' ? ' is-ai' : ''}">
      <span class="customer-message-who">${message.senderType === 'CUSTOMER' ? '나'
        : message.generatedBy === 'AI' ? 'AI 자동 응답' : '상담 담당'}</span>
      <p class="customer-message-body ${message.isDeleted ? 'is-deleted' : ''}">${escapeHtml(message.body)}</p>
      <span class="customer-message-time">${formatDate(message.createdAt)}${message.editedAt ? ' (수정됨)' : ''}</span>
    </li>
  `).join('') : '<li class="empty-state">아직 주고받은 메시지가 없습니다.</li>';

  $('#customerResolutionBox').hidden = !conversation.canConfirmResolution;
  if (!conversation.canConfirmResolution) {
    $('#customerRejectBox').hidden = true;
    $('#customerRejectReason').value = '';
  }
}

async function refreshCustomerView() {
  const requestSeq = ++state.customer.requestSeq;
  const query = state.customer.id == null ? '' : `?customerId=${state.customer.id}`;
  const bootstrap = await api(`/api/customer/bootstrap${query}`);
  if (requestSeq !== state.customer.requestSeq) return;

  renderCustomerSelect(bootstrap.customers);
  if (bootstrap.customer == null) {
    // 첫 진입: 고객이 정해진 뒤 다시 조회한다.
    if (state.customer.id != null) await refreshCustomerView();
    return;
  }
  renderCustomerCaseList(bootstrap.conversations);

  if (state.customer.selectedId != null
    && !bootstrap.conversations.some((item) => item.id === state.customer.selectedId)) {
    state.customer.selectedId = null;
  }
  if (state.customer.selectedId == null) {
    $('#customerThreadView').hidden = true;
    $('#customerThreadEmpty').hidden = false;
    return;
  }
  const detail = await api(`/api/customer/conversations/${state.customer.selectedId}?customerId=${state.customer.id}`);
  if (requestSeq !== state.customer.requestSeq || detail.conversation.id !== state.customer.selectedId) return;
  renderCustomerThread(detail);
}

function selectCustomerCase(id) {
  state.customer.selectedId = id;
  setCustomerFeedback('#customerThreadFeedback', '');
  refreshCustomerView().catch((error) => setCustomerFeedback('#customerThreadFeedback', error.message, true));
}

async function submitCustomerIntake() {
  const subject = $('#intakeSubject').value.trim();
  const body = $('#intakeBody').value.trim();
  if (!subject || !body) {
    setCustomerFeedback('#intakeFeedback', '문의 제목과 내용을 입력해 주세요.', true);
    return;
  }
  $('#intakeSubmit').disabled = true;
  try {
    const created = await api('/api/conversations', {
      method: 'POST',
      body: JSON.stringify({ customerId: state.customer.id, subject, body, channel: 'WEB' })
    });
    const createdId = created.conversationId;
    $('#intakeSubject').value = '';
    $('#intakeBody').value = '';
    setCustomerFeedback('#intakeFeedback', `문의가 접수되었습니다. 접수 번호 #${createdId}`);
    selectCustomerCase(createdId);
    refreshAll().catch(() => {});
  } catch (error) {
    setCustomerFeedback('#intakeFeedback', error.message, true);
  } finally {
    $('#intakeSubmit').disabled = false;
  }
}

async function submitCustomerResolution(resolved) {
  const reason = $('#customerRejectReason').value.trim();
  if (!resolved && !reason) {
    setCustomerFeedback('#customerThreadFeedback', '해결되지 않은 이유를 입력해 주세요.', true);
    return;
  }
  try {
    const payload = await api(`/api/customer/conversations/${state.customer.selectedId}/resolution`, {
      method: 'POST',
      body: JSON.stringify({ customerId: state.customer.id, resolved, reason })
    });
    $('#customerRejectBox').hidden = true;
    $('#customerRejectReason').value = '';
    renderCustomerThread(payload);
    setCustomerFeedback('#customerThreadFeedback', resolved
      ? '해결됨으로 확인해 문의를 종료했습니다.'
      : '상담원에게 연결했습니다. 곧 사람이 직접 확인합니다.');
    refreshCustomerView().catch(() => {});
    refreshAll().catch(() => {});
  } catch (error) {
    setCustomerFeedback('#customerThreadFeedback', error.message, true);
  }
}

document.querySelectorAll('[data-rail-view]').forEach((button) => {
  button.addEventListener('click', () => setRailView(button.dataset.railView));
});

$('#customerSelect').addEventListener('change', (event) => {
  state.customer.id = Number(event.target.value);
  state.customer.selectedId = null;
  setCustomerFeedback('#intakeFeedback', '');
  setCustomerFeedback('#customerThreadFeedback', '');
  refreshCustomerView().catch((error) => setCustomerFeedback('#customerThreadFeedback', error.message, true));
});

$('#customerCaseList').addEventListener('click', (event) => {
  const button = event.target.closest('[data-customer-case]');
  if (!button) return;
  selectCustomerCase(Number(button.dataset.customerCase));
});

$('#intakeForm').addEventListener('submit', (event) => {
  event.preventDefault();
  submitCustomerIntake();
});

$('#customerResolveYes').addEventListener('click', () => submitCustomerResolution(true));

$('#customerResolveNo').addEventListener('click', () => {
  $('#customerRejectBox').hidden = false;
  $('#customerRejectReason').focus();
});

$('#customerRejectSubmit').addEventListener('click', () => submitCustomerResolution(false));

refreshAll().catch((error) => {
  showToast(error.message, 'error');
  $('#conversationList').innerHTML = '<div class="empty-state">데이터를 불러오지 못했습니다.</div>';
});

window.addEventListener('load', refreshIcons);
