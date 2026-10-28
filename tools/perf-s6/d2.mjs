// S6 D2: 직원 세션 20개로 초당 10번(열린 고리: 응답을 기다리지 않고 100ms마다 하나), 정해진 시간 동안 조회 부하.
// 고객 찾기·기본 정보·상태·타임라인(20건)·상담 목록을 고르게 섞는다. 실패도 빼지 않고 상태 코드별로 센다.
//   node d2.mjs <백엔드 주소> <초> <결과 JSON>      (합성 환경 전용, f0 합성 직원 비밀번호)
import { writeFileSync } from "node:fs";

const [base, seconds, out] = process.argv.slice(2);
const PASSWORD = "f0-synthetic-Passw0rd!";
// 다섯 종류 요청을 모두 쓸 수 있는 직책만(대표·운영 관리자·CS 팀장). 마케팅 담당자는 상태 조회, 상담사는 고객 찾기가 막혀 있다.
const ACCOUNTS = ["f0-owner@f0.relayops.test", "f0-admin@f0.relayops.test", "f0-manager@f0.relayops.test"];
const USERS = 20, RPS = Number(process.env.D2_RPS ?? 10);

async function session(email) {
  const jar = new Map();
  const cookie = () => [...jar].map(([k, v]) => `${k}=${v}`).join("; ");
  const keep = (res) => {
    for (const c of res.headers.getSetCookie?.() ?? []) { const [kv] = c.split(";"); const i = kv.indexOf("="); jar.set(kv.slice(0, i), kv.slice(i + 1)); }
  };
  const csrf = async () => { const r = await fetch(`${base}/api/console/auth/csrf`, { headers: { cookie: cookie() } }); keep(r); return (await r.json()).token; };
  let t = await csrf();
  let r = await fetch(`${base}/api/console/auth/login`, { method: "POST", headers: { "content-type": "application/json", "x-csrf-token": t, cookie: cookie() },
    body: JSON.stringify({ email, password: PASSWORD }) });
  keep(r);
  if (r.status !== 200) throw new Error(`login ${email} ${r.status}`);
  const login = await r.json();
  if (!login.selectedOrganization) {
    // 여러 회사 소속(예: CS 팀장)은 회사를 골라야 한다. 로그인 뒤 새 CSRF 토큰으로 회사 A를 고른다.
    const org = login.organizations.find((o) => o.name === "F0 시험 회사 A");
    t = await csrf();
    r = await fetch(`${base}/api/console/auth/organization`, { method: "POST", headers: { "content-type": "application/json", "x-csrf-token": t, cookie: cookie() },
      body: JSON.stringify({ organizationId: org.id }) });
    keep(r);
    if (r.status !== 200) throw new Error(`organization ${email} ${r.status}`);
  }
  return { get: async (path) => { const res = await fetch(`${base}${path}`, { headers: { cookie: cookie() } }); await res.arrayBuffer(); return res.status; } };
}

const users = [];
for (let i = 0; i < USERS; i++) users.push(await session(ACCOUNTS[i % ACCOUNTS.length]));
const maxCustomer = 100000;
const kinds = [
  (u, n) => u.get(`/api/console/crm/customers?q=s6-${n}`),
  (u, n) => u.get(`/api/console/crm/customers/${n}/profile`),
  (u, n) => u.get(`/api/console/customers/${n}/state`),
  (u, n) => u.get(`/api/console/customers/${n}/timeline?limit=20`),
  (u) => u.get(`/api/console/crm/conversations?size=20`),
];
const names = ["search", "profile", "state", "timeline", "conversations"];
// D2_KINDS=search,profile,state,timeline 처럼 일부만 고를 수 있다(상담 목록 계약 결정 전 측정용). 기본은 다섯 가지 모두.
// D2_RPS로 초당 요청 수를 바꾼다(기본 10). 상담 목록만 따로 잴 때 다섯 가지 섞음 안의 몫(초당 2)과 맞추는 데 쓴다.
const only = (process.env.D2_KINDS ?? "").split(",").filter(Boolean);
if (only.length) { for (let i = names.length - 1; i >= 0; i--) if (!only.includes(names[i])) { names.splice(i, 1); kinds.splice(i, 1); } }
const samples = [];
const total = Number(seconds) * RPS;
const started = performance.now();
const pending = [];
for (let i = 0; i < total; i++) {
  const due = started + (i * 1000) / RPS;
  const wait = due - performance.now();
  if (wait > 0) await new Promise((ok) => setTimeout(ok, wait));
  const k = i % kinds.length, n = 2 + Math.floor(Math.random() * maxCustomer), u = users[i % USERS];
  const t0 = performance.now();
  pending.push(kinds[k](u, n).then((status) => samples.push({ kind: names[k], status, ms: performance.now() - t0, lateMs: t0 - due }),
    (err) => samples.push({ kind: names[k], status: "ERR", error: String(err), ms: performance.now() - t0, lateMs: t0 - due })));
}
await Promise.all(pending);
const pct = (xs, p) => { const s = [...xs].sort((a, b) => a - b); return s.length ? s[Math.min(s.length - 1, Math.ceil((p / 100) * s.length) - 1)] : null; };
const by = {};
for (const s of samples) {
  const b = (by[s.kind] ??= { n: 0, statuses: {}, ms: [] });
  b.n++; b.statuses[s.status] = (b.statuses[s.status] ?? 0) + 1; b.ms.push(s.ms);
}
const summary = {
  base, seconds: Number(seconds), users: USERS, targetRps: RPS, sent: samples.length,
  achievedRps: samples.length / ((performance.now() - started) / 1000),
  errors: samples.filter((s) => s.status === "ERR" || s.status >= 500).length,
  non2xx: samples.filter((s) => !(s.status >= 200 && s.status < 300)).length,
  p50: pct(samples.map((s) => s.ms), 50), p95: pct(samples.map((s) => s.ms), 95), p99: pct(samples.map((s) => s.ms), 99), max: Math.max(...samples.map((s) => s.ms)),
  maxSendLateMs: Math.max(...samples.map((s) => s.lateMs)),
  byKind: Object.fromEntries(Object.entries(by).map(([k, v]) => [k, { n: v.n, statuses: v.statuses, p50: pct(v.ms, 50), p95: pct(v.ms, 95), max: Math.max(...v.ms) }])),
};
writeFileSync(out, JSON.stringify({ summary, samples }, null, 1));
console.log(JSON.stringify(summary));
