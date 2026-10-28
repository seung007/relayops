package com.relayops.crm.jobs;

import java.util.Set;

/** 실행 상태를 읽을 수 있는 역할. 작업을 여는 쪽이 자기 작업 키와 목적마다 하나씩 빈으로 내놓는다(시작 권한과 같은 역할). */
public record RunReadable(String jobKeyPrefix, String purpose, Set<String> roles) {
    boolean allows(String jobKey, String runPurpose, String role) {
        return jobKey.startsWith(jobKeyPrefix) && purpose.equals(runPurpose) && roles.contains(role);
    }
}
