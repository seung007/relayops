package com.relayops.api;

public record Actor(long organizationId, Long actorId, ActorType type, Role role) {
    public enum ActorType { CUSTOMER, USER, SYSTEM }
    // CX_MANAGER(CS/CX 관리자)·PLANNER(기획자)는 ADR-053(설계 v6 D2). 능력별 검사는 CONTRACTS 10.4
    // OWNER(대표)·MARKETER(마케팅 담당자)는 직원 6종(설계서 3부 1장). 값이 없으면 6종 역할로 부를 때 valueOf가 실패한다.
    public enum Role { OWNER, ADMIN, MANAGER, AGENT, CX_MANAGER, PLANNER, MARKETER, CUSTOMER, SYSTEM }

    /** 고객 가치 정보(누적 구매액·공헌이익·가치 등급·VIP 기준)는 대표·운영 관리자·마케팅 담당자만 본다(결정사항 D31, 설계서 1부 고객 가치 허용 목록). */
    public boolean canSeeCustomerValue() {
        return role == Role.OWNER || role == Role.ADMIN || role == Role.MARKETER;
    }

    public boolean isManager() {
        return role == Role.ADMIN || role == Role.MANAGER;
    }
}
