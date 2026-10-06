#!/usr/bin/env node
// 고객 의견 화면(MVP 2 첫 조각) 데모 데이터. TEST-PLAN 4.4: 마이그레이션 시드 없이 공개 API만 쓴다.
// 고객이 문의를 만들고 → 팀장이 해결로 바꾸고 → 고객이 해결 확인해 종료된 Case를 만든 뒤, 수집과 분석까지 실행한다.
// 대화 문장은 합성 예시다. 정답셋(data/voc-observation-eval.json)과 겹치지 않게 따로 적었다.
//
// 준비: PostgreSQL, Java(RELAYOPS_AI_ENABLED=true), Python(AI_PROVIDER=local 또는 gemini), Next.js
// 환경 변수
//   RELAYOPS_DEMO_WEB   기본 http://localhost:3000 (Next.js 프록시 /backend → Java /api)
//   RELAYOPS_DEMO_AUTH  데모 서버 기본 인증 "사용자:비밀번호" (로컬은 비움)

const WEB = process.env.RELAYOPS_DEMO_WEB ?? "http://localhost:3000";
const AUTH = process.env.RELAYOPS_DEMO_AUTH;
const MANAGER = "1";
const CUSTOMER = "1";

const conversations = [
  ["어제 받은 샐러드 채소가 신선하고 양도 넉넉해요", "다만 드레싱 통 뚜껑이 열려서 포장 안이 다 젖었어요"],
  ["운동화 260으로 시켰는데 발볼이 좁아서 꽉 껴요", "교환하려면 어떻게 해야 하나요?"],
  ["주문하고 닷새째인데 아직 출발도 안 했네요", "문의 남겼더니 답은 빨리 주셔서 그건 감사해요"],
  ["블렌더 버튼을 눌러도 작동이 안 돼요", "환불은 며칠 걸리나요?"],
  ["포장이 꼼꼼해서 하나도 안 깨지고 잘 왔어요 👍"],
  ["주문번호 20261006-0007 입니다"],
];

async function call(method, path, headers, body) {
  const response = await fetch(`${WEB}/backend${path}`, {
    method,
    headers: {
      "Content-Type": "application/json", "X-Organization-Id": "1", ...headers,
      ...(AUTH ? { Authorization: `Basic ${Buffer.from(AUTH).toString("base64")}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* 본문 없음 */ }
  if (!response.ok) throw new Error(`${method} ${path} → ${response.status} ${json?.code ?? ""} ${json?.message ?? text.slice(0, 200)}`);
  return json;
}
const asCustomer = { "X-Customer-Id": CUSTOMER };
const asManager = { "X-Actor-Id": MANAGER };

async function closedCase(messages) {
  const created = await call("POST", "/customer/conversations", asCustomer, { subject: "데모: 고객 의견", message: messages[0] });
  const id = created.conversation.id;
  for (const body of messages.slice(1)) await call("POST", `/customer/conversations/${id}/messages`, asCustomer, { body });
  let status = (await call("GET", `/customer/conversations/${id}`, asCustomer)).conversation.status;
  if (status === "IN_PROGRESS" || status === "SNOOZED") {
    // 해결로 바꾸려면 고객에게 보낸 최종 답변이 있어야 한다(FINAL_RESPONSE_REQUIRED)
    await call("POST", `/console/conversations/${id}/messages`, asManager,
      { body: "말씀하신 내용 확인했고 안내드린 대로 처리했습니다. 더 필요한 점이 있으면 알려주세요.", internal: false });
    await call("PATCH", `/console/conversations/${id}/status`, asManager, { status: "RESOLVED", reason: "데모: 안내 완료" });
    status = "RESOLVED";
  }
  if (status === "RESOLVED") await call("POST", `/customer/conversations/${id}/resolution`, asCustomer, { resolved: true });
  return id;
}

const ids = [];
for (const messages of conversations) {
  try { ids.push(await closedCase(messages)); }
  catch (error) { console.error(`종료 Case를 만들지 못함: ${error.message}`); }
}
console.log(`종료 Case ${ids.length}건: ${ids.join(", ")}`);

const collected = await call("POST", "/console/voc/collections", asManager, {});
console.log(`수집: 새 원천 ${collected.created}건`);

const total = { succeeded: 0, partial: 0, failed: 0 };
for (;;) {
  // 3건씩: 원천당 Java 제한 60초 × 3이 화면 프록시 제한(200초) 안에 들어온다
  const result = await call("POST", "/console/voc/extractions", asManager, { limit: 3 });
  if (result.succeeded + result.partial + result.failed === 0) break;
  for (const key of Object.keys(total)) total[key] += result[key];
}
console.log(`분석: 성공 ${total.succeeded} · 일부 제외 ${total.partial} · 실패 ${total.failed}`);

const page = await call("GET", "/console/voc/observations?size=50", asManager);
console.log(`저장된 의견 조각 ${page.total}개`);
for (const item of page.items.slice(0, 12)) {
  console.log(`- Case #${item.conversationId} “${item.quote.replaceAll("\n", " ")}” → ${item.current.subjectType}/${item.current.attribute}/${item.current.polarity}`);
}
