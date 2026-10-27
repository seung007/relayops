-- 후속 ⑥ 브라우저 과업용 합성 데이터(별도 시험 DB 컨테이너 relayops-fu-e2e-db 전용). 실제 고객·실제 발송 아님.
-- 고객 갑: 회복 확인 작업(대기 기한 지남) / 고객 을: FAKE 회복 메시지 링크(고객 확인 화면) / 고객 병: 흐름 메시지 뒤 문의 → 반복 문제·개선 계보 / 상담 정: 유형 확정
DO $$
DECLARE org BIGINT; mgr BIGINT; agent BIGINT; planner BIGINT; c BIGINT; p BIGINT; o BIGINT; li BIGINT; conv1 BIGINT; conv2 BIGINT; e BIGINT; en BIGINT; at BIGINT;
  run BIGINT; iss BIGINT; prop BIGINT; rev BIGINT; act BIGINT;
BEGIN
  SELECT id INTO org FROM organizations WHERE name = 'F0 시험 회사 A';
  SELECT id INTO mgr FROM users WHERE email_normalized = 'f0-manager@f0.relayops.test';
  SELECT id INTO agent FROM users WHERE email_normalized = 'f0-agent@f0.relayops.test';
  SELECT id INTO planner FROM users WHERE email_normalized = 'f0-planner@f0.relayops.test';

  -- 고객 갑: 해결 못 하고 끝난 상담 + 낮은 만족도 → 점수 2, 8일 전 진입·대기 기한 지남(하루 실행이 확인 작업을 만든다)
  INSERT INTO customers(organization_id, external_key, name) VALUES (org, 'fu-e2e-gap', '합성 고객 갑') RETURNING id INTO c;
  INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (org, c, 'FU-GAP-1', 'PAID', 12000, now() - interval '40 days');
  RAISE NOTICE 'gap_customer=%', c;
  INSERT INTO conversations(organization_id, customer_id, subject, status, resolution_outcome) VALUES (org, c, '합성 상담 갑1', 'CLOSED', 'FAILED') RETURNING id INTO conv1;
  INSERT INTO conversation_status_history(organization_id, conversation_id, from_status, to_status, reason, actor_type, created_at)
    VALUES (org, conv1, 'IN_PROGRESS', 'CLOSED', '합성', 'SYSTEM', now() - interval '9 days');
  INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (org, c, '합성 상담 갑2', 'RESOLVED') RETURNING id INTO conv2;
  INSERT INTO customer_satisfaction_responses(organization_id, conversation_id, customer_id, score, submitted_at) VALUES (org, conv2, c, 2, now() - interval '9 days');
  INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids, wait_until,
      auto_step_status, message_status, settings_version_id)
    VALUES (org, c, ((now() - interval '9 days') AT TIME ZONE 'Asia/Seoul')::date, now() - interval '8 days', 'CONTROL', ARRAY[conv1, conv2], now() - interval '1 day', 'WAITING', 'NOT_APPLICABLE_CONTROL', 0);

  -- 고객 을: 해결된 상담 2건, FAKE 회복 메시지 접수, 링크 토큰 'fu-e2e-token-eul-0001'(원문은 이 합성 시드에만)
  INSERT INTO customers(organization_id, external_key, name) VALUES (org, 'fu-e2e-eul', '합성 고객 을') RETURNING id INTO c;
  INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (org, c, '합성 상담 을1', 'RESOLVED') RETURNING id INTO conv1;
  INSERT INTO conversations(organization_id, customer_id, subject, status) VALUES (org, c, '합성 상담 을2', 'RESOLVED') RETURNING id INTO conv2;
  INSERT INTO crm_recovery_entries(organization_id, customer_id, episode_start, entered_at, experiment_group, basis_conversation_ids, wait_until,
      auto_step_status, send_basis_at, send_expires_at, message_status, settings_version_id)
    VALUES (org, c, ((now() - interval '2 days') AT TIME ZONE 'Asia/Seoul')::date, now() - interval '2 days', 'TREATMENT', ARRAY[conv1, conv2], now() + interval '5 days',
      'READY', now() - interval '1 day', now() + interval '1 day', 'ACCEPTED', 0) RETURNING id INTO e;
  INSERT INTO crm_recovery_tokens(organization_id, customer_id, entry_id, token_sha256, basis_revision, expires_at)
    VALUES (org, c, e, encode(sha256(convert_to('fu-e2e-token-eul-0001', 'UTF8')), 'hex'), 1, now() + interval '35 days');
  RAISE NOTICE 'eul_entry=%', e;

  -- 고객 병: 재구매 흐름 1차 메시지 접수 뒤 문의(담당 상담 담당자), 기존 반복 문제 후보
  INSERT INTO customers(organization_id, external_key, name) VALUES (org, 'fu-e2e-byeong', '합성 고객 병') RETURNING id INTO c;
  INSERT INTO products(organization_id, sku, name, category) VALUES (org, 'FU-DET', '합성 세제', 'HOME_APPLIANCE') RETURNING id INTO p;
  INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) VALUES (org, c, 'FU-BY-1', 'PAID', 9000, now() - interval '30 days') RETURNING id INTO o;
  INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) VALUES (org, o, '합성 세제', 1, 9000, p) RETURNING id INTO li;
  INSERT INTO crm_flow_enrollments(organization_id, flow_key, customer_id, product_id, base_order_id, base_line_id, base_purchase_date,
      product_cycle_version, cycle_days, step1_at, step2_at, measure_end_at, experiment_group, enrolled_at)
    VALUES (org, 'CONSUMABLE_REORDER_V1', c, p, o, li, current_date - 30, 1, 30, now() - interval '3 days', now() + interval '1 day',
      now() + interval '6 days', 'TREATMENT', now() - interval '3 days') RETURNING id INTO en;
  INSERT INTO crm_message_attempts(organization_id, customer_id, enrollment_id, step, channel, idempotency_key, template_key, status, attempted_at, expires_at, purpose)
    VALUES (org, c, en, 1, 'FAKE_EMAIL', 'flow:' || en || ':1:FAKE_EMAIL', 'CONSUMABLE_REORDER_V1', 'ACCEPTED', now() - interval '2 days', now(), 'ADVERTISING') RETURNING id INTO at;
  INSERT INTO conversations(organization_id, customer_id, subject, created_at, assigned_user_id) VALUES (org, c, '세제 아직 남았는데요', now() - interval '1 day', agent) RETURNING id INTO conv1;
  INSERT INTO messages(organization_id, conversation_id, sender_type, generated_by, body) VALUES (org, conv1, 'CUSTOMER', 'HUMAN', '안내 문자를 받았는데 세제가 아직 반 넘게 남았어요');
  INSERT INTO issue_detection_runs(organization_id, as_of, cutoff, requested_by, rule_settings, result) VALUES (org, now(), now(), mgr, '{}', '{}') RETURNING id INTO run;
  INSERT INTO issues(organization_id, subject_type, attribute, title, status, rules, created_run_id)
    VALUES (org, 'PRODUCT', 'QUANTITY', '세제 남은 양 안내 혼동', 'CANDIDATE', '{RATE}', run) RETURNING id INTO iss;
  RAISE NOTICE 'byeong_conversation=% attempt=% issue=%', conv1, at, iss;
END $$;
