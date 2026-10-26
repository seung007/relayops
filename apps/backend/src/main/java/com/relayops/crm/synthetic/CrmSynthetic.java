package com.relayops.crm.synthetic;

/**
 * CRM 합성 통합 검증 설정(설계서 부록 B-8 "CRM 합성 통합 검증 설정"). 순수 f0의 예약 작업 0·AI 호출 0은 그대로 두고,
 * f0 세션 인증·회사·역할 위에서 예약 실행과 로컬 Python(승인된 로컬 모델·색인)만 합성 DB에서 검증한다.
 */
public final class CrmSynthetic {
    public static final String PROFILE = "crm-synthetic";
    public static final String WITH_F0_CRM = "f0 & crm & crm-synthetic";

    private CrmSynthetic() {
    }
}
