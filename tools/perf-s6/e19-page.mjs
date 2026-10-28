// 상담 목록 첫 쪽 응답을 한 번 받아 저장(전후 큐별 수 비교용). node page.mjs <주소> <결과 파일>
import { writeFileSync } from "node:fs";
const [base, out] = process.argv.slice(2);
const jar = new Map();
const cookie = () => [...jar].map(([k, v]) => `${k}=${v}`).join("; ");
const keep = (r) => { for (const c of r.headers.getSetCookie?.() ?? []) { const [kv] = c.split(";"); const i = kv.indexOf("="); jar.set(kv.slice(0, i), kv.slice(i + 1)); } };
let r = await fetch(`${base}/api/console/auth/csrf`); keep(r); const t = (await r.json()).token;
r = await fetch(`${base}/api/console/auth/login`, { method: "POST", headers: { "content-type": "application/json", "x-csrf-token": t, cookie: cookie() },
  body: JSON.stringify({ email: "f0-owner@f0.relayops.test", password: "f0-synthetic-Passw0rd!" }) }); keep(r);
if (r.status !== 200) throw new Error(`login ${r.status}`);
r = await fetch(`${base}/api/console/crm/conversations?size=20`, { headers: { cookie: cookie() } });
writeFileSync(out, JSON.stringify({ status: r.status, body: await r.json() }, null, 1));
