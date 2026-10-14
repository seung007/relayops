package com.relayops.api;

public record Actor(long organizationId, Long actorId, ActorType type, Role role) {
    public enum ActorType { CUSTOMER, USER, SYSTEM }
    // CX_MANAGER(CS/CX 관리자)·PLANNER(기획자)는 ADR-053(설계 v6 D2). 능력별 검사는 CONTRACTS 10.4
    public enum Role { ADMIN, MANAGER, AGENT, CX_MANAGER, PLANNER, CUSTOMER, SYSTEM }

    public boolean isManager() {
        return role == Role.ADMIN || role == Role.MANAGER;
    }
}
