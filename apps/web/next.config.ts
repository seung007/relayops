import type { NextConfig } from "next";
import { PHASE_PRODUCTION_BUILD } from "next/constants";

// /backend/… 전달은 proxy.ts가 실행 때 환경 변수로 한다. 로컬은 127.0.0.1:8080 기본값을 쓰지만, Vercel 빌드(VERCEL=1)는 공개 Java API 입구(https)가
// 없으면 실패시킨다: 로컬 주소로 배포돼 화면만 뜨고 기능이 끊긴 채 "연결됨"으로 보이지 않게.
// 빌드 입력 검사는 빌드 단계에서만 한다(next start도 이 파일을 읽는다).
function checkVercelBuild() {
  const backend = process.env.RELAYOPS_BACKEND_URL ?? (process.env.VERCEL ? "" : "http://127.0.0.1:8080");
  const edgeSecret = process.env.RELAYOPS_EDGE_SECRET ?? "";
  if (process.env.VERCEL && !/^https:\/\/[^/]+$/.test(backend)) {
    throw new Error("Vercel 빌드에는 RELAYOPS_BACKEND_URL(https://<Java API 입구>, 끝에 / 없이)이 필요합니다.");
  }
  if (process.env.VERCEL && edgeSecret.length < 32) {
    throw new Error("Vercel 빌드에는 RELAYOPS_EDGE_SECRET(서버 전용, 32자 이상)이 필요합니다. 공개 입구가 Vercel에서 온 요청인지 확인하는 값입니다.");
  }
}

const nextConfig: NextConfig = {
  turbopack: {
    root: process.cwd(),
  },
  experimental: {
    // 기본 30초면 실제 LLM 의견 분석(원천당 Java 제한 60초, 한 번에 최대 3건)이 화면에서 먼저 끊긴다
    proxyTimeout: 200_000,
  },
};

export default function config(phase: string): NextConfig {
  if (phase === PHASE_PRODUCTION_BUILD) checkVercelBuild();
  return nextConfig;
}
