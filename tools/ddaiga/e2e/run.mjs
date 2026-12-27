// 사이트(뛰다가 아메리카노)의 실제 코드와 RelayOps의 실제 묶음을 이 컴퓨터에서 맞물려 한 바퀴 돌린다(설계서 2부 10장, 배포 문서 17-7).
//
//   node tools/ddaiga/e2e/run.mjs                  # 사이트를 새로 받고, 이미지를 만들고, 한 바퀴 돌리고, 모두 내린다
//   node tools/ddaiga/e2e/run.mjs --site <폴더>    # 이미 받아 둔 사이트 폴더로(.env 파일이 있으면 거절한다)
//   node tools/ddaiga/e2e/run.mjs --branch main    # 사이트의 다른 브랜치로
//   node tools/ddaiga/e2e/run.mjs --prebuilt 3     # relayops-*:ddaiga-e2e 이미지를 미리 만들었을 때(숫자는 고객 화면을 만든 회사 번호)
//   node tools/ddaiga/e2e/run.mjs --keep           # 끝나고 내리지 않는다(내리기: --down)
//   node tools/ddaiga/e2e/run.mjs --down           # 이 시험이 띄운 묶음과 볼륨, 작업 폴더만 지운다
//
// 필요한 것: Node 20 이상, Docker, Java 17, git, PowerShell(Windows 5.1 이상, 다른 곳은 pwsh 7). 여유 디스크 5GB쯤.
// 평소 묶음(relayops-synthetic)의 DB 볼륨·.env·이미지는 건드리지 않는다. 포트와 네트워크 주소가 겹치므로 평소 묶음이 떠 있으면 시작하지 않는다.
// 비밀값은 돌릴 때마다 새로 만들고 끝나면 지운다. 실제 Supabase·Vercel 값과 실제 문의는 쓰지 않는다. CI에는 넣지 않는다.
import { spawn, spawnSync } from "node:child_process";
import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, openSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, "../../..");
const WINDOWS = process.platform === "win32";
const PROJECT = "relayops-ddaiga-e2e";
const SITE_PROJECT = "relayops-ddaiga-e2e-site";
const IMAGE_TAG = "ddaiga-e2e";
const WORK_PREFIX = "relayops-ddaiga-e2e-";
const APPS = ["backend", "ai", "web", "customer"];
const SITE_PORT = 18950;
const SITE_DB_PORT = 18951;
const NO_SECRET_PORT = 18952;
const STAFF = "http://127.0.0.1:18880/backend/console";
const STAFF_EMAIL = "f0-manager@f0.relayops.test";

const { values: opt } = parseArgs({
  options: {
    site: { type: "string" },
    repo: { type: "string", default: "https://github.com/seung007/ddaiga-americano.git" },
    branch: { type: "string", default: "claude/cool-sagan-juwrnr" },
    prebuilt: { type: "string" },
    keep: { type: "boolean", default: false },
    down: { type: "boolean", default: false },
  },
});

// ─── 도움 ─────────────────────────────────────────────────────

const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const say = (text) => console.log(`[${new Date().toISOString().slice(11, 19)}] ${text}`);
const hex = (bytes) => randomBytes(bytes).toString("hex");

/** 명령 하나. 실패하면 끝 20줄과 함께 멈춘다. 넘긴 환경 값은 찍지 않는다. */
function run(command, args, { cwd = ROOT, env = {}, input, quiet = false, check = true } = {}) {
  const r = spawnSync(command, args, { cwd, env: { ...process.env, ...env }, input, encoding: "utf8", maxBuffer: 256 * 1024 * 1024, shell: WINDOWS && command === "npm" });
  if (r.error) throw new Error(`${command} 를 실행하지 못함: ${r.error.message}`);
  if (check && r.status !== 0) {
    if (!quiet) console.error(`${r.stdout ?? ""}\n${r.stderr ?? ""}`.trim().split("\n").slice(-20).join("\n"));
    throw new Error(`${command} ${args.slice(0, 3).join(" ")} … 실패(종료 코드 ${r.status})`);
  }
  return r.stdout;
}

async function until(what, probe, { seconds = 90, every = 1000 } = {}) {
  const deadline = Date.now() + seconds * 1000;
  let last;
  for (;;) {
    try {
      const value = await probe();
      if (value) return value;
      last = undefined;
    } catch (e) {
      last = e;
    }
    if (Date.now() > deadline) throw new Error(`${seconds}초 안에 되지 않음: ${what}${last ? ` (${last.message})` : ""}`);
    await sleep(every);
  }
}

const same = (actual, expected, what) => {
  if (JSON.stringify(actual) !== JSON.stringify(expected)) throw new Error(`${what}: 기대 ${JSON.stringify(expected)}, 실제 ${JSON.stringify(actual)}`);
};
const must = (condition, what) => {
  if (!condition) throw new Error(what);
};

const portFree = (port) => new Promise((done) => {
  const server = createServer().once("error", () => done(false)).once("listening", () => server.close(() => done(true)));
  server.listen(port, "127.0.0.1");
});

// ─── 표 ───────────────────────────────────────────────────────

const rows = [];
let blocked = false;
/** 걸음 하나. base 걸음(뒤의 걸음이 딛고 서는 것)이 실패하면 뒤는 돌리지 않고 "안 돌림"으로 적는다. */
async function step(name, body, { base = false } = {}) {
  if (blocked) {
    rows.push({ name, ok: false, skipped: true, note: "앞의 바탕 걸음이 실패해 돌리지 않음" });
    return;
  }
  try {
    const result = (await body()) ?? "";
    const note = result.instead ?? result;
    const label = result.instead ? "통과(DB로 대신)" : "통과";
    rows.push({ name, ok: true, label, note });
    say(`${label}  ${name}${note ? ` · ${note}` : ""}`);
  } catch (e) {
    rows.push({ name, ok: false, note: e.message });
    blocked = base;
    say(`실패  ${name} · ${e.message}`);
  }
}

// ─── 두 묶음 ──────────────────────────────────────────────────

const siteDbCompose = (env, ...args) => run("docker", ["compose", "-f", join(HERE, "site-db/compose.yaml"), ...args], { env });
const anySiteEnv = { SITE_DB_PASSWORD: "x", SITE_JWT_SECRET: "x", SITE_DB_PORT: String(SITE_DB_PORT) };

/** 이 시험의 이름이 붙은 컨테이너·볼륨·네트워크만 지운다. 이름표로 골라 평소 묶음에는 닿지 않는다. */
function down() {
  for (const project of [PROJECT, SITE_PROJECT]) {
    const label = `label=com.docker.compose.project=${project}`;
    const ids = (args) => run("docker", args).split("\n").map((s) => s.trim()).filter(Boolean);
    const containers = ids(["ps", "-aq", "--filter", label]);
    if (containers.length) run("docker", ["rm", "-f", "-v", ...containers]);
    const volumes = ids(["volume", "ls", "-q", "--filter", label]);
    if (volumes.length) run("docker", ["volume", "rm", ...volumes]);
    const networks = ids(["network", "ls", "-q", "--filter", label]);
    if (networks.length) run("docker", ["network", "rm", ...networks]);
  }
}

async function preflight() {
  run("docker", ["info", "--format", "{{.ServerVersion}}"]);
  const usual = run("docker", ["ps", "--filter", "label=com.docker.compose.project=relayops-synthetic", "--format", "{{.Names}}"]).trim();
  if (usual) throw new Error("평소 묶음(relayops-synthetic)이 떠 있어요. 포트와 네트워크 주소가 겹치니 deploy/pc/stop.ps1 로 내린 뒤 다시 돌려 주세요(자료는 남아요).");
  down();
  for (const port of [18880, 18881, 18890, SITE_PORT, SITE_DB_PORT, NO_SECRET_PORT]) must(await portFree(port), `포트 ${port} 를 다른 프로그램이 쓰고 있어요`);
}

function volumesOutside() {
  return run("docker", ["volume", "ls", "--format", "{{.Name}}"]).split("\n").map((s) => s.trim()).filter((v) => v && !v.startsWith(PROJECT)).sort();
}

function getSite(work) {
  let dir = opt.site ? resolve(opt.site) : join(work, "site");
  if (!opt.site) {
    say(`사이트를 받음(읽기만): ${opt.branch}`);
    run("git", ["clone", "--quiet", "--depth", "1", "--branch", opt.branch, opt.repo, dir]);
  }
  const envFiles = readdirSync(dir).filter((f) => f.startsWith(".env") && f !== ".env.example");
  must(envFiles.length === 0, `사이트 폴더에 ${envFiles.join(", ")} 가 있어요. 실제 값이 섞이지 않게 새로 받은 폴더에서만 돌려요`);
  const commit = run("git", ["-C", dir, "rev-parse", "--short", "HEAD"]).trim();
  return { dir, commit };
}

const jwt = (role, secret) => {
  const part = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
  const head = `${part({ alg: "HS256", typ: "JWT" })}.${part({ role, iss: "e2e", exp: Math.floor(Date.now() / 1000) + 24 * 3600 })}`;
  return `${head}.${createHmac("sha256", secret).update(head).digest("base64url")}`;
};

/** 사이트 DB: Supabase 역할 → 커뮤니티 SQL(날짜순) → 문의 SQL. 신발 추천 통계와 옛 피드백 표는 문의와 상관없어 뺀다. */
async function startSiteDb(site, env) {
  siteDbCompose(env, "up", "-d", "--wait", "db");
  const psql = (sql, ...args) => run("docker", ["exec", "-i", `${SITE_PROJECT}-db-1`, "psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-q", ...args], { input: sql });
  psql(readFileSync(join(HERE, "site-db/roles.sql"), "utf8"), "-v", `pw=${env.SITE_DB_PASSWORD}`);
  const files = readdirSync(join(site.dir, "supabase")).filter((f) => /^\d{4}-\d{2}-\d{2}_.*\.sql$/.test(f) && !/finder|feedback|soft_delete/.test(f)).sort();
  must(files.at(-1)?.endsWith("_contact.sql"), `문의 SQL이 마지막이 아님: ${files.at(-1)}`);
  for (const f of files) psql(readFileSync(join(site.dir, "supabase", f), "utf8"));
  siteDbCompose(env, "up", "-d", "rest", "gateway");
  await until("사이트 DB 입구", async () => (await fetch(`http://127.0.0.1:${SITE_DB_PORT}/rest/v1/`)).status < 500, { seconds: 60 });
  return files.length;
}

/** 컨테이너 안의 Java가 이 컴퓨터의 사이트를 부르는 주소. Docker Desktop은 이름을 주고, Linux는 기본 다리의 주소를 쓴다. */
function hostAddress() {
  if (process.platform !== "linux") return { listen: "127.0.0.1", fromContainer: "host.docker.internal" };
  const gateway = run("docker", ["network", "inspect", "bridge", "-f", "{{(index .IPAM.Config 0).Gateway}}"]).trim();
  return { listen: gateway, fromContainer: gateway };
}

function siteProcess(site, env, host, port, log) {
  const fd = openSync(log, "a");
  const child = spawn(process.execPath, [join(site.dir, "node_modules/next/dist/bin/next"), "start", "-H", host, "-p", String(port)],
    { cwd: site.dir, env: { ...process.env, ...env, NODE_ENV: "production", NEXT_TELEMETRY_DISABLED: "1" }, stdio: ["ignore", fd, fd] });
  const gone = new Promise((done) => child.once("exit", done));
  return {
    ready: () => until("사이트 응답", async () => (await fetch(`http://${host}:${port}/api/contact/sync`)).status > 0, { seconds: 60, every: 300 }),
    stop: async () => {
      child.kill();
      await gone;
    },
  };
}

function startRelayOps(work, envFile) {
  const env = { RELAYOPS_PC_PROJECT: PROJECT, RELAYOPS_PC_ENV_FILE: envFile };
  const script = join(ROOT, "deploy/pc/start.ps1");
  if (WINDOWS) {
    run("powershell", ["-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script, ...(opt.prebuilt ? ["-SkipBuild"] : [])], { env });
    return "Windows PowerShell";
  }
  if (!opt.prebuilt) {
    // start.ps1은 Windows의 gradlew.bat을 부르므로 다른 곳에서는 jar와 이미지를 먼저 만들고 -SkipBuild로 띄운다
    run("./gradlew", ["bootJar", "--no-daemon", "-q"], { cwd: join(ROOT, "apps/backend") });
    for (const app of ["backend", "ai", "web"]) {
      const args = app === "web" ? ["--build-arg", "RELAYOPS_BACKEND_URL=http://backend:8080"] : [];
      run("docker", ["build", "-q", "-t", `relayops-${app}:${IMAGE_TAG}`, ...args, join(ROOT, "apps", app)]);
    }
  }
  run("pwsh", ["-NoProfile", "-File", script, "-SkipBuild"], { env });
  return `pwsh(${process.platform})`;
}

// ─── 부르는 쪽 셋: RelayOps DB, 직원, 방문자 ───────────────────

const query = (container, user, db) => (sql) => {
  const out = run("docker", ["exec", "-i", container, "psql", "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-qAt"],
    { input: `SELECT coalesce(json_agg(t), '[]') FROM (${sql}) t;` }).trim();
  return JSON.parse(out);
};
const relayDb = query(`${PROJECT}-postgres-1`, "relayops", "relayops");
const siteDb = query(`${SITE_PROJECT}-db-1`, "postgres", "postgres");
const relayExec = (sql) => run("docker", ["exec", "-i", `${PROJECT}-postgres-1`, "psql", "-U", "relayops", "-d", "relayops", "-v", "ON_ERROR_STOP=1", "-q"], { input: sql });

/** 직원: 브라우저처럼 입구를 거쳐 로그인하고 세션 쿠키로 부른다. */
class Staff {
  cookies = new Map();
  async call(method, path, body) {
    const headers = { cookie: [...this.cookies].map(([k, v]) => `${k}=${v}`).join("; ") };
    if (method !== "GET") headers["X-CSRF-TOKEN"] = (await this.call("GET", "/auth/csrf")).body.token;
    headers.cookie = [...this.cookies].map(([k, v]) => `${k}=${v}`).join("; ");
    if (body) headers["Content-Type"] = "application/json";
    const r = await fetch(STAFF + path, { method, headers, body: body && JSON.stringify(body) });
    for (const line of r.headers.getSetCookie()) {
      const [pair] = line.split(";");
      this.cookies.set(pair.slice(0, pair.indexOf("=")), pair.slice(pair.indexOf("=") + 1));
    }
    const text = await r.text();
    let parsed = null;
    try {
      parsed = JSON.parse(text);
    } catch { /* 본문이 JSON이 아니면 번호만 본다 */ }
    return { status: r.status, body: parsed };
  }
  async ok(method, path, body) {
    const r = await this.call(method, path, body);
    if (r.status < 200 || r.status > 299) throw new Error(`직원 ${method} ${path} → ${r.status} ${r.body?.code ?? ""}`);
    return r.body;
  }
}

let visitorNumber = 0;
/** 방문자. 같은 주소는 30초에 한 번만 쓸 수 있어 쓸 때마다 다른 문서용 주소(203.0.113.x)로 부른다. */
async function visitor(siteUrl, action, body) {
  const r = await fetch(`${siteUrl}/api/contact/${action}`, {
    method: "POST", headers: { "Content-Type": "application/json", "x-real-ip": `203.0.113.${(visitorNumber++ % 250) + 1}` }, body: JSON.stringify(body),
  });
  return { status: r.status, body: await r.json() };
}

// ─── 한 바퀴 ──────────────────────────────────────────────────

async function main() {
  await preflight();
  const outside = volumesOutside();
  const work = mkdtempSync(join(tmpdir(), WORK_PREFIX));
  const siteLog = join(work, "site.log");
  const processes = [];
  let site;
  let finished = false;
  const cleanUp = async () => {
    for (const p of processes) await p.stop().catch(() => {});
    if (opt.keep) {
      say(`--keep: 묶음과 작업 폴더를 남김(${work}). 내리기: node tools/ddaiga/e2e/run.mjs --down`);
      return;
    }
    down();
    if (!opt.prebuilt) run("docker", ["image", "rm", "-f", ...APPS.map((a) => `relayops-${a}:${IMAGE_TAG}`)], { check: false });
    rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 });
    const left = volumesOutside();
    same(outside.filter((v) => !left.includes(v)), [], "이 시험 밖에서 사라진 볼륨");
    say("이 시험이 띄운 묶음·볼륨·작업 폴더를 모두 지움. 다른 볼륨은 그대로");
  };
  process.once("SIGINT", () => void cleanUp().finally(() => process.exit(130)));

  try {
    site = getSite(work);
    say(`사이트 커밋 ${site.commit}, RelayOps 커밋 ${run("git", ["rev-parse", "--short", "HEAD"]).trim()}`);

    const syncSecret = hex(24);
    const jwtSecret = hex(32);
    const siteDbEnv = { SITE_DB_PASSWORD: hex(16), SITE_JWT_SECRET: jwtSecret, SITE_DB_PORT: String(SITE_DB_PORT) };
    const sqlFiles = await startSiteDb(site, siteDbEnv);
    say(`사이트 DB 준비(SQL ${sqlFiles}개)`);

    const siteEnv = {
      NEXT_PUBLIC_SUPABASE_URL: `http://127.0.0.1:${SITE_DB_PORT}`, NEXT_PUBLIC_SUPABASE_ANON_KEY: jwt("anon", jwtSecret),
      SUPABASE_SERVICE_ROLE_KEY: jwt("service_role", jwtSecret), CONTACT_SYNC_SECRET: syncSecret,
    };
    say("사이트를 빌드함");
    if (!existsSync(join(site.dir, "node_modules/next"))) run("npm", ["ci", "--no-audit", "--no-fund"], { cwd: site.dir });
    run("npm", ["run", "build"], { cwd: site.dir, env: { ...siteEnv, NEXT_TELEMETRY_DISABLED: "1" } });
    const host = hostAddress();
    const siteUrl = `http://${host.listen}:${SITE_PORT}`;
    const openSiteAt = async (port, env) => {
      const p = siteProcess(site, env, host.listen, port, siteLog);
      processes.push(p);
      await p.ready();
      return p;
    };
    let siteNow = await openSiteAt(SITE_PORT, siteEnv);

    const envFile = join(work, "relayops.env");
    writeFileSync(envFile, [`RELAYOPS_IMAGE_TAG=${IMAGE_TAG}`, `DDAIGA_SYNC_URL=http://${host.fromContainer}:${SITE_PORT}`, `DDAIGA_SYNC_SECRET=${syncSecret}`,
      "DDAIGA_SYNC_INTERVAL=PT5S", ...(opt.prebuilt ? [`VISITOR_ORGANIZATION_ID=${opt.prebuilt}`] : []), ""].join("\n"), { mode: 0o600 });
    say("RelayOps를 deploy/pc/start.ps1로 띄움(처음은 이미지 빌드로 몇 분 걸림)");
    const shell = startRelayOps(work, envFile);
    const seedPassword = readFileSync(envFile, "utf8").match(/^RELAYOPS_F0_SEED_PASSWORD=(.*)$/m)[1].trim();

    await circle({ siteUrl, siteEnv, syncSecret, seedPassword, shell, openSiteAt, stopSite: () => siteNow.stop(), startSite: async () => { siteNow = await openSiteAt(SITE_PORT, siteEnv); } });
    finished = true;
  } finally {
    if (!finished) {
      const log = run("docker", ["logs", "--tail", "30", `${PROJECT}-backend-1`], { check: false, quiet: true });
      if (log) console.error(log);
    }
    await cleanUp();
  }

  const failed = rows.filter((r) => !r.ok);
  console.log(`\n사이트 ${site.commit} · RelayOps ${run("git", ["rev-parse", "--short", "HEAD"]).trim()} · ${rows.length - failed.length}/${rows.length} 통과\n`);
  console.log("| 걸음 | 결과 | 본 것 |\n|---|---|---|");
  for (const r of rows) console.log(`| ${r.name} | ${r.ok ? r.label : r.skipped ? "안 돌림" : "실패"} | ${r.note.replaceAll("|", "/")} |`);
  process.exitCode = failed.length ? 1 : 0;
}

async function circle({ siteUrl, siteEnv, syncSecret, seedPassword, shell, openSiteAt, stopSite, startSite }) {
  // 지어낸 문장. 전화번호와 이메일은 예시용 값이다
  const PASSWORD = "e2e-pass-1234";
  const text = {
    subject: "가짜 러닝화 굽 높이 문의", body: "지어낸 문의예요. 굽 높이가 궁금해요. 연락은 010-0000-0000 이나 runner@example.com 으로 주세요.",
    more: "지어낸 이어 쓴 글이에요. 발볼도 알려 주세요.", first: "지어낸 첫 답이에요. 굽은 30밀리예요.", firstEdited: "지어낸 첫 답을 고쳤어요. 굽은 32밀리예요.",
    second: "지어낸 둘째 답이에요. 곧 지울 답이에요.", third: "지어낸 셋째 답이에요. 발볼은 보통이에요.", firstAgain: "지어낸 첫 답을 다시 고쳤어요. 굽은 33밀리예요.",
    memo: "지어낸 내부 메모예요. 방문자에게 보이면 안 돼요.", offline: "지어낸 답이에요. 사이트가 꺼져 있을 때 썼어요.",
  };
  const auth = { Authorization: `Bearer ${syncSecret}` };
  const pull = (q = "", headers = auth) => fetch(`${siteUrl}/api/contact/sync${q}`, { headers });
  const staff = new Staff();
  const org = relayDb("SELECT organization_id AS id FROM human_only_tenants WHERE tenant_key = 'ddaiga-americano'")[0].id;
  const conversationOf = (ref) => relayDb(`SELECT max(conversation_id) AS id FROM ddaiga_conversations WHERE inquiry_ref = '${ref}'`)[0].id;
  const inquiryId = (code) => siteDb(`SELECT id, status FROM contact_inquiries WHERE code = '${code}'`)[0];
  const messageId = (conversation, body) => relayDb(`SELECT id FROM messages WHERE conversation_id = ${conversation} AND body = '${body}'`)[0].id;
  const thread = async (code) => {
    const r = await visitor(siteUrl, "view", { code, password: PASSWORD });
    same(r.status, 200, "문의 보기");
    return r.body.inquiry;
  };
  const answers = async (code) => (await thread(code)).thread.filter((t) => t.from === "operator");
  const write = async (subject, body) => {
    const r = await visitor(siteUrl, "write", { subject, body, password: PASSWORD });
    same(r.status, 200, "문의 쓰기");
    return { code: r.body.code, ref: inquiryId(r.body.code).id };
  };
  const syncCodes = () => relayDb("SELECT direction, result_code, count(*)::int AS n FROM ddaiga_sync_log GROUP BY 1, 2 ORDER BY 1, 2");
  const mark = () => relayDb("SELECT coalesce(max(id), 0) AS id FROM ddaiga_sync_log")[0].id;
  const since = (id, where) => relayDb(`SELECT count(*)::int AS n FROM ddaiga_sync_log WHERE id > ${id} AND ${where}`)[0].n;

  await step("띄우기: start.ps1, 사이트 연결 켜짐", async () => {
    relayExec(`INSERT INTO organization_members(organization_id, user_id, role) SELECT h.organization_id, u.id, 'MANAGER' FROM human_only_tenants h
      JOIN users u ON u.email_normalized = '${STAFF_EMAIL}' WHERE h.tenant_key = 'ddaiga-americano' ON CONFLICT DO NOTHING;`); // 배포 문서 17-7의 5번
    await until("가져오기 200", () => since(0, "direction = 'INBOUND' AND result_code IN ('OK', 'OK_EMPTY')") > 0, { seconds: 120 });
    const python = run("docker", ["exec", `${PROJECT}-ai-1`, "python", "-c", "import socket\ntry:\n socket.create_connection(('1.1.1.1', 443), 3); print('open')\nexcept OSError: print('closed')"]).trim();
    same(python, "closed", "Python의 바깥 연결");
    return `${shell}. Java만 바깥에 닿고 Python은 막힘`;
  }, { base: true });

  await step("직원 로그인과 회사 고르기", async () => {
    await staff.ok("POST", "/auth/login", { email: STAFF_EMAIL, password: seedPassword });
    const me = await staff.ok("POST", "/auth/organization", { organizationId: String(org) });
    same(me.organization.name, "뛰다가 아메리카노", "고른 회사");
  }, { base: true });

  await step("약속: 인증과 응답 머리글", async () => {
    same((await pull("", {})).status, 401, "비밀값 없음");
    same((await pull("", { Authorization: "Bearer wrong" })).status, 401, "비밀값 틀림");
    const { CONTACT_SYNC_SECRET: _, ...noSecret } = siteEnv;
    const other = await openSiteAt(NO_SECRET_PORT, { ...noSecret, CONTACT_SYNC_SECRET: "" });
    const r = await fetch(siteUrl.replace(String(SITE_PORT), String(NO_SECRET_PORT)) + "/api/contact/sync", { headers: auth });
    await other.stop();
    same(r.status, 503, "사이트에 비밀값이 없을 때");
    for (const response of [r, await pull(), await pull("", {})]) same(response.headers.get("cache-control"), "no-store", "Cache-Control");
    return "401, 401, 503, no-store";
  });

  await step("약속: 요청·응답 표(contract-cases.json)", async () => {
    const cases = JSON.parse(readFileSync(join(ROOT, "apps/backend/src/test/resources/ddaiga/contract-cases.json"), "utf8"));
    const inquiry = await write("지어낸 약속 확인용 문의", "지어낸 글이에요.");
    const other = await write("지어낸 둘째 약속 확인용 문의", "지어낸 글이에요.");
    const values = { $INQUIRY: inquiry.ref, $OTHER: other.ref, $LONG: "가".repeat(4000), $TOO_LONG: "가".repeat(4001),
      $REF200: hex(100), $REF201: `${hex(100)}r` };
    const wrong = [];
    const before = [];
    for (const c of cases.pulls) {
      const r = await pull(`?${c.query}`);
      if (r.status !== c.expect) wrong.push(`${c.name}: 기대 ${c.expect}, 실제 ${r.status}`);
    }
    for (const c of cases.posts) {
      const body = Object.fromEntries(Object.entries(c.body).map(([k, v]) => [k, typeof v === "string" && v.startsWith("$") ? (values[v] ??= randomUUID()) : v]));
      const r = await fetch(`${siteUrl}/api/contact/sync/${c.path}`, { method: "POST", headers: { ...auth, "Content-Type": "application/json" }, body: JSON.stringify(body) });
      const status = c.siteStatus && inquiryId(inquiry.code).status;
      const bad = r.status !== c.expect ? `${c.name}: 기대 ${c.expect}, 실제 ${r.status}` : status && status !== c.siteStatus ? `${c.name}: 문의 상태 기대 ${c.siteStatus}, 실제 ${status}` : null;
      if (bad) (c.since ? before : wrong).push(bad);
    }
    if (before.length) wrong.push(...before.map((b) => `[사이트 고침 전] ${b}`));
    must(wrong.length === 0, wrong.join(" / "));
    return `${cases.pulls.length + cases.posts.length}가지 모두 약속대로`;
  });

  let main;
  let conversation;
  await step("사이트에 문의 쓰기", async () => {
    main = await write(text.subject, text.body);
    const view = await thread(main.code);
    same([view.status, view.body, view.thread.length], ["received", text.body, 0], "방문자가 보는 문의");
    return "문의 번호를 받고 원문 그대로 보임, 상태 received";
  }, { base: true });

  await step("RelayOps가 가져감: 사람 전용, 연락처 가린 사본", async () => {
    await until("상담이 생김", () => conversationOf(main.ref));
    conversation = conversationOf(main.ref);
    const [c] = relayDb(`SELECT automation_mode, auto_reply_blocked, status, subject FROM conversations WHERE id = ${conversation}`);
    same(c, { automation_mode: "HUMAN_ONLY", auto_reply_blocked: true, status: "IN_PROGRESS", subject: text.subject }, "상담");
    const [m] = relayDb(`SELECT body FROM messages WHERE conversation_id = ${conversation}`);
    same(m.body, siteDb(`SELECT body_masked FROM contact_inquiries WHERE id = '${main.ref}'`)[0].body_masked, "받은 글");
    must(!m.body.includes("010-0000-0000") && !m.body.includes("runner@example.com"), "연락처가 가려지지 않은 채 넘어옴");
    const seen = await staff.ok("GET", `/crm/conversations/${conversation}`);
    same(seen.messages.length, 1, "직원 상담 화면의 글 수");
    return "HUMAN_ONLY, 직원 주소로 보임";
  }, { base: true });

  let first;
  await step("상담사 공개 답이 사이트의 문의 보기에 보임(내부 메모는 안 보임)", async () => {
    await staff.ok("POST", `/crm/conversations/${conversation}/messages`, { body: text.memo, internal: true });
    await staff.ok("POST", `/crm/conversations/${conversation}/messages`, { body: text.first, internal: false });
    await staff.ok("POST", `/crm/conversations/${conversation}/messages`, { body: text.second, internal: false });
    first = messageId(conversation, text.first);
    const seen = await until("답 두 개가 보임", async () => { const a = await answers(main.code); return a.length === 2 && a; });
    same(seen.map((a) => [a.body, a.edited]), [[text.first, false], [text.second, false]], "보이는 답");
    same((await thread(main.code)).status, "answered", "상태");
    must(!JSON.stringify(await thread(main.code)).includes(text.memo), "내부 메모가 보임");
  });

  let way;
  const change = async (method, id, body, sql) => {
    const r = await staff.call(method, `/messages/${id}`, body);
    if (r.status >= 200 && r.status < 300) return "직원 주소로 함";
    relayExec(sql);
    return { instead: `직원 주소 ${method} /messages/{id} 는 ${r.status}로 닫혀 있음. 서버 코드와 같은 변경을 DB에 해서 사이트까지 가는 길만 봄` };
  };
  await step("답 고치기", async () => {
    way = await change("PATCH", first, { body: text.firstEdited }, `UPDATE messages SET body = '${text.firstEdited}', edited_at = CURRENT_TIMESTAMP WHERE id = ${first} AND deleted_at IS NULL;`);
    const a = await until("고친 답이 보임", async () => (await answers(main.code)).find((x) => x.body === text.firstEdited));
    same(a.edited, true, "고침 표시");
    same(siteDb(`SELECT count(*)::int AS n FROM contact_replies WHERE inquiry_id = '${main.ref}'`)[0].n, 2, "사이트의 답 줄 수");
    return way;
  });

  await step("답 지우기", async () => {
    const second = messageId(conversation, text.second);
    way = await change("DELETE", second, undefined, `UPDATE messages SET deleted_at = CURRENT_TIMESTAMP WHERE id = ${second} AND deleted_at IS NULL;`);
    await until("지운 답이 안 보임", async () => (await answers(main.code)).length === 1);
    return way;
  });

  await step("방문자가 이어 쓰기: 사이트 상태는 그대로, 상담은 진행 중으로 돌아옴", async () => {
    await staff.ok("POST", `/crm/conversations/${conversation}/status`, { status: "RESOLVED", reason: "답변 완료" });
    const r = await visitor(siteUrl, "more", { code: main.code, password: PASSWORD, body: text.more });
    same(r.status, 200, "이어 쓰기");
    await until("이어 쓴 글이 상담에 들어옴", () => relayDb(`SELECT 1 AS x FROM messages WHERE conversation_id = ${conversation} AND body = '${text.more}'`).length === 1);
    same(relayDb(`SELECT status FROM conversations WHERE id = ${conversation}`)[0].status, "IN_PROGRESS", "상담 상태");
    same((await thread(main.code)).status, "answered", "사이트 상태");
    return "RESOLVED → IN_PROGRESS, 사이트는 answered";
  });

  await step("끝내기: 앞의 답을 나중에 고친 상담도 사이트의 이어 쓰기가 닫힘", async () => {
    await staff.ok("POST", `/crm/conversations/${conversation}/messages`, { body: text.third, internal: false });
    await until("셋째 답이 보임", async () => (await answers(main.code)).some((a) => a.body === text.third));
    await change("PATCH", first, { body: text.firstAgain }, `UPDATE messages SET body = '${text.firstAgain}', edited_at = CURRENT_TIMESTAMP WHERE id = ${first};`);
    await until("다시 고친 답이 보임", async () => (await answers(main.code)).some((a) => a.body === text.firstAgain));
    await staff.ok("POST", `/crm/conversations/${conversation}/status`, { status: "RESOLVED", reason: "답변 완료" });
    await staff.ok("POST", `/crm/conversations/${conversation}/status`, { status: "CLOSED", reason: "종료", resolutionOutcome: "CONFIRMED_RESOLVED" });
    await until("사이트 상태 closed", async () => (await thread(main.code)).status === "closed");
    const r = await visitor(siteUrl, "more", { code: main.code, password: PASSWORD, body: "지어낸 글이에요. 받으면 안 돼요." });
    same(r.status, 409, "끝난 문의에 이어 쓰기");
    return "closed, 이어 쓰기 409";
  });

  let second;
  let secondConversation;
  await step("ai 제안과 상담사 확정이 사이트 DB에 들어감", async () => {
    second = await write("지어낸 주문 취소 문의", "지어낸 글이에요. 어제 한 주문을 취소하고 싶어요.");
    await until("상담이 생김", () => conversationOf(second.ref));
    secondConversation = conversationOf(second.ref);
    const labels = () => siteDb(`SELECT source, type, confidence, rejected, model_version FROM contact_labels WHERE inquiry_id = '${second.ref}' ORDER BY source`);
    const [ai] = await until("ai 제안", () => { const l = labels(); return l.length && l; });
    must(ai.source === "ai" && typeof ai.confidence === "number" && typeof ai.rejected === "boolean" && ai.model_version, `ai 제안의 모양: ${JSON.stringify(ai)}`);
    const { sourceRevision } = await staff.ok("GET", `/conversations/${secondConversation}/type-suggestion`);
    await staff.ok("POST", `/conversations/${secondConversation}/type-decisions`, { type: "A1", sourceRevision });
    const human = await until("상담사 확정", () => labels().find((l) => l.source === "human"));
    same(human, { source: "human", type: "A1", confidence: null, rejected: null, model_version: null }, "상담사 확정");
    return `로컬 분류기 제안 ${ai.type}(점수 ${ai.confidence.toFixed(2)}, 넘김 ${ai.rejected}), 확정 A1`;
  });

  await step("점수 없는 ai 제안", async () => {
    // 로컬 분류기는 늘 점수를 내므로 점수 목록이 빈 제안 한 줄을 넣어 실제 보내기 길로 내보낸다
    const id = randomUUID();
    relayExec(`INSERT INTO ml_predictions(organization_id, conversation_id, source_revision, input_cutoff, input_hash, request_id, model_version, suggested_type, scores, rejected, reason, status)
      SELECT organization_id, conversation_id, source_revision + 1000000, input_cutoff, input_hash, '${id}', model_version, 'UNKNOWN', '[]', TRUE, 'NO_SCORE', 'SHADOW'
      FROM ml_predictions WHERE conversation_id = ${secondConversation} ORDER BY id LIMIT 1;`);
    const row = () => relayDb(`SELECT l.label_ref, l.sent_at IS NOT NULL AS sent, l.last_http_status FROM ddaiga_outbound_labels l JOIN ml_predictions p ON l.source = 'ai' AND p.id = l.source_id WHERE p.request_id = '${id}'`)[0];
    const done = await until("보내기 결과", () => { const r = row(); return r?.last_http_status && r; });
    if (!done.sent) throw new Error(`[사이트 고침 전] 사이트가 ${done.last_http_status}로 거절`);
    same(siteDb(`SELECT confidence, rejected, reason FROM contact_labels WHERE label_ref = '${done.label_ref}'`)[0], { confidence: null, rejected: true, reason: "NO_SCORE" }, "사이트에 남은 줄");
    return "200, confidence 는 null 로 저장";
  });

  await step("같은 것을 다시 보내고 다시 받아도 한 줄", async () => {
    const siteState = () => siteDb(`SELECT (SELECT count(*) FROM contact_replies)::int AS replies, (SELECT count(*) FROM contact_labels)::int AS labels,
      (SELECT md5(string_agg(reply_ref || body || deleted || coalesce(edited_at::text, '') || history::text, ',' ORDER BY reply_ref)) FROM contact_replies) AS body,
      (SELECT string_agg(code || status, ',' ORDER BY code) FROM contact_inquiries) AS statuses`)[0];
    const relayState = () => relayDb(`SELECT (SELECT count(*) FROM messages WHERE organization_id = ${org})::int AS messages, (SELECT count(*) FROM ddaiga_conversations)::int AS conversations`)[0];
    const [siteBefore, relayBefore, from] = [siteState(), relayState(), mark()];
    const [{ n: total }] = relayDb("SELECT (SELECT count(*) FROM ddaiga_outbound_replies WHERE stopped_reason IS NULL)::int + (SELECT count(*) FROM ddaiga_outbound_labels WHERE stopped_reason IS NULL)::int AS n");
    relayExec("UPDATE ddaiga_outbound_replies SET sent_fingerprint = NULL; UPDATE ddaiga_outbound_labels SET sent_at = NULL; UPDATE ddaiga_sync_state SET inbound_cursor = NULL;");
    await until("모두 다시 보냄", () => since(from, "direction IN ('REPLY', 'LABEL') AND result_code = 'OK'") >= total);
    await until("처음부터 다시 받음", () => relayDb("SELECT inbound_cursor IS NOT NULL AS x FROM ddaiga_sync_state")[0].x);
    same(siteState(), siteBefore, "사이트 DB");
    same(relayState(), relayBefore, "RelayOps DB");
    return `답과 분류 ${total}건을 다시 보냄, 두 DB 그대로`;
  });

  await step("사이트를 내렸다 올려도 잃는 것이 없음", async () => {
    const before = await thread(second.code);
    const late = await write("지어낸 막판 문의", "지어낸 글이에요. 사이트가 꺼지기 바로 전에 썼어요.");
    await stopSite();
    const from = mark();
    await staff.ok("POST", `/crm/conversations/${secondConversation}/messages`, { body: text.offline, internal: false });
    await until("보내기가 실패해 다시 보내기로 남음", () => since(from, "direction = 'REPLY' AND result_code = 'RETRY_TRANSPORT'") > 0);
    await until("가져오기도 다시 하기로 남음", () => since(from, "direction = 'INBOUND' AND result_code = 'RETRY_TRANSPORT'") > 0);
    same(conversationOf(late.ref), null, "막판 문의는 아직 안 넘어옴");
    await startSite();
    await until("꺼져 있을 때 쓴 답이 보임", async () => (await answers(second.code)).some((a) => a.body === text.offline), { seconds: 120 });
    await until("막판 문의가 넘어옴", () => conversationOf(late.ref));
    const after = await thread(second.code);
    same([after.subject, after.body, after.createdAt], [before.subject, before.body, before.createdAt], "앞서 쓴 문의");
    return "답은 다시 보내기로, 막판 문의는 다음 가져오기로 넘어감";
  });

  await step("자동 메시지 0건, 멈춘 항목 0건, 기록에 글 내용 없음", async () => {
    const auto = relayDb(`SELECT sender_type, generated_by, count(*)::int AS n FROM messages WHERE organization_id = ${org} AND sender_type <> 'CUSTOMER'
      AND NOT (sender_type = 'AGENT' AND generated_by = 'HUMAN' AND sender_id IS NOT NULL) GROUP BY 1, 2`);
    same(auto, [], "사람이 쓰지 않은 글");
    same(relayDb(`SELECT (SELECT count(*) FROM ax_analysis_runs r JOIN conversations c ON c.id = r.conversation_id WHERE c.organization_id = ${org})::int AS runs,
      (SELECT count(*) FROM cs_ai_jobs j JOIN conversations c ON c.id = j.conversation_id WHERE c.organization_id = ${org})::int AS jobs`)[0], { runs: 0, jobs: 0 }, "AI 분석과 대기열");
    same(relayDb(`SELECT count(*)::int AS n FROM conversations WHERE organization_id = ${org} AND automation_mode <> 'HUMAN_ONLY'`)[0].n, 0, "사람 전용이 아닌 상담");
    same(relayDb("SELECT stopped_reason, count(*)::int AS n FROM (SELECT stopped_reason FROM ddaiga_outbound_replies UNION ALL SELECT stopped_reason FROM ddaiga_outbound_labels) s WHERE stopped_reason IS NOT NULL GROUP BY 1"), [], "멈춘 항목");
    const r = spawnSync("docker", ["logs", `${PROJECT}-backend-1`], { encoding: "utf8", maxBuffer: 256 * 1024 * 1024 });
    const logs = r.stdout + r.stderr;
    must(!logs.includes("지어낸"), "Java 기록에 글 내용이 있음");
    must(!logs.includes(syncSecret), "Java 기록에 비밀값이 있음");
    return syncCodes().map((c) => `${c.direction} ${c.result_code} ${c.n}`).join(", ");
  });
}

if (opt.down) {
  down();
  for (const f of readdirSync(tmpdir()).filter((f) => f.startsWith(WORK_PREFIX))) rmSync(join(tmpdir(), f), { recursive: true, force: true });
  say("이 시험의 묶음·볼륨·작업 폴더를 지움");
} else {
  main().catch((e) => {
    console.error(`멈춤: ${e.message}`);
    process.exitCode = 2;
  });
}
