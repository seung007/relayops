// 빌드 결과(out/) 검사: 내부 주소·비밀값처럼 보이는 문자열이 없고, 페이지가 가리키는 파일이 실제로 있으며, CRM API를 부르는 코드가 없는지.
import { readdirSync, readFileSync, statSync, existsSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// URL.pathname은 Windows(/C:/…)·한글·공백 경로에서 실제 경로가 아니다. 운영체제 경로로 바꾼다.
const out = fileURLToPath(new URL("../out/", import.meta.url));
const files = [];
const walk = (d) => { for (const f of readdirSync(d)) { const p = join(d, f); statSync(p).isDirectory() ? walk(p) : files.push(p); } };
walk(out);
const text = files.filter((f) => /\.(html|js|css|txt|json)$/.test(f));
// localhost는 Next 프레임워크 묶음의 주소 해석 코드에도 들어 있어 페이지 HTML·텍스트에서만 본다
const pageOnly = [/localhost/i];
const banned = [/127\.0\.0\.1/, /\/api\/console/, /\/backend\//, /:8080\b/, /:18880\b/, /:18881\b/, /BEGIN [A-Z ]*PRIVATE KEY/, /RELAYOPS_[A-Z_]+=/, /Passw0rd/i, /ghp_[A-Za-z0-9]{20,}/];
const problems = [];
for (const f of text) {
  const s = readFileSync(f, "utf8");
  for (const b of banned) if (b.test(s)) problems.push(`${f.slice(out.length)}: ${b}`);
  if (/\.(html|txt)$/.test(f)) for (const b of pageOnly) if (b.test(s)) problems.push(`${f.slice(out.length)}: ${b}`);
}
const html = readFileSync(join(out, "index.html"), "utf8");
for (const m of html.matchAll(/(?:src|href|poster)="(\/[^"#?]*)"/g)) {
  const p = m[1].endsWith("/") ? m[1] + "index.html" : m[1];
  if (!existsSync(join(out, p))) problems.push(`없는 파일을 가리킴: ${m[1]}`);
}
if (problems.length) { console.error("공개 페이지 검사 실패\n" + problems.join("\n")); process.exit(1); }
console.log(`공개 페이지 검사 통과: 파일 ${files.length}개, 내부 주소·비밀값 없음, 링크 대상 모두 있음`);
