package com.relayops.security;

/**
 * 역할만으로 정해지지 않는 허용 기능. 업무 묶음이 회사 설정에 따라 그 역할의 기능을 /me에서 빼야 할 때 빈으로 내놓는다
 * (예: 기획 담당자의 개선 제안 결정은 회사가 켰을 때만). 주소 자체의 서버 검사를 대신하지 않는다. 화면이 버튼을 서버 판단과 맞추게 한다.
 */
public interface CapabilityCondition {
    /** 이 조건이 다루는 기능·역할이 아니면 true. */
    boolean allows(String capability, String role, long organizationId);
}
