-- ADR-049 A-1: 출고 전 전체 취소의 거절은 법정 문서 기준 사유 코드로만 한다 (LEGAL-DEADLINES 0절, L-26)
-- 위임 한도 초과는 누가 결정하는지를 정할 뿐 거절 사유가 아니다.
ALTER TABLE approvals ADD COLUMN rejection_reason_code VARCHAR(30)
    CHECK (rejection_reason_code IS NULL OR rejection_reason_code IN
        ('ALREADY_SHIPPED','ORDER_NOT_MATCHED','DUPLICATE_REQUEST','EXCLUSION_APPLIES'));
-- 기존 거절 이력은 코드 없이 남아 있으므로 새로 쓰는 행에만 강제한다
ALTER TABLE approvals ADD CONSTRAINT approvals_rejection_reason_required
    CHECK (status <> 'REJECTED' OR rejection_reason_code IS NOT NULL) NOT VALID;

-- ADR-049 A-2: 출고 전 취소는 재화를 공급하지 않은 상태의 청약철회라 철회한 날부터 3영업일 안에 환급한다 (L-17)
-- 기산일은 고객이 취소 의사를 보낸 메시지의 조직 현지 날짜(L-07 발송 기준). 요청 시점에 고정한다.
ALTER TABLE cancellation_claims ADD COLUMN withdrawal_declared_on DATE;
ALTER TABLE cancellation_claims ADD COLUMN refund_due_on DATE;
