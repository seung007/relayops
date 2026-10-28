// Kubernetes 배포 뒤 최소 점검(CI·PC 공용). 입구 127.0.0.1:18892를 Vercel 화면 서버처럼 부른다(입구 비밀값·방문자 주소 머리글).
// 확인: API 2개가 서로 다른 노드·둘 다 요청을 받음(쿠키 하나로), 6직책 로그인·회사·직책 유지, 회사 격리, CSRF, Secure 쿠키, 방문자별 로그인 제한, 입구 차단.
// 환경 변수: EDGE(입구 비밀값), F0_PASSWORD(합성 직원 비밀번호). 값은 출력하지 않는다.
import { execFileSync } from "node:child_process";
const BASE = process.env.GW ?? "http://127.0.0.1:18892";
const ctx = ["--context", process.env.KUBE_CONTEXT ?? "kind-relayops", "-n", "relayops"];
const kubectl = (...a) => execFileSync("kubectl", [...ctx, ...a], { encoding: "utf8" });
const out = []; const check = (n, ok, d = "") => out.push(`${ok ? "PASS" : "FAIL"} ${n}${d ? " — " + d : ""}`);
function session(ip, edge = process.env.EDGE) {
  const jar = new Map(); const cookie = () => [...jar].map(([k, v]) => `${k}=${v}`).join("; ");
  const req = async (method, path, body, token, extra = {}) => {
    const r = await fetch(BASE + path, { method, redirect: "manual", headers: { cookie: cookie(), ...(edge ? { "x-relayops-edge": edge } : {}), "x-relayops-client-ip": ip,
      ...(body ? { "content-type": "application/json" } : {}), ...(token ? { "x-csrf-token": token } : {}), ...extra }, body: body ? JSON.stringify(body) : undefined });
    const sc = r.headers.getSetCookie?.() ?? [];
    for (const c of sc) { const [kv] = c.split(";"); const i = kv.indexOf("="); jar.set(kv.slice(0, i), kv.slice(i + 1)); }
    let json = null; try { json = await r.json(); } catch {}
    return { status: r.status, json, sc };
  };
  return { req };
}
async function login(email, ip, company = "F0 시험 회사 A") {
  const s = session(ip);
  const t = (await s.req("GET", "/api/console/auth/csrf")).json?.token;
  const l = await s.req("POST", "/api/console/auth/login", { email, password: process.env.F0_PASSWORD }, t);
  if (l.status !== 200) throw new Error(`login ${email} ${l.status}`);
  let token = (await s.req("GET", "/api/console/auth/csrf")).json?.token;
  if (!l.json?.selectedOrganization) {
    const o = l.json.organizations.find((x) => x.name === company);
    await s.req("POST", "/api/console/auth/organization", { organizationId: o.id }, token);
    token = (await s.req("GET", "/api/console/auth/csrf")).json?.token;
  }
  return { ...s, token, login: l, get: (p) => s.req("GET", p), post: (p, b) => s.req("POST", p, b ?? {}, token) };
}
const served = (pod) => execFileSync("kubectl", ["--context", ctx[1], "get", "--raw", `/api/v1/namespaces/relayops/pods/${pod}:9464/proxy/actuator/prometheus`], { encoding: "utf8" })
  .split("\n").filter((l) => l.startsWith("http_server_requests_seconds_count{") && l.includes('uri="/api/console/me"')).reduce((n, l) => n + Number(l.split(" ").pop()), 0);
const api = JSON.parse(kubectl("get", "pods", "-l", "app=api", "-o", "json")).items.filter((p) => !p.metadata.deletionTimestamp).map((p) => ({ name: p.metadata.name, node: p.spec.nodeName }));
check("API 2개, 서로 다른 노드", api.length >= 2 && new Set(api.map((p) => p.node)).size >= 2, api.map((p) => `${p.name}@${p.node}`).join(", "));
const before = api.map((p) => served(p.name));
const roles = { OWNER: "f0-owner", ADMIN: "f0-admin", MANAGER: "f0-manager", AGENT: "f0-agent", MARKETER: "f0-marketer", PLANNER: "f0-planner" };
let ok = 0, total = 0;
for (const [role, user] of Object.entries(roles)) {
  const s = await login(`${user}@f0.relayops.test`, "198.51.100.20");
  for (let i = 0; i < 10; i++) { const me = await s.get("/api/console/me"); total++; if (me.status === 200 && me.json?.organization?.role === role) ok++; }
}
check("6직책 × 10회: 같은 직책·회사", ok === total, `${ok}/${total}`);
const after = api.map((p) => served(p.name));
check("두 API가 모두 요청 처리(sticky 없음)", after.every((a, i) => a > before[i]), api.map((p, i) => `${p.name}=${after[i] - before[i]}`).join(", "));
const b = await login("f0-b-owner@f0.relayops.test", "198.51.100.21", "F0 시험 회사 B");
check("회사 격리(B 대표 목록에 A 없음)", !b.login.json.organizations.some((o) => o.name === "F0 시험 회사 A"));
const m = await login("f0-manager@f0.relayops.test", "198.51.100.22");
check("CSRF 없는 쓰기 403", (await m.req("POST", "/api/console/auth/organization", { organizationId: "1" })).status === 403);
const fresh = session("198.51.100.23"); const t = (await fresh.req("GET", "/api/console/auth/csrf")).json?.token;
const lg = await fresh.req("POST", "/api/console/auth/login", { email: "f0-planner@f0.relayops.test", password: process.env.F0_PASSWORD }, t);
const cookie = lg.sc.find((c) => c.startsWith("RELAYOPS_SESSION=")) ?? "";
check("세션 쿠키 Secure·HttpOnly·SameSite=Lax", /;\s*Secure/i.test(cookie) && /HttpOnly/i.test(cookie) && /SameSite=Lax/i.test(cookie));
const ipA = `203.0.113.${50 + Math.floor(Math.random() * 150)}`;
const codes = [];
for (let i = 0; i < 7; i++) { const s = session(ipA); const tk = (await s.req("GET", "/api/console/auth/csrf")).json?.token;
  codes.push((await s.req("POST", "/api/console/auth/login", { email: `nobody${i}@example.test`, password: "x" }, tk, { "x-forwarded-for": "192.0.2.99" })).status); }
check("방문자별 로그인 실패 제한(위조 XFF 무시)", codes.slice(0, 5).every((c) => c === 401) && codes.slice(5).every((c) => c === 429), codes.join(","));
check("입구 비밀값 없음 404", (await session("198.51.100.24", "").req("GET", "/api/console/auth/csrf")).status === 404);
check("관리 주소 404", (await session("198.51.100.24").req("GET", "/actuator/health")).status === 404);
console.log(out.join("\n"));
process.exitCode = out.some((l) => l.startsWith("FAIL")) ? 1 : 0;
