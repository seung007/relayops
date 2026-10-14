// PC 시연 모드(Windows PowerShell·macOS·Linux 공통, bash 문법 없이 Node만 씀).
//   npm run demo:up    [-- --no-tunnel]   이미지 빌드 → 세계 v1 생성·수집(처음 한 번) → 기본 인증 입구 → 빠른 터널
//   npm run demo:down  [-- --reset]       컨테이너·터널 끄기(--reset이면 데이터 볼륨과 시연 상태도 지움)
// 필요: Docker Desktop(Compose v2.24 이상), Node 22. 선택: cloudflared(외부 접속).
// 기본 인증 비밀번호는 환경 변수 DEMO_PASSWORD로만 받고 파일·로그에 남기지 않는다.
import { spawn, spawnSync } from "node:child_process";
import { randomBytes } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";

const ROOT = resolve(import.meta.dirname, "..");
const STATE_DIR = join(ROOT, "data", "demo");
const SECRETS = join(STATE_DIR, "secrets.json");
const STATE = join(STATE_DIR, "state.json");
const TUNNELS = join(STATE_DIR, "tunnels.json");
const SEED = 20261006;
const WORLD = join(ROOT, "data", "world", String(SEED));
const PROJECT = "relayops-demo";
const COMPOSE = ["compose", "-p", PROJECT, "-f", join(ROOT, "deploy", "compose.prod.yaml"), "-f", join(ROOT, "deploy", "compose.demo.yaml")];
const CONSOLE_PORT = Number(process.env.DEMO_CONSOLE_PORT ?? 8088);
const CUSTOMER_PORT = Number(process.env.DEMO_CUSTOMER_PORT ?? 8089);
const USER = "demo";
const WIN = process.platform === "win32";
const args = process.argv.slice(2);
const command = args[0];

function log(message) { console.log(`[demo] ${message}`); }
function fail(message) { console.error(`[demo] ${message}`); process.exit(1); }

/** 출력은 화면에 그대로 보이고, 실패하면 멈춘다. env는 비밀값을 넘길 때만 쓴다(명령 줄에 넣지 않음). */
function run(cmd, cmdArgs, { env = {}, capture = false, allowFail = false, input } = {}) {
  const result = spawnSync(cmd, cmdArgs, {
    cwd: ROOT, env: { ...process.env, ...env }, encoding: "utf-8", input,
    stdio: capture ? ["pipe", "pipe", "pipe"] : ["pipe", "inherit", "inherit"], shell: false,
  });
  if (result.error) {
    if (allowFail) return { status: 1, stdout: "", stderr: String(result.error) };
    fail(`${cmd} 실행 실패: ${result.error.message}`);
  }
  if (result.status !== 0 && !allowFail) fail(`${cmd} ${cmdArgs.slice(0, 6).join(" ")} … 실패(종료 코드 ${result.status})${capture ? `\n${result.stderr}` : ""}`);
  return result;
}

function readJson(path, fallback) {
  try { return JSON.parse(readFileSync(path, "utf-8")); } catch { return fallback; }
}

function composeEnv(secrets, extra = {}) {
  return {
    RELAYOPS_DB_PASSWORD: secrets.dbPassword,
    RELAYOPS_IDENTITY_HASH_KEY: secrets.identityKey,
    BASIC_AUTH_USER: USER,
    BASIC_AUTH_HASH: secrets.basicAuthHash ?? "unused",
    DEMO_CONSOLE_PORT: String(CONSOLE_PORT),
    DEMO_CUSTOMER_PORT: String(CUSTOMER_PORT),
    DEMO_CUSTOMER_IDS: readJson(STATE, {}).demoCustomerIds ?? "1",
    ...extra,
  };
}

function psql(secrets, sql) {
  const result = run("docker", [...COMPOSE, "exec", "-T", "postgres", "psql", "-U", "relayops", "-d", "relayops", "-tA", "-c", sql],
    { env: composeEnv(secrets), capture: true });
  return result.stdout.trim();
}

async function http(method, path, body, password, attempt = 1) {
  const auth = Buffer.from(`${USER}:${password}`).toString("base64");
  try {
    const response = await fetch(`http://127.0.0.1:${CONSOLE_PORT}/backend${path}`, {
      method, body: body === undefined ? undefined : JSON.stringify(body),
      headers: { Authorization: `Basic ${auth}`, "Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": "1" },
    });
    const text = await response.text();
    if (!response.ok) throw new Error(`${method} ${path} → ${response.status} ${text.slice(0, 200)}`);
    return text ? JSON.parse(text) : {};
  } catch (error) {
    if (attempt < 3 && String(error).includes("fetch failed")) {
      await new Promise(r => setTimeout(r, 3000));
      return http(method, path, body, password, attempt + 1);
    }
    throw error;
  }
}

async function waitHttp(url, password, seconds) {
  const auth = Buffer.from(`${USER}:${password}`).toString("base64");
  for (let i = 0; i < seconds; i += 2) {
    try { if ((await fetch(url, { headers: { Authorization: `Basic ${auth}` } })).ok) return; } catch { /* 기동 중 */ }
    await new Promise(r => setTimeout(r, 2000));
  }
  fail(`${url} 응답 없음(${seconds}초). docker ${COMPOSE.slice(1, 3).join(" ")} … logs 로 확인`);
}

function ensureSecrets(password) {
  mkdirSync(STATE_DIR, { recursive: true });
  const secrets = readJson(SECRETS, null) ?? {
    // DB 비밀번호·식별 해시 키는 이 PC에서 처음 만들 때 한 번 정한다(바꾸면 이전 데이터·해시와 맞지 않음). 저장소에는 올리지 않는다(data/는 무시 목록)
    dbPassword: randomBytes(18).toString("base64url"),
    identityKey: randomBytes(32).toString("base64url"),
  };
  writeFileSync(SECRETS, JSON.stringify({ dbPassword: secrets.dbPassword, identityKey: secrets.identityKey }, null, 2));
  // 기본 인증 해시는 실행할 때마다 DEMO_PASSWORD로 만들고 저장하지 않는다. 비밀번호는 명령 줄이 아니라 환경 변수로 넘긴다
  const hash = run("docker", ["run", "--rm", "-e", "DEMO_PASSWORD", "caddy:2-alpine", "sh", "-c", 'caddy hash-password --plaintext "$DEMO_PASSWORD"'],
    { env: { DEMO_PASSWORD: password }, capture: true }).stdout.trim();
  if (!hash.startsWith("$2")) fail("기본 인증 해시를 만들지 못했습니다(caddy 이미지 받기 실패일 수 있음).");
  return { ...secrets, basicAuthHash: hash };
}

function generateWorld() {
  if (existsSync(join(WORLD, "manifest.json"))) { log(`세계 v1(시드 ${SEED}) 파일 있음 → 다시 만들지 않음`); return; }
  log(`세계 v1(시드 ${SEED}) 생성: AI 이미지의 Python으로 scripts/synthetic/world.py 실행`);
  run("docker", [...COMPOSE, "build", "ai"], { env: composeEnv({ dbPassword: "x", identityKey: "x" }) });
  mkdirSync(join(ROOT, "data", "world"), { recursive: true });
  run("docker", ["run", "--rm", "--user", "root",
    "-v", `${join(ROOT, "scripts", "synthetic")}:/gen:ro`, "-v", `${join(ROOT, "data", "world")}:/out`,
    "relayops-demo-ai:local", "python", "/gen/world.py", "--seed", String(SEED), "--out", `/out/${SEED}`]);
}

async function seed(secrets, password) {
  if (psql(secrets, "SELECT synthetic_world FROM organization_settings WHERE organization_id=1") === "t") {
    log("시연 데이터가 이미 들어 있음 → 수집 건너뜀(처음부터 하려면 demo:down -- --reset)");
    return;
  }
  log("세계 v1 수집(CRM → COMMERCE → INTERACTION)");
  for (const file of ["1-crm.json", "2-commerce.json", "3-interaction.json"]) {
    const body = JSON.parse(readFileSync(join(WORLD, "batches", file), "utf-8"));
    const result = await http("POST", "/console/cdp/ingestions", body, password);
    log(`  ${file}: ${JSON.stringify(result.created ?? {})}`);
  }
  log("고객 의견 분석(world-gold, 한 번에 10건씩)");
  let done = 0;
  for (;;) {
    const r = await http("POST", "/console/voc/extractions", { limit: 10 }, password);
    const n = (r.succeeded ?? 0) + (r.partial ?? 0) + (r.failed ?? 0);
    if (n === 0) break;
    done += n;
    if (done % 100 < 10) log(`  ${done}건 분석`);
  }
  log(`  분석 끝: ${done}건`);
  psql(secrets, "UPDATE organization_settings SET synthetic_world = TRUE, feedback_target_recipients = "
    + "'{\"PRODUCT\":{\"department\":\"상품팀(합성)\",\"owner\":\"상품 담당\"},\"LOGISTICS\":{\"department\":\"물류팀(합성)\",\"owner\":\"물류 담당\"},"
    + "\"SERVICE_PROCESS\":{\"department\":\"CS 운영(합성)\",\"owner\":\"운영 담당\"},\"SUPPORT_POLICY\":{\"department\":\"정책팀(합성)\",\"owner\":\"정책 담당\"},"
    + "\"AI_EVALUATION\":{\"department\":\"AI 평가(합성)\",\"owner\":\"평가 담당\"}}'::jsonb WHERE organization_id = 1");
  // 시연 고객: MVP 1 시연 고객(1, 세계 v1의 demo-customer-1과 연결)과 미니 블렌더(I1) 후기를 남긴 기준 고객 2명
  const i1 = psql(secrets, "SELECT DISTINCT s.customer_id FROM voc_sources s JOIN products p ON p.id=s.product_id "
    + "WHERE p.name LIKE '%미니 블렌더%' AND s.customer_id IS NOT NULL ORDER BY 1 LIMIT 2").split(/\s+/).filter(Boolean);
  const ids = ["1", ...i1].join(",");
  writeFileSync(STATE, JSON.stringify({ demoCustomerIds: ids, seededAt: new Date().toISOString(), seed: SEED }, null, 2));
  log(`시연 고객 번호: ${ids} → 고객 화면 앱에 반영`);
  run("docker", [...COMPOSE, "up", "-d", "--no-deps", "customer"], { env: composeEnv(secrets) });
}

function startTunnels() {
  const probe = run("cloudflared", ["--version"], { capture: true, allowFail: true });
  if (probe.status !== 0) {
    log("cloudflared가 없어 외부 주소를 만들지 않았습니다. 설치: winget install Cloudflare.cloudflared");
    log(`설치 뒤 직접 열기: cloudflared tunnel --url http://127.0.0.1:${CONSOLE_PORT}  (콘솔)`);
    log(`                   cloudflared tunnel --url http://127.0.0.1:${CUSTOMER_PORT}  (고객 화면)`);
    return Promise.resolve([]);
  }
  const open = (name, port) => new Promise(done => {
    const child = spawn("cloudflared", ["tunnel", "--no-autoupdate", "--url", `http://127.0.0.1:${port}`],
      { cwd: ROOT, detached: true, windowsHide: true, stdio: ["ignore", "pipe", "pipe"] });
    let found = false;
    const timer = setTimeout(() => { if (!found) { found = true; done({ name, pid: child.pid, url: null }); } }, 60_000);
    const scan = chunk => {
      const match = String(chunk).match(/https:\/\/[a-z0-9-]+\.trycloudflare\.com/);
      if (match && !found) { found = true; clearTimeout(timer); done({ name, pid: child.pid, url: match[0] }); }
    };
    child.stdout.on("data", scan);
    child.stderr.on("data", scan);
    child.unref();
  });
  return Promise.all([open("console", CONSOLE_PORT), open("customer", CUSTOMER_PORT)]).then(list => {
    writeFileSync(TUNNELS, JSON.stringify(list.map(({ name, pid, url }) => ({ name, pid, url })), null, 2));
    return list;
  });
}

function stopTunnels() {
  for (const t of readJson(TUNNELS, [])) {
    if (!t.pid) continue;
    if (WIN) run("taskkill", ["/PID", String(t.pid), "/T", "/F"], { capture: true, allowFail: true });
    else { try { process.kill(t.pid); } catch { /* 이미 꺼짐 */ } }
    log(`터널 종료: ${t.name}`);
  }
  rmSync(TUNNELS, { force: true });
}

async function up() {
  const password = process.env.DEMO_PASSWORD;
  if (!password) {
    fail("DEMO_PASSWORD가 없어 시작하지 않습니다. 검토자에게 알려 줄 기본 인증 비밀번호를 정해 넣고 다시 실행하세요.\n"
      + "  PowerShell: $env:DEMO_PASSWORD = \"비밀번호\"; npm run demo:up\n  macOS·Linux: DEMO_PASSWORD=비밀번호 npm run demo:up");
  }
  if (run("docker", ["compose", "version"], { capture: true, allowFail: true }).status !== 0) {
    fail("docker compose를 찾지 못했습니다. Docker Desktop을 켜고 다시 실행하세요.");
  }
  const secrets = ensureSecrets(password);
  generateWorld();
  log("이미지 빌드·기동(처음에는 몇 분 걸림)");
  run("docker", [...COMPOSE, "up", "-d", "--build", "--wait", "--wait-timeout", "900"], { env: composeEnv(secrets) });
  await waitHttp(`http://127.0.0.1:${CONSOLE_PORT}/`, password, 300);
  await seed(secrets, password);
  await waitHttp(`http://127.0.0.1:${CUSTOMER_PORT}/`, password, 300);
  const tunnels = args.includes("--no-tunnel") ? [] : await startTunnels();
  const url = name => tunnels.find(t => t.name === name)?.url;
  const ids = readJson(STATE, {}).demoCustomerIds ?? "1";
  console.log(`
==================== RelayOps 시연 준비 완료 ====================
콘솔(작업자 화면)   이 PC: http://127.0.0.1:${CONSOLE_PORT}${url("console") ? `\n                    외부:  ${url("console")}` : ""}
고객 화면           이 PC: http://127.0.0.1:${CUSTOMER_PORT}${url("customer") ? `\n                    외부:  ${url("customer")}` : ""}
기본 인증           사용자 ${USER} · 비밀번호는 DEMO_PASSWORD로 정한 값(여기에는 출력하지 않음)

역할 고르기: 콘솔 각 화면 위 "작업자" 목록에서 고른다
  팀장(1) · 상담사(2) · CS/CX 관리자(3) · 기획자(4)
시연 고객 번호(고객 화면 앱에서 고름): ${ids}
시연 순서: docs/DEPLOYMENT.md "PC 시연 모드 → 검토자가 볼 순서"
끝낼 때: npm run demo:down   (처음부터 다시: npm run demo:down -- --reset)
================================================================`);
}

function down() {
  stopTunnels();
  const secrets = readJson(SECRETS, { dbPassword: "x", identityKey: "x" });
  const reset = args.includes("--reset");
  run("docker", [...COMPOSE, "down", ...(reset ? ["-v"] : [])], { env: composeEnv(secrets) });
  if (reset) {
    rmSync(STATE_DIR, { recursive: true, force: true });
    log("데이터 볼륨과 시연 상태를 지웠습니다(세계 v1 파일 data/world는 남김).");
  } else {
    log("컨테이너를 껐습니다. 데이터는 남아 있어 다음 demo:up 때 그대로 이어집니다.");
  }
}

if (command === "up") await up();
else if (command === "down") down();
else fail("사용: node scripts/demo.mjs up [--no-tunnel] | down [--reset]");
