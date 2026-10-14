// 세계 v1 데모 초기화(설계 v6 D54): 별도 compose 프로젝트의 DB를 지우고 다시 만든 뒤
// 생성기(scripts/synthetic/world.py) 결과를 CRM → COMMERCE → INTERACTION 순서로 수집 API에 넣는다.
// 사용: npm run world:reset [-- --seed 20261006] [-- --keep-running]
// 필요: Docker, Java 17, uv(apps/ai), 백엔드 jar(없으면 gradlew bootJar로 만든다).
import { spawn, spawnSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";

const ROOT = resolve(import.meta.dirname, "..");
const args = process.argv.slice(2);
const seed = args.includes("--seed") ? Number(args[args.indexOf("--seed") + 1]) : 20261006;
if (!Number.isInteger(seed)) throw new Error("--seed 는 정수");
const keepRunning = args.includes("--keep-running");
const PORT = Number(process.env.WORLD_BACKEND_PORT ?? 8090);
const DB_PORT = 54330;
const COMPOSE = ["compose", "-f", join(ROOT, "scripts/synthetic/compose.world.yaml")];
const JAR = join(ROOT, "apps/backend/build/libs/relayops-backend-0.1.0-SNAPSHOT.jar");
const OUT = join(ROOT, "data/world", String(seed));
const ORG = "1";
const ACTOR = "1"; // 시드의 팀장(운영 관리자 권한)

function run(cmd, cmdArgs, opts = {}) {
  const result = spawnSync(cmd, cmdArgs, { stdio: "inherit", cwd: ROOT, ...opts });
  if (result.status !== 0) throw new Error(`${cmd} ${cmdArgs.join(" ")} 실패(종료 코드 ${result.status})`);
}

async function waitFor(url, seconds) {
  for (let i = 0; i < seconds; i++) {
    try { if ((await fetch(url)).ok) return; } catch { /* 기동 중 */ }
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(`${url} 응답 없음(${seconds}초)`);
}

async function ingest(file) {
  const body = readFileSync(join(OUT, "batches", file), "utf-8");
  const response = await fetch(`http://localhost:${PORT}/api/console/cdp/ingestions`, {
    method: "POST", body,
    headers: { "Content-Type": "application/json", "X-Organization-Id": ORG, "X-Actor-Id": ACTOR },
  });
  const json = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(`${file} 수집 실패 ${response.status} ${JSON.stringify(json).slice(0, 300)}`);
  console.log(`  ${file}: ${JSON.stringify(json.created ?? json)}`);
}

console.log(`1/5 세계 DB 초기화(compose 프로젝트 relayops-world, 포트 ${DB_PORT})`);
run("docker", [...COMPOSE, "down", "-v"]);
run("docker", [...COMPOSE, "up", "-d", "--wait"]);

console.log(`2/5 생성기 실행(시드 ${seed}) → ${OUT}`);
run("uv", ["run", "--project", "apps/ai", "python", "scripts/synthetic/world.py", "--seed", String(seed), "--out", OUT]);

console.log(`3/5 백엔드 기동(포트 ${PORT}, 세계 DB)`);
if (!existsSync(JAR)) run(process.platform === "win32" ? "gradlew.bat" : "./gradlew", ["bootJar", "--no-daemon", "-q"], { cwd: join(ROOT, "apps/backend"), shell: process.platform === "win32" });
const backend = spawn(process.env.JAVA ?? "java", ["-jar", JAR], {
  cwd: ROOT, stdio: ["ignore", "ignore", "inherit"],
  env: {
    ...process.env,
    RELAYOPS_DB_URL: `jdbc:postgresql://localhost:${DB_PORT}/relayops`,
    RELAYOPS_DB_PASSWORD: "relayops-world",
    RELAYOPS_BACKEND_PORT: String(PORT),
    RELAYOPS_AI_ENABLED: process.env.RELAYOPS_AI_ENABLED ?? "false",
  },
});
const stop = () => { if (!keepRunning && backend.exitCode === null) backend.kill(); };
try {
  await waitFor(`http://localhost:${PORT}/actuator/health`, 180);

  console.log("4/5 수집(CRM → COMMERCE → INTERACTION)");
  for (const file of ["1-crm.json", "2-commerce.json", "3-interaction.json"]) await ingest(file);

  console.log("5/5 합성 세계 표시(organization_settings.synthetic_world = true)");
  run("docker", ["exec", "relayops-world-postgres", "psql", "-U", "relayops", "-d", "relayops", "-q", "-c",
    `UPDATE organization_settings SET synthetic_world = TRUE WHERE organization_id = ${ORG}`]);
  const manifest = JSON.parse(readFileSync(join(OUT, "manifest.json"), "utf-8"));
  console.log(`완료: 시드 ${seed}, 건수 ${JSON.stringify(manifest.counts)}`);
  if (keepRunning) console.log(`백엔드는 http://localhost:${PORT} 에서 계속 실행(pid ${backend.pid}). 끝낼 때 프로세스를 종료한다.`);
} finally {
  stop();
}
if (keepRunning) backend.unref();
