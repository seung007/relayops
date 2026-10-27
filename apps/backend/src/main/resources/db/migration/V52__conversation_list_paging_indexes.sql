-- R1 상담 목록 쪽 조회(기본 20건·최대 100건). 10만 명 합성 자료(상담 29.9만·메시지 59.8만)에서 실행 계획으로 확인한 두 색인만 둔다.
-- 1) 기본 순서(우선순위 → 응답 기한, 없으면 뒤 → 최근 변경 → id)를 그대로 따르는 색인: 첫 쪽 99.6ms(전체 정렬) → 0.1ms, 5,000번째 뒤 쪽 2.1ms.
--    식은 ConversationRepository.pageKeys의 ORDER BY와 글자 그대로 같아야 쓰인다.
CREATE INDEX IF NOT EXISTS conversations_org_list_order ON conversations (
    organization_id,
    (CASE priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END),
    ((next_response_due_at IS NULL)::int),
    (COALESCE(next_response_due_at, 'epoch'::timestamptz)),
    updated_at DESC,
    id DESC
);
-- 2) 회사·상담별 메시지 판정(안 읽음·사람 응답 필요)과 큐별 수 집계를 표 접근 없이 끝내는 색인: 큐별 수 446ms → 276~353ms.
CREATE INDEX IF NOT EXISTS messages_org_conversation_cover ON messages (organization_id, conversation_id, id)
    INCLUDE (sender_type, is_internal, deleted_at);
