package com.relayops.crm.caution;

/**
 * 자동화 제외 판단 한 곳(설계서 부록 B-3). 기존 제외 칸(customers.automation_excluded: 방문자 고객 등)과 CS 팀장의 활성 주의 표시 중
 * 하나라도 있으면 자동 판촉·자동 사과·자동 보상·자동 답변을 하지 않는다. 주의 표시를 해제해도 기존 제외 칸은 그대로 남는다.
 * 권리 처리(주문·환불·일반 상담)는 이 판단을 쓰지 않는다.
 */
public final class CustomerCaution {
    /** 자리표시자 두 개: 회사, 고객. 결과는 boolean 하나. */
    public static final String AUTOMATION_EXCLUDED_SQL = """
            SELECT c.automation_excluded OR EXISTS (SELECT 1 FROM customer_caution_flags f
                WHERE f.organization_id = c.organization_id AND f.customer_id = c.id AND f.status = 'ACTIVE')
            FROM customers c WHERE c.organization_id = ? AND c.id = ?""";

    private CustomerCaution() {
    }
}
