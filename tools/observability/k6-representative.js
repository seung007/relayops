// R5 대표 부하(일회성, 상주 서비스 아님): 관측이 실제 요청을 모으는지와 관측 묶음이 더하는 자원을 보려는 짧은 부하다.
// 전체 부하 시험(S6 D2a·R1)을 다시 하는 것이 아니며, 숫자를 성능 목표로 쓰지 않는다. 합성 환경 전용(f0 합성 직원 비밀번호).
// 섞기는 D2와 같다: 고객 찾기·기본 정보·상태·타임라인(20건)·상담 목록(20건). 열린 고리(초당 RATE번, 응답을 기다리지 않음).
//   docker run --rm --network <앱 입구 망> -v $PWD/tools/observability:/s:ro grafana/k6:1.2.3 run \
//     -e BASE=http://caddy:18880/backend -e MIN_ID=… -e MAX_ID=… -e RATE=10 -e DURATION=120s /s/k6-representative.js
import http from "k6/http";
import { check } from "k6";

const BASE = __ENV.BASE;
const PASSWORD = "f0-synthetic-Passw0rd!";
const ACCOUNTS = ["f0-owner@f0.relayops.test", "f0-admin@f0.relayops.test"];
const MIN_ID = Number(__ENV.MIN_ID), MAX_ID = Number(__ENV.MAX_ID);

export const options = {
  scenarios: {
    mix: { executor: "constant-arrival-rate", rate: Number(__ENV.RATE || 10), timeUnit: "1s", duration: __ENV.DURATION || "120s",
           preAllocatedVUs: 20, maxVUs: 40 },
  },
  summaryTrendStats: ["p(50)", "p(95)", "p(99)", "max"],
  // 로그인 세션을 반복 사이에 유지한다(k6 기본은 반복마다 쿠키를 지움)
  noCookiesReset: true,
};

let loggedIn = false;
function login() {
  const csrf = http.get(`${BASE}/console/auth/csrf`).json("token");
  const res = http.post(`${BASE}/console/auth/login`, JSON.stringify({ email: ACCOUNTS[__VU % ACCOUNTS.length], password: PASSWORD }),
    { headers: { "content-type": "application/json", "x-csrf-token": csrf } });
  check(res, { "login 200": (r) => r.status === 200 });
  loggedIn = res.status === 200;
}

const KINDS = [
  (id, n) => [`/console/crm/customers?q=s6-${n}`, "search"],
  (id) => [`/console/crm/customers/${id}/profile`, "profile"],
  (id) => [`/console/customers/${id}/state`, "state"],
  (id) => [`/console/customers/${id}/timeline?limit=20`, "timeline"],
  () => [`/console/crm/conversations?size=20`, "conversations"],
];

export default function () {
  if (!loggedIn) login();
  const id = MIN_ID + Math.floor(Math.random() * (MAX_ID - MIN_ID + 1));
  const [path, kind] = KINDS[__ITER % KINDS.length](id, 1 + Math.floor(Math.random() * 3000));
  const res = http.get(`${BASE}${path}`, { tags: { kind } });
  check(res, { "not 5xx": (r) => r.status < 500 });
}
