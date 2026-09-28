function includesAny(text, terms) {
  return terms.some((term) => text.includes(term));
}

function classifyIntent(text) {
  if (includesAny(text, ['정책', '규정', '관련 기준', '가능한 기간', '기간은'])) {
    return { intent: 'POLICY_QUESTION', confidence: 0.88 };
  }
  if (includesAny(text, ['취소', '주문 취소', '결제 취소', '없던 일', '안 받게', '받지 않을'])) {
    return { intent: 'ORDER_CANCELLATION', confidence: 0.96 };
  }
  if (includesAny(text, ['배송', '도착', '송장', '택배', '어디쯤', '언제 와'])) {
    return { intent: 'SHIPPING_STATUS', confidence: 0.94 };
  }
  if (includesAny(text, ['가능한가', '가능할까요'])) return { intent: 'POLICY_QUESTION', confidence: 0.78 };
  return { intent: 'OTHER', confidence: 0.45 };
}

// 이 문장은 자동 답변으로 고객에게 그대로 전송된다(FR-114).
// 내부 상태 코드를 노출하지 않도록 고객용 표현으로 변환한다.
const CUSTOMER_FULFILLMENT_LABELS = {
  UNFULFILLED: '출고 준비 전',
  READY: '출고 준비 완료',
  SHIPPED: '배송 중',
  DELIVERED: '배송 완료',
  CANCELED: '취소 완료'
};

export function customerFulfillmentLabel(status) {
  return CUSTOMER_FULFILLMENT_LABELS[status] || '확인 중';
}

function shippingDraft(order) {
  if (!order) return '연결된 주문을 찾지 못했습니다. 상담원이 주문 정보를 확인하겠습니다.';
  const label = customerFulfillmentLabel(order.fulfillmentStatus);
  if (order.trackingNumber) {
    return `${order.orderNumber} 주문은 ${label} 상태입니다. ${order.carrier || '택배사'} 송장번호는 ${order.trackingNumber}입니다.`;
  }
  return `${order.orderNumber} 주문은 현재 ${label} 상태이며 아직 송장이 등록되지 않았습니다.`;
}

export class LocalSupportAnalysisProvider {
  name = 'LOCAL_BASELINE';
  model = 'deterministic-v1';
  promptVersion = 'support-analysis-v1';

  async analyze({ messages, order }) {
    const customerMessages = messages.filter((message) => message.senderType === 'CUSTOMER' && !message.isInternal);
    const latestCustomerMessage = customerMessages.at(-1)?.body || '';
    const combined = customerMessages.map((message) => message.body).join(' ');
    const { intent, confidence } = classifyIntent(combined);

    let riskLevel = 'MEDIUM';
    let recommendedAction = 'ESCALATE';
    let requiresApproval = false;
    let draftResponse = '상담원이 문의 내용을 확인한 뒤 안내드리겠습니다.';

    if (intent === 'ORDER_CANCELLATION') {
      riskLevel = 'HIGH';
      if (order?.cancellable) {
        requiresApproval = true;
        recommendedAction = 'REQUEST_CANCELLATION_APPROVAL';
        draftResponse = `${order.orderNumber} 주문은 출고 전 상태입니다. 상담원 승인 후 취소를 처리하고 결과를 안내드리겠습니다.`;
      } else {
        requiresApproval = false;
        recommendedAction = 'ESCALATE';
        draftResponse = order
          ? `${order.orderNumber} 주문은 현재 취소 가능한 상태가 아닙니다. 상담원이 반품 또는 별도 처리 방법을 확인하겠습니다.`
          : '연결된 주문을 찾지 못했습니다. 상담원이 주문 정보를 확인하겠습니다.';
      }
    } else if (intent === 'SHIPPING_STATUS') {
      riskLevel = 'LOW';
      recommendedAction = 'ANSWER_WITH_ORDER_STATUS';
      draftResponse = shippingDraft(order);
    } else if (intent === 'POLICY_QUESTION') {
      riskLevel = 'LOW';
      recommendedAction = 'ANSWER_WITH_POLICY';
      draftResponse = '승인된 정책 근거를 확인해 안내드리겠습니다.';
    }

    return {
      intent,
      confidence,
      summary: latestCustomerMessage ? `고객 요청: ${latestCustomerMessage}` : '분석할 고객 메시지가 없습니다.',
      riskLevel,
      recommendedAction,
      requiresApproval,
      draftResponse
    };
  }
}
