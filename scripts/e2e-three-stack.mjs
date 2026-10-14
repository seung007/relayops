#!/usr/bin/env node
// 세 스택 E2E (FR-124 AC-E2E, FR-113, FR-108, FR-121).
// 브라우저가 쓰는 경로와 같게 Next.js 프록시(/backend → Java /api)를 거쳐 호출하고, Java는 Python AI 서버를 호출한다.
// 고객 API는 고객 화면 앱(3001), 콘솔 API는 콘솔 앱(3000)의 프록시를 거친다(ADR-055).
// 원장 확인과 시험용 주문 준비만 PostgreSQL에 직접 한다.
//
// 준비: PostgreSQL, Java(RELAYOPS_AI_ENABLED=true), Python(AI_PROVIDER=local), 콘솔 앱·고객 화면 앱(next start)
// 유예 종결 시나리오는 Java를 RELAYOPS_CLOSURE_POLL_MS=2000 RELAYOPS_CLOSURE_INITIAL_DELAY_MS=2000 으로 띄워야 빨리 끝난다.
// Provider 실패 시나리오는 AI 서버를 내린 상태에서 --only E2E-08 로 따로 돌린다.
//
// 환경 변수
//   RELAYOPS_E2E_WEB       콘솔 앱. 기본 http://localhost:3000
//   RELAYOPS_E2E_CUSTOMER  고객 화면 앱. 기본 http://localhost:3001
//   RELAYOPS_E2E_PSQL  기본 "docker exec relayops-postgres psql -U relayops -d relayops"

import { execFileSync } from "node:child_process";

const WEB = process.env.RELAYOPS_E2E_WEB ?? "http://localhost:3000";
const CUSTOMER_APP = process.env.RELAYOPS_E2E_CUSTOMER ?? "http://localhost:3001";
const PSQL = (process.env.RELAYOPS_E2E_PSQL ?? "docker exec relayops-postgres psql -U relayops -d relayops").split(" ");
const only = process.argv.includes("--only") ? process.argv[process.argv.indexOf("--only") + 1].split(",") : null;
const MANAGER = 1;
const AGENT = 2;
const run = Date.now().toString(36);

function sql(query) {
  const out = execFileSync(PSQL[0], [...PSQL.slice(1), "-v", "ON_ERROR_STOP=1", "-qAt", "-F", "|", "-c", query], { encoding: "utf8" });
  return out.trim() === "" ? [] : out.trim().split("\n").map((line) => line.split("|"));
}
const one = (query) => sql(query)[0]?.[0] ?? null;

async function call(method, path, headers, body, attempt = 1, base = path.startsWith("/customer/") ? CUSTOMER_APP : WEB) {
  let response;
  try {
    response = await fetch(`${base}/backend${path}`, {
      method, headers: { "Content-Type": "application/json", "X-Organization-Id": "1", ...headers },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch (error) {
    // 긴 대기 뒤에는 서버가 이미 닫은 keep-alive 연결을 재사용하다 끊길 수 있다. 서버가 받지 못한 요청이라 한 번만 다시 보낸다
    if (error.cause?.code === "ECONNRESET" && attempt === 1) return call(method, path, headers, body, 2, base);
    // "fetch failed"만으로는 어느 요청이 왜 끊겼는지 알 수 없다
    throw new Error(`${method} ${path} 요청 실패: ${error.cause?.code ?? ""} ${error.cause?.message ?? error.message}`);
  }
  const text = await response.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* 본문 없음 */ }
  return { status: response.status, json };
}
const customer = (id) => ({
  create: (message, relatedConversationId) => call("POST", "/customer/conversations", { "X-Customer-Id": String(id) },
    { subject: "E2E 문의", message, relatedConversationId }),
  send: (caseId, body) => call("POST", `/customer/conversations/${caseId}/messages`, { "X-Customer-Id": String(id) }, { body }),
  resolve: (caseId, resolved) => call("POST", `/customer/conversations/${caseId}/resolution`, { "X-Customer-Id": String(id) },
    { resolved, reason: resolved ? undefined : "아직 해결되지 않음" }),
  detail: (caseId) => call("GET", `/customer/conversations/${caseId}`, { "X-Customer-Id": String(id) }),
});
const console_ = (actor) => ({
  assign: (caseId, assigneeId) => call("PATCH", `/console/conversations/${caseId}/assignee`, { "X-Actor-Id": String(actor) },
    { assigneeId, reason: "E2E 배정" }),
  // ADR-049: 거절은 법정 문서 기준 사유 코드가 필요하다
  decide: (approvalId, decision, reasonCode) => call("POST", `/console/approvals/${approvalId}/decision`, { "X-Actor-Id": String(actor) },
    { decision, reasonCode, reason: decision === "APPROVED" ? "정책과 주문 상태 확인" : "E2E 거절 사유" }),
  reconcile: (taskId) => call("POST", `/console/task-runs/${taskId}/reconcile`, { "X-Actor-Id": String(actor) }),
  detail: (caseId) => call("GET", `/console/conversations/${caseId}`, { "X-Actor-Id": String(actor) }),
});

// DOMAIN 5-1: 고객 API에는 이관 사유 코드·자동화 상태·상담 보조·상담사 신원이 없어야 한다.
const CUSTOMER_HIDDEN = ["agentAssist", "handoffReason", "reasonCode", "automationMode", "autoReplyBlocked",
  "nextActor", "assignedUserId", "senderId", "analysisRunId", "draftResponse", "pendingTransactions", "requiredAuthority"];
function expectCustomerSafe(detailJson, extra = []) {
  const text = JSON.stringify(detailJson);
  const leaked = [...CUSTOMER_HIDDEN, ...extra].filter((word) => word && text.includes(word));
  expect(leaked.length === 0, `고객 API 노출: ${leaked.join(", ")}`);
}

async function waitFor(label, check, timeoutMs = 20000) {
  const started = Date.now();
  for (;;) {
    const value = await check();
    if (value) return value;
    if (Date.now() - started > timeoutMs) throw new Error(`시간 초과: ${label}`);
    await new Promise((resolve) => setTimeout(resolve, 300));
  }
}
function expect(condition, message) {
  if (!condition) throw new Error(message);
}

/** 시험용 고객과 출고 전 주문을 만든다. */
function fixture(tag, { amount = 30000, shipDate = true, fault = "NONE" } = {}) {
  const customerId = one(`INSERT INTO customers(organization_id,external_key,name) VALUES(1,'e2e-${run}-${tag}','E2E ${tag}') RETURNING id`);
  const orderId = one(`INSERT INTO orders(organization_id,customer_id,order_number,status,amount)
    VALUES(1,${customerId},'E2E-${run}-${tag}','PAID',${amount}) RETURNING id`);
  sql(`INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,${orderId},'E2E 상품',1,${amount});
       INSERT INTO payments(organization_id,order_id,status,amount) VALUES(1,${orderId},'PAID',${amount});
       INSERT INTO fulfillments(organization_id,order_id,status,expected_ship_date)
         VALUES(1,${orderId},'READY',${shipDate ? "CURRENT_DATE+2" : "NULL"});
       INSERT INTO mock_commerce_orders(organization_id,order_id,amount,status,fault_mode) VALUES(1,${orderId},${amount},'READY','${fault}')`);
  return { customerId: Number(customerId), orderId: Number(orderId) };
}
const latestRun = (caseId) => {
  const row = sql(`SELECT disposition, coalesce(reason_code,''), auto_sent, coalesce(cs_type,''), coalesce(failure_stage,''),
      coalesce(provider,''), coalesce(summary,''), (SELECT count(*) FROM ax_analysis_runs r2 WHERE r2.conversation_id=r.conversation_id)
    FROM ax_analysis_runs r WHERE organization_id=1 AND conversation_id=${caseId} ORDER BY id DESC LIMIT 1`)[0];
  return row && { disposition: row[0], reason: row[1], autoSent: row[2] === "t", csType: row[3], failureStage: row[4],
    provider: row[5], summary: row[6], count: Number(row[7]) };
};
const caseRow = (caseId) => {
  const [status, outcome, priority] = sql(`SELECT status, coalesce(resolution_outcome,''), priority FROM conversations WHERE id=${caseId}`)[0];
  return { status, outcome, priority };
};
const aiPublicCount = (caseId) => Number(one(`SELECT count(*) FROM messages WHERE conversation_id=${caseId} AND generated_by='AI' AND is_internal=FALSE`));
const orderState = (orderId) => {
  const [orderStatus, mockStatus, calls] = sql(`SELECT o.status, m.status, m.calls FROM orders o JOIN mock_commerce_orders m ON m.order_id=o.id WHERE o.id=${orderId}`)[0];
  return { orderStatus, mockStatus, calls: Number(calls) };
};

async function autoAnswered(tag) {
  const f = fixture(tag);
  const created = await customer(f.customerId).create("주문한 상품 언제 발송되나요? 배송이 늦어지는 것 같아요");
  expect(created.status === 200, `문의 생성 실패 ${created.status}`);
  const caseId = created.json.conversation.id;
  const analysis = await waitFor("AI 분석", () => latestRun(caseId));
  return { ...f, caseId, analysis };
}

async function cancellationRequested(tag, amount, fault) {
  const f = fixture(tag, { amount, fault });
  const created = await customer(f.customerId).create("주문 취소해주세요. 아직 출고 전이에요");
  const caseId = created.json.conversation.id;
  const approval = await waitFor("승인 요청", () => {
    const row = sql(`SELECT id, status, required_authority FROM approvals WHERE conversation_id=${caseId}`)[0];
    return row && { id: Number(row[0]), status: row[1], authority: row[2] };
  });
  return { ...f, caseId, approval };
}

const scenarios = [
  ["E2E-01", "배송 문의, 주문·정책 근거 충분 → 근거 인용 자동 답변, 해결 확인 대기", async () => {
    const { caseId, analysis } = await autoAnswered("e01");
    expect(analysis.disposition === "AUTO_REPLY" && analysis.autoSent, `자동 답변 아님: ${analysis.disposition} ${analysis.reason}`);
    expect(analysis.csType === "B1", `유형 ${analysis.csType}`);
    const cited = one(`SELECT count(*) FROM ax_analysis_runs r, jsonb_array_elements(r.raw_payload->'analysis'->'evidence') e
      JOIN policy_cs_types t ON t.policy_id=(e->>'policyId')::bigint AND t.cs_type='B1' WHERE r.conversation_id=${caseId}`);
    expect(Number(cited) > 0, "B1 정책 인용 없음");
    expect(caseRow(caseId).status === "RESOLVED", `상태 ${caseRow(caseId).status}`);
    return `Case ${caseId} RESOLVED, B1 정책 인용`;
  }],
  ["E2E-13", "고객 화면 경로로 문의 → AI 답변 → 해결 확인까지 종료", async () => {
    const { customerId, caseId } = await autoAnswered("e13");
    const detail = await customer(customerId).detail(caseId);
    expect(detail.json.messages.some((m) => m.generatedBy === "AI" && !m.internal), "고객 화면에 AI 답변 없음");
    expect(!detail.json.messages.some((m) => m.internal), "고객 화면에 내부 메모 노출");
    expectCustomerSafe(detail.json);
    const resolved = await customer(customerId).resolve(caseId, true);
    expect(resolved.status === 200, `해결 확인 실패 ${resolved.status}`);
    const row = caseRow(caseId);
    expect(row.status === "CLOSED" && row.outcome === "CONFIRMED_RESOLVED", `${row.status} ${row.outcome}`);
    return `Case ${caseId} CLOSED CONFIRMED_RESOLVED`;
  }],
  ["ADR-055", "화면 분리: 경로와 신원이 다르면 SURFACE_MISMATCH, 두 앱은 서로의 경로를 전달하지 않음", async () => {
    const consoleAsCustomer = await call("GET", "/console/bootstrap?queue=ALL", { "X-Customer-Id": "1" });
    expect(consoleAsCustomer.status === 403 && consoleAsCustomer.json?.code === "SURFACE_MISMATCH", `콘솔 경로+고객 신원 ${consoleAsCustomer.status}`);
    const customerAsActor = await call("GET", "/customer/conversations/bootstrap", { "X-Actor-Id": String(MANAGER) });
    expect(customerAsActor.status === 403 && customerAsActor.json?.code === "SURFACE_MISMATCH", `고객 경로+작업자 신원 ${customerAsActor.status}`);
    const viaCustomerApp = await call("GET", "/console/bootstrap?queue=ALL", { "X-Actor-Id": String(MANAGER) }, undefined, 1, CUSTOMER_APP);
    expect(viaCustomerApp.status === 404, `고객 화면 앱이 콘솔 경로 전달 ${viaCustomerApp.status}`);
    const viaConsoleApp = await call("GET", "/customer/conversations/bootstrap", { "X-Customer-Id": "1" }, undefined, 1, WEB);
    expect(viaConsoleApp.status === 404, `콘솔 앱이 고객 경로 전달 ${viaConsoleApp.status}`);
    return "403 SURFACE_MISMATCH 2건, 서로 다른 앱의 경로 404 2건";
  }],
  ["CDP-01", "단계 1: 콘솔 앱 경유 수집 → 식별 연결·검토 → Customer 360, 기획자 상담 목록 없음", async () => {
    const m = { "X-Actor-Id": String(MANAGER) };
    const email = `e2e-${run}@example.com`;
    // 전화번호도 실행마다 달라야 이전 실행의 고객과 전화로 이어지지 않는다(반대 근거 (e)로 검토에 감)
    const digits = String(Date.now()).slice(-8);
    const phone = (n) => `010-${digits.slice(0, 4)}-${String((Number(digits.slice(4)) + n) % 10000).padStart(4, "0")}`;
    const first = await call("POST", "/console/cdp/ingestions", m, { sourceSystem: "CRM", batchKey: `e2e-${run}-crm`,
      customers: [{ sourceCustomerId: `m-${run}`, recordKind: "MEMBER", displayName: "이공용", email, phone: phone(1) }] });
    expect(first.status === 200 && first.json.identity.newProfiles === 1, `CRM 수집 ${first.status} ${JSON.stringify(first.json)}`);
    const again = await call("POST", "/console/cdp/ingestions", m, { sourceSystem: "CRM", batchKey: `e2e-${run}-crm`, customers: [] });
    expect(again.status === 409, `같은 묶음 재전송 ${again.status}`);
    const second = await call("POST", "/console/cdp/ingestions", m, { sourceSystem: "COMMERCE", batchKey: `e2e-${run}-com`,
      products: [{ sku: `P-${run}`, name: "미니 블렌더", category: "HOME_APPLIANCE" }],
      customers: [{ sourceCustomerId: `c-${run}`, recordKind: "MEMBER", displayName: "이가족", email, phone: phone(2) }],
      orders: [{ sourceOrderId: `o-${run}`, sourceCustomerId: `c-${run}`, orderedAt: "2026-02-03T10:00:00+09:00",
        items: [{ sku: `P-${run}`, quantity: 1, unitPrice: 39000 }] }] });
    expect(second.json.identity.reviewRequired === 1, `충돌 검토 ${JSON.stringify(second.json.identity)}`);
    const reviews = await call("GET", "/console/identity/reviews?status=PENDING&size=200", { "X-Actor-Id": "3" });
    const group = reviews.json.items.find((g) => g.records.some((r) => r.sourceCustomerId === `c-${run}`));
    const rec = group.records.find((r) => r.sourceCustomerId === `c-${run}`);
    expect(rec.maskedEmail && !JSON.stringify(reviews.json).includes(email), "검토 화면에 원문 이메일");
    const decided = await call("POST", `/console/identity/reviews/records/${rec.recordId}/decision`, { "X-Actor-Id": "3" },
      { decision: "SAME_CUSTOMER", targetCustomerId: rec.candidateCustomerIds[0], reason: "E2E 같은 가구" });
    expect(decided.status === 200 && decided.json.linkRule === "MANUAL", `결정 ${decided.status}`);
    const profile = await call("GET", `/console/customers/${rec.candidateCustomerIds[0]}/profile`, m);
    expect(profile.json.sourceRecords.length === 2 && profile.json.orders.length === 1, `Customer 360 ${JSON.stringify(profile.json).slice(0, 200)}`);
    const agentView = await call("GET", `/console/customers/${rec.candidateCustomerIds[0]}/profile`, { "X-Actor-Id": String(AGENT) });
    expect(agentView.status === 200 && !("value" in agentView.json), "상담사 응답에 가치 필드");
    const planner = await call("GET", "/console/bootstrap?queue=ALL", { "X-Actor-Id": "4" });
    expect(planner.status === 200 && planner.json.conversations.length === 0, `기획자 상담 목록 ${planner.json.conversations?.length}`);
    const plannerProfile = await call("GET", `/console/customers/${rec.candidateCustomerIds[0]}/profile`, { "X-Actor-Id": "4" });
    expect(plannerProfile.status === 403, `기획자 Customer 360 ${plannerProfile.status}`);
    return "수집 2묶음·409, 검토→같은 고객(별칭), 360에 원천 2·주문 1, 상담사 가치 없음, 기획자 목록 빈 배열·360 403";
  }],
  ["CDP-02", "단계 2: 후기·외부 상담 기록 원천 → Local Baseline 분석·파생 축 → 고객 누적 요약, 기획자 가린 값", async () => {
    const m = { "X-Actor-Id": String(MANAGER) };
    const ingested = await call("POST", "/console/cdp/ingestions", m, { sourceSystem: "COMMERCE", batchKey: `e2e-${run}-s2`,
      products: [{ sku: `S2-${run}`, name: "과자 세트", category: "FOOD" }],
      customers: [{ sourceCustomerId: `s2-${run}`, recordKind: "MEMBER", displayName: "박후기", email: `s2-${run}@example.com` }],
      orders: [{ sourceOrderId: `s2o-${run}`, sourceCustomerId: `s2-${run}`, orderedAt: "2026-02-01T10:00:00+09:00",
        items: [{ sku: `S2-${run}`, quantity: 1, unitPrice: 12000 }], fulfillment: { status: "DELIVERED", deliveredAt: "2026-02-03T10:00:00+09:00" } }],
      reviews: [{ sourceReviewId: `s2r-${run}`, sourceOrderId: `s2o-${run}`, sku: `S2-${run}`, sourceCustomerId: `s2-${run}`, rating: 2,
        text: `박후기 입니다. 맛은 좋은데 포장이 터져서 왔어요 s2-${run}@example.com`, writtenAt: "2026-02-04T10:00:00+09:00" }] });
    expect(ingested.status === 200 && ingested.json.created.vocSources === 1, `수집 ${JSON.stringify(ingested.json.created)}`);
    const sourceId = Number(one(`SELECT id FROM voc_sources WHERE source_record_id='review:s2r-${run}'`));
    const extracted = await call("POST", `/console/voc/sources/${sourceId}/extractions`, m);
    expect(extracted.status === 200 && extracted.json.status !== "FAILED", `분석 ${extracted.status} ${JSON.stringify(extracted.json)}`);
    const list = await call("GET", `/console/voc/observations?sourceType=PRODUCT_REVIEW&size=200`, m);
    const mine = list.json.items.filter((o) => o.sourceId === sourceId);
    expect(mine.length > 0 && mine.every((o) => o.severity && o.journeyStage && o.productId), `파생 축 ${JSON.stringify(mine)}`);
    const plannerSource = await call("GET", `/console/voc/sources/${sourceId}`, { "X-Actor-Id": "4" });
    expect(plannerSource.status === 200 && !plannerSource.json.originalText.includes("@example.com") && !plannerSource.json.originalText.includes("박후기"),
      `기획자 원문 ${plannerSource.json.originalText}`);
    const customerId = Number(one(`SELECT customer_id FROM voc_sources WHERE id=${sourceId}`));
    const made = await call("POST", `/console/customers/${customerId}/summary-runs`, { "X-Actor-Id": String(AGENT) }, { asOf: new Date().toISOString() });
    expect(made.status === 200 && made.json.status === "SUCCEEDED", `요약 ${made.status} ${JSON.stringify(made.json)}`);
    const summary = await call("GET", `/console/customers/${customerId}/summary`, m);
    expect(summary.json.result.state === "HAS_RESULT" && summary.json.summary.problems.every((l) => l.citations.length > 0), `요약 조회 ${JSON.stringify(summary.json)}`);
    const plannerSummary = await call("GET", `/console/customers/${customerId}/summary`, { "X-Actor-Id": "4" });
    expect(plannerSummary.status === 403, `기획자 요약 ${plannerSummary.status}`);
    return `원천 #${sourceId} 조각 ${mine.length}개(심각도 ${mine.map((o) => o.severity).join(",")}), 요약 HAS_RESULT, 기획자 원문 가림·요약 403`;
  }],
  ["E2E-11", "고객이 해결되지 않음 선택 → 진행중 재개, 자동 답변 재생성 없음", async () => {
    const { customerId, caseId } = await autoAnswered("e11");
    const before = aiPublicCount(caseId);
    const runsBefore = latestRun(caseId).count;
    const reopened = await customer(customerId).resolve(caseId, false);
    expect(reopened.status === 200, `미해결 처리 실패 ${reopened.status}`);
    await new Promise((resolve) => setTimeout(resolve, 3000));
    expect(caseRow(caseId).status === "IN_PROGRESS", `상태 ${caseRow(caseId).status}`);
    expect(aiPublicCount(caseId) === before && latestRun(caseId).count === runsBefore, "AI가 다시 답변함");
    return `Case ${caseId} IN_PROGRESS, AI 답변 ${before}건 유지`;
  }],
  ["E2E-05", "정책 근거 없음 → 자동 답변 없이 NO_POLICY_EVIDENCE 이관", async () => {
    sql(`UPDATE policy_index_entries SET status='RETIRED' WHERE policy_version_id IN
      (SELECT pv.id FROM policy_versions pv JOIN policy_documents d ON d.id=pv.policy_id WHERE d.code='POL-SHIP-01')`);
    try {
      const { caseId, analysis } = await autoAnswered("e05");
      expect(analysis.disposition === "HANDOFF" && analysis.reason === "NO_POLICY_EVIDENCE", `${analysis.disposition} ${analysis.reason}`);
      expect(aiPublicCount(caseId) === 0, "고객에게 AI 답변이 나감");
      return `Case ${caseId} HANDOFF NO_POLICY_EVIDENCE`;
    } finally {
      sql(`UPDATE policy_index_entries SET status='ACTIVE' WHERE policy_version_id IN
        (SELECT pv.id FROM policy_versions pv JOIN policy_documents d ON d.id=pv.policy_id WHERE d.code='POL-SHIP-01')`);
    }
  }],
  ["E2E-06", "폐기·미래 정책 → AI 근거에서 제외", async () => {
    const policyId = one(`SELECT id FROM policy_documents WHERE code='POL-SHIP-01'`);
    const version = one(`INSERT INTO policy_versions(organization_id,policy_id,version,status,body,effective_from,allows_cancellation)
      SELECT organization_id,policy_id,version+100,'APPROVED','미래 배송 문구 E2E',CURRENT_TIMESTAMP+interval '30 days',allows_cancellation
      FROM policy_versions WHERE policy_id=${policyId} ORDER BY version DESC LIMIT 1 RETURNING id`);
    sql(`INSERT INTO policy_index_entries(organization_id,policy_version_id,index_version,status) VALUES(1,${version},'policy-index-v1','ACTIVE')`);
    const { caseId } = await autoAnswered("e06");
    const cited = sql(`SELECT e->>'policyVersionId' FROM ax_analysis_runs r, jsonb_array_elements(r.raw_payload->'analysis'->'evidence') e
      WHERE r.conversation_id=${caseId}`).map((row) => row[0]);
    const retired = sql(`SELECT id FROM policy_versions WHERE status='RETIRED'`).map((row) => row[0]);
    expect(!cited.includes(String(version)), "미래 정책을 인용함");
    expect(!cited.some((id) => retired.includes(id)), "폐기 정책을 인용함");
    return `인용 버전 [${cited.join(",")}], 미래 ${version}·폐기 [${retired.join(",")}] 제외`;
  }],
  ["E2E-12", "종료 후 재문의 → 새 Case 생성, 이전 Case 연결", async () => {
    const { customerId, caseId } = await autoAnswered("e12");
    const open = await customer(customerId).create("하나 더 여쭤볼게요", caseId);
    expect(open.status >= 400, `종료 전 Case 연결이 받아들여짐 ${open.status}`);
    await customer(customerId).resolve(caseId, true);
    const next = await customer(customerId).create("배송 관련해서 다시 문의드려요", caseId);
    expect(next.status === 200, `재문의 생성 실패 ${next.status}`);
    const newId = next.json.conversation.id;
    const [related, oldStatus] = sql(`SELECT n.related_conversation_id, o.status FROM conversations n JOIN conversations o ON o.id=${caseId}
      WHERE n.id=${newId}`)[0];
    expect(newId !== caseId && Number(related) === caseId && oldStatus === "CLOSED", `새 ${newId} 연결 ${related} 이전 ${oldStatus}`);
    return `새 Case ${newId} → 이전 Case ${caseId}(CLOSED) 연결, 진행 중 Case 연결은 ${open.status}`;
  }],
  ["E2E-02", "표준 전체 취소, 상담사 실행 확인 전 → Tool 미실행, 거래 원장 불변", async () => {
    const { caseId, orderId, approval } = await cancellationRequested("e02", 30000);
    expect(approval.status === "PENDING" && approval.authority === "AGENT", `${approval.status} ${approval.authority}`);
    await new Promise((resolve) => setTimeout(resolve, 2500));
    const state = orderState(orderId);
    expect(state.calls === 0 && state.orderStatus === "PAID" && state.mockStatus === "READY", JSON.stringify(state));
    // LEGAL L-17: 출고 전 취소는 취소 의사를 보낸 날부터 3영업일 안에 환급한다
    const [declared, due] = sql(`SELECT withdrawal_declared_on, refund_due_on FROM cancellation_claims c JOIN approvals a ON a.claim_id=c.id WHERE a.id=${approval.id}`)[0];
    expect(declared && due && due > declared, `환급 기한 ${declared} → ${due}`);
    return `Case ${caseId} 승인 대기(AGENT), Tool 호출 0, 환급 기한 ${due}`;
  }],
  ["E2E-03·10", "담당 상담사 실행 확인 → 같은 멱등키로 한 번만 실행, 중복 결정·재조회에도 재실행 없음", async () => {
    const { caseId, orderId, approval } = await cancellationRequested("e03", 30000);
    expect((await console_(MANAGER).assign(caseId, AGENT)).status === 200, "배정 실패");
    const decided = await console_(AGENT).decide(approval.id, "APPROVED");
    expect(decided.status === 200, `상담사 실행 확인 실패 ${decided.status}`);
    const task = await waitFor("취소 실행", () => {
      const row = sql(`SELECT t.id, t.status FROM task_runs t JOIN cancellation_claims c ON c.task_id=t.id WHERE c.order_id=${orderId}`)[0];
      return row && row[1] === "SUCCEEDED" && Number(row[0]);
    });
    const again = await console_(AGENT).decide(approval.id, "APPROVED");
    await console_(AGENT).reconcile(task);
    const repeat = await customer(Number(one(`SELECT customer_id FROM orders WHERE id=${orderId}`))).send(caseId, "주문 취소해주세요");
    await new Promise((resolve) => setTimeout(resolve, 2500));
    const state = orderState(orderId);
    const keys = one(`SELECT count(DISTINCT idempotency_key) FROM mock_cancellation_results WHERE order_id=${orderId}`);
    expect(state.calls === 1 && keys === "1" && state.mockStatus === "CANCELED", JSON.stringify({ ...state, keys }));
    // 같은 결정을 다시 보내면 기존 결과를 돌려주거나(200) 거절(4xx)한다. 어느 쪽이든 재실행은 없어야 한다.
    expect(again.status < 500, `중복 결정 오류 ${again.status}`);
    return `Tool 호출 1, 멱등키 1, 중복 결정 ${again.status}, 재요청 ${repeat.status}`;
  }],
  ["E2E-04", "상담사 권한 초과 → 상담사 결정 차단, 팀장 거절 후 주문 유지", async () => {
    const { caseId, orderId, approval } = await cancellationRequested("e04", 150000);
    expect(approval.authority === "MANAGER", `권한 ${approval.authority}`);
    await console_(MANAGER).assign(caseId, AGENT);
    const byAgent = await console_(AGENT).decide(approval.id, "APPROVED");
    expect(byAgent.status === 403, `상담사 결정 ${byAgent.status}`);
    const withoutCode = await console_(MANAGER).decide(approval.id, "REJECTED");
    expect(withoutCode.status === 400, `사유 코드 없는 거절 ${withoutCode.status}`);
    const byManager = await console_(MANAGER).decide(approval.id, "REJECTED", "DUPLICATE_REQUEST");
    expect(byManager.status === 200, `팀장 거절 ${byManager.status}`);
    await new Promise((resolve) => setTimeout(resolve, 2000));
    const [status, reason, code] = sql(`SELECT status, reason, rejection_reason_code FROM approvals WHERE id=${approval.id}`)[0];
    const state = orderState(orderId);
    expect(status === "REJECTED" && reason === "E2E 거절 사유" && code === "DUPLICATE_REQUEST", `${status} ${reason} ${code}`);
    expect(state.calls === 0 && state.orderStatus === "PAID", JSON.stringify(state));
    return `상담사 403, 사유 코드 없는 거절 400, 팀장 거절(${code}), 주문 PAID 유지`;
  }],
  ["E2E-09", "Tool timeout → 최대 3회 시도, 시도 횟수·오류 코드 기록", async () => {
    const { caseId, orderId, approval } = await cancellationRequested("e09", 30000, "RETRY_ALWAYS");
    await console_(MANAGER).assign(caseId, AGENT);
    await console_(AGENT).decide(approval.id, "APPROVED");
    const task = await waitFor("재시도 한도", () => {
      // 재시도 가능한 실패는 FAILED + next_attempt_at으로 다음 시도를 기다린다. 다음 시도가 없어야 끝난 것이다.
      const row = sql(`SELECT t.status, t.attempts, coalesce(t.error_code,'') FROM task_runs t JOIN cancellation_claims c ON c.task_id=t.id
        WHERE c.order_id=${orderId} AND t.next_attempt_at IS NULL`)[0];
      return row && ["FAILED", "MANUAL_REVIEW", "NEEDS_RECONCILIATION"].includes(row[0]) && row;
    }, 90000);
    const tools = one(`SELECT count(*) FROM tool_executions e JOIN cancellation_claims c ON c.task_id=e.task_id WHERE c.order_id=${orderId}`);
    expect(Number(task[1]) === 3 && orderState(orderId).calls === 3, `시도 ${task[1]}, 호출 ${orderState(orderId).calls}`);
    expect(task[2] !== "", "오류 코드 없음");
    // AX-ROUTE: 재시도 한도에 도달한 Tool 실패는 TOOL_FAILURE로 사람에게 넘긴다
    const handoff = one(`SELECT coalesce(handoff_reason,'') FROM conversations WHERE id=${caseId}`);
    expect(handoff === "TOOL_FAILURE", `이관 사유 ${handoff}`);
    return `${task[0]} 시도 ${task[1]} 오류 ${task[2]}, Tool 기록 ${tools}, ${handoff} 이관`;
  }],
  ["FR-104·105", "상담 보조: 이관·승인 Case의 콘솔 상세에 사유·근거·거래 변경·요약·다음 행동·초안, 고객 API 미노출, 자동 전송 없음", async () => {
    // 사람 연결 요청 → 이관. 초안은 상담사 화면에만 있고 고객에게 나가지 않는다
    const f = fixture("f104");
    const created = await customer(f.customerId).create("상담사 연결해 주세요. 주문한 상품 언제 발송되나요?");
    const handoffCase = created.json.conversation.id;
    const handoff = await waitFor("이관 기록", () => { const r = latestRun(handoffCase); return r?.disposition === "HANDOFF" && r; });
    expect(handoff.reason === "HUMAN_REQUESTED", `이관 사유 ${handoff.reason}`);
    const assist = (await console_(MANAGER).detail(handoffCase)).json.agentAssist;
    expect(assist?.reasonCode === "HUMAN_REQUESTED", `상담 보조 이관 사유 ${assist?.reasonCode}`);
    expect(assist.summary && assist.recommendedAction, "요약·다음 행동 추천 없음");
    expect(Array.isArray(assist.evidence) && Array.isArray(assist.uncertainties) && Array.isArray(assist.referenceKnowledge),
      "근거·불확실한 지점·참고 지식 목록 없음");
    expect(assist.draftResponse || assist.draftUnavailableReason, "초안 또는 초안 없음 사유가 없음");
    expect(aiPublicCount(handoffCase) === 0, "이관 Case에 AI 답변이 자동 전송됨");
    const customerView = await customer(f.customerId).detail(handoffCase);
    expectCustomerSafe(customerView.json, [assist.summary, assist.draftResponse]);

    // 표준 전체 취소 → 변경될 거래 상태와 담당 상담사 실행 확인
    const c = await cancellationRequested("f105", 30000);
    const cancelAssist = (await console_(MANAGER).detail(c.caseId)).json.agentAssist;
    const tx = cancelAssist?.pendingTransactions?.[0];
    expect(cancelAssist?.route === "R3_APPROVAL" && tx?.requiredAuthority === "AGENT", `거래 ${cancelAssist?.route} ${tx?.requiredAuthority}`);
    expect(tx.changes.some((x) => x.target === "ORDER" && x.from === "PAID" && x.to === "CANCELED"), JSON.stringify(tx.changes));
    expectCustomerSafe((await customer(c.customerId).detail(c.caseId)).json, [cancelAssist.summary]);
    return `이관 Case ${handoffCase}(초안 ${assist.draftResponse ? "있음" : "없음"}, 불확실 ${assist.uncertainties.length}), 취소 Case ${c.caseId} ORDER PAID→CANCELED, 고객 API 미노출`;
  }],
  ["FR-108·113", "문의 → Case → AI 분석 연결, 실행별 원장(Provider·모델·프롬프트·요약·스냅샷)", async () => {
    const { caseId } = await autoAnswered("f108");
    const [provider, model, prompt, summary, snapshot, duration] = sql(`SELECT provider, model, prompt_version, summary,
      context_snapshot_id, duration_ms FROM ax_analysis_runs WHERE conversation_id=${caseId}`)[0];
    expect(provider && model && prompt && summary && snapshot && duration !== "", "원장 항목 누락");
    return `${provider}/${model}/${prompt}, 스냅샷 ${snapshot}`;
  }],
  ["FR-121", "해결 확인 72시간 무응답 → ASSUMED_RESOLVED 자동 종결", async () => {
    const { caseId } = await autoAnswered("f121");
    sql(`UPDATE conversation_status_history SET created_at=created_at-interval '73 hours'
      WHERE conversation_id=${caseId} AND to_status='RESOLVED'`);
    const row = await waitFor("유예 종결", () => { const r = caseRow(caseId); return r.status === "CLOSED" && r; }, 20000);
    expect(row.outcome === "ASSUMED_RESOLVED", row.outcome);
    return `Case ${caseId} CLOSED ASSUMED_RESOLVED`;
  }],
  ["E2E-07", "잘못된 AI JSON → 거래 불변, INVALID_AI_OUTPUT 이관 (AI 서버 대신 8000번에 잘못된 응답 서버를 띄워 실행)", async () => {
    const { createServer } = await import("node:http");
    const stub = createServer((request, response) => {
      request.resume();
      request.on("end", () => {
        response.writeHead(200, { "Content-Type": "application/json" });
        response.end(request.url.startsWith("/ai/analyze") ? '{"intent":"CANCEL_ORDER","confidence":"high"' : '{"count":0}');
      });
    });
    await new Promise((resolve, reject) => stub.once("error", reject).listen(8000, resolve));
    try {
      const f = fixture("e07");
      const created = await customer(f.customerId).create("주문 취소해주세요");
      const caseId = created.json.conversation.id;
      const analysis = await waitFor("실패 기록", () => latestRun(caseId), 30000);
      expect(analysis.reason === "INVALID_AI_OUTPUT", `${analysis.disposition} ${analysis.reason}`);
      const approvals = one(`SELECT count(*) FROM approvals WHERE conversation_id=${caseId}`);
      expect(approvals === "0" && aiPublicCount(caseId) === 0 && orderState(f.orderId).calls === 0, "실패 후 승인·답변·거래 변경");
      return `Case ${caseId} ${analysis.reason} (${analysis.failureStage}), 승인 요청 0`;
    } finally {
      stub.close();
    }
  }, { manual: true }],
  ["E2E-08", "Provider 실패 → PROVIDER_FAILURE로 사람 응답 필요 (AI 서버를 내린 상태에서 실행)", async () => {
    const f = fixture("e08");
    const created = await customer(f.customerId).create("주문한 상품 언제 발송되나요?");
    const caseId = created.json.conversation.id;
    const analysis = await waitFor("실패 기록", () => latestRun(caseId), 30000);
    expect(analysis.disposition === "FAILURE" || analysis.reason === "PROVIDER_FAILURE", `${analysis.disposition} ${analysis.reason}`);
    expect(analysis.failureStage === "PROVIDER", `실패 단계 ${analysis.failureStage}`);
    expect(aiPublicCount(caseId) === 0 && orderState(f.orderId).calls === 0, "실패 후 답변 또는 거래 변경");
    // R4 상담 보조는 초안 없이 확인된 맥락과 실패 사유만 준다
    const assist = (await console_(MANAGER).detail(caseId)).json.agentAssist;
    expect(assist?.route === "R4_FAILURE" && !assist.draftResponse && !assist.summary, `R4 상담 보조 ${JSON.stringify(assist)}`);
    expect(assist.orderFacts?.orderId === f.orderId, "확인된 주문 맥락 없음");
    return `Case ${caseId} ${analysis.reason} (${analysis.failureStage}), 상담 보조 초안 없음`;
  }, { manual: true }],
];

const results = [];
for (const [id, title, body, options = {}] of scenarios) {
  if (only ? !only.includes(id) : options.manual) continue;
  try {
    results.push({ id, title, ok: true, note: await body() });
  } catch (error) {
    results.push({ id, title, ok: false, note: error.message });
  }
}
for (const r of results) console.log(`${r.ok ? "PASS" : "FAIL"}  ${r.id.padEnd(10)} ${r.title}\n      ${r.note}`);
const failed = results.filter((r) => !r.ok).length;
console.log(`\n${results.length}개 중 ${results.length - failed}개 통과`);
process.exit(failed ? 1 : 0);
