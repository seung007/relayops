package com.relayops.api;

public record Actor(long organizationId, Long actorId, ActorType type, Role role) {
    public enum ActorType { CUSTOMER, USER, SYSTEM }
    public enum Role { ADMIN, MANAGER, AGENT, CUSTOMER, SYSTEM }

    public boolean isManager() {
        return role == Role.ADMIN || role == Role.MANAGER;
    }
}
