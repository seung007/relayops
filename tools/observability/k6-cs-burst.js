// CS 문의 몰림 6분 시험(2026-11-05 결정 기록 "대용량 처리"). 평소 1분 → 몰림(평소의 10배) 3분 → 회복 2분.
// 고객이 실제로 들어오는 길(입구 Caddy → 방문자 문의 API)로 문의를 넣는다. 문장은 합성 문의(cs-burst-messages.json, apps/ai 합성 생성기 시드 20261105)에서 고른다.
// 성공 기준: 접수 실패율 0.1% 이하. 빠진 일 0건은 시험 뒤 cs-burst-report.sql로 DB에서 확인한다.
//   k6 run -e BASE=http://127.0.0.1:18892 -e EDGE=<RELAYOPS_EDGE_SECRET> -e ORG=<회사 id> -e RATE=5 tools/observability/k6-cs-burst.js
import http from "k6/http";
import { check } from "k6";

const BASE = __ENV.BASE || "http://127.0.0.1:18892";
const EDGE = __ENV.EDGE;
const ORG = __ENV.ORG;
const RATE = Number(__ENV.RATE || 5);
const MESSAGES = JSON.parse(open("./cs-burst-messages.json"));

export const options = {
  scenarios: {
    burst: {
      executor: "ramping-arrival-rate", startRate: RATE, timeUnit: "1s", preAllocatedVUs: 40, maxVUs: 200,
      stages: [
        { target: RATE, duration: "1m" },           // 평소
        { target: RATE * 10, duration: "5s" },      // 몰림 시작
        { target: RATE * 10, duration: "2m55s" },   // 몰림 3분
        { target: RATE, duration: "5s" },           // 회복 시작
        { target: RATE, duration: "1m55s" },        // 회복 2분
      ],
    },
  },
  thresholds: { http_req_failed: ["rate<0.001"] },
  summaryTrendStats: ["p(50)", "p(95)", "p(99)", "max"],
};

export function setup() {
  if (!EDGE || EDGE.length < 32 || !ORG) throw new Error("EDGE(입구 비밀값 32자 이상)와 ORG(회사 id)가 필요합니다");
}

export default function () {
  const m = MESSAGES[Math.floor(Math.random() * MESSAGES.length)];
  const res = http.post(`${BASE}/api/customer/visitor-conversations`,
    JSON.stringify({ organizationId: ORG, subject: m.subject, message: m.message }),
    { headers: { "content-type": "application/json", "X-RelayOps-Edge": EDGE,
                 "X-RelayOps-Client-IP": `10.9.${__VU % 250}.${__ITER % 250}` },
      tags: { kind: "visitor_start" } });
  check(res, { "접수 201": (r) => r.status === 201 });
}
