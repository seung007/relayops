package com.relayops.crm.state;

/**
 * 업무 묶음 설정 이름. 검증 설정 f0 위에 함께 켤 때만 고객 상태 같은 업무 주소를 서버 세션 신원으로 연다
 * (설계서 부록 B-8 "고객 상태 조회 첫 구현"). f0만 켜면 지금처럼 막히고, 기본 설정(머리글 방식)에는 만들지 않는다.
 */
public final class CrmProfile {
    public static final String NAME = "crm";
    public static final String WITH_F0 = "f0 & crm";

    private CrmProfile() {
    }
}
