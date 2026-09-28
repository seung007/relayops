-- CC-01: AI가 제안한 CS 유형을 분석 원장에 남긴다 (27유형 + UNKNOWN)
ALTER TABLE ax_analysis_runs ADD COLUMN cs_type VARCHAR(20);

-- CC-02: 유형상 사람이 판정해야 하는 이관을 개선 대상 이관과 분리한다
ALTER TABLE conversations DROP CONSTRAINT conversations_handoff_reason_check;
ALTER TABLE conversations ADD CONSTRAINT conversations_handoff_reason_check CHECK (handoff_reason IS NULL OR handoff_reason IN (
    'NO_POLICY_EVIDENCE','LOW_CONFIDENCE','UNCLASSIFIED','MISSING_CONTEXT',
    'INVALID_AI_OUTPUT','PROVIDER_FAILURE','TOOL_FAILURE','APPROVAL_EXPIRED',
    'PERMISSION_DENIED','CUSTOMER_REJECTED_RESOLUTION','AUTO_REPLY_LIMIT_REACHED',
    'AUTO_REPLY_SEND_FAILED','HUMAN_REQUESTED','REPEATED_WITHOUT_PROGRESS',
    'AUTO_REPLY_NOT_LANDING','NEGATIVE_SENTIMENT','LEGAL_REVIEW_REQUIRED',
    'AUTOMATION_EXCLUDED_CUSTOMER','HUMAN_JUDGMENT_REQUIRED'
));

-- CC-03: 경로 표의 URGENT 유형은 사람 대기열에서 우선 배정한다
ALTER TABLE conversations DROP CONSTRAINT conversations_priority_source_check;
ALTER TABLE conversations ADD CONSTRAINT conversations_priority_source_check
    CHECK (priority_source IN ('VIP', 'TEMPORAL_URGENCY', 'MANUAL', 'CS_TYPE'));
