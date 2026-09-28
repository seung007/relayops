package com.relayops.ax;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 검색어는 V9 정책 제목에 실제로 있는 낱말이어야 근거가 잡힌다. */
class PolicyQueryTest {
    @Test
    void mapsCustomerWordsToPolicyTitleTerms() {
        assertThat(AiOrchestrationService.policyQuery("주문한 상품 언제 발송되나요? 배송이 늦어요")).isEqualTo("배송");
        assertThat(AiOrchestrationService.policyQuery("제주도 배송비 얼마예요")).isEqualTo("배송 요금");
        assertThat(AiOrchestrationService.policyQuery("반품했는데 환불 언제 돼요")).isEqualTo("환불");
        assertThat(AiOrchestrationService.policyQuery("단순변심 반품 가능한가요")).isEqualTo("반품");
        assertThat(AiOrchestrationService.policyQuery("주문 취소해주세요")).isEqualTo("취소");
    }
}
