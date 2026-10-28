import type { NextConfig } from "next";
import { PHASE_PRODUCTION_BUILD } from "next/constants";

// 고객 화면 앱(ADR-055). Java의 /api/customer/…만 부른다. 콘솔 경로는 Java가 SURFACE_MISMATCH로 막는다.
// /backend/… 전달은 proxy.ts가 실행 때 환경 변수로 한다. Vercel 빌드(VERCEL=1)는 공개 Java API 입구(https)와 문의 받을 합성 회사 번호가 없으면 실패시킨다.
// 시험 고객 선택기(헤더 신원, 로컬 개발 전용)는 Vercel에서 켜지 않는다.
// 빌드 입력 검사는 빌드 단계에서만 한다(next start도 이 파일을 읽는다).
function checkVercelBuild() {
  const backend = process.env.RELAYOPS_BACKEND_URL ?? (process.env.VERCEL ? "" : "http://127.0.0.1:8080");
  const edgeSecret = process.env.RELAYOPS_EDGE_SECRET ?? "";
  if (process.env.VERCEL) {
    if (!/^https:\/\/[^/]+$/.test(backend)) {
      throw new Error("Vercel 빌드에는 RELAYOPS_BACKEND_URL(https://<Java API 입구>, 끝에 / 없이)이 필요합니다.");
    }
    if (edgeSecret.length < 32) {
      throw new Error("Vercel 빌드에는 RELAYOPS_EDGE_SECRET(서버 전용, 32자 이상)이 필요합니다. 공개 입구가 Vercel에서 온 요청인지 확인하는 값입니다.");
    }
    if (!/^[1-9][0-9]*$/.test(process.env.NEXT_PUBLIC_VISITOR_ORGANIZATION_ID ?? "")) {
      throw new Error("Vercel 빌드에는 NEXT_PUBLIC_VISITOR_ORGANIZATION_ID(배포 DB의 합성 회사 번호)가 필요합니다.");
    }
    if (process.env.ENABLE_TEST_CUSTOMER_SELECTOR === "1") {
      throw new Error("ENABLE_TEST_CUSTOMER_SELECTOR는 로컬 개발 전용입니다. Vercel에서 켜지 않습니다.");
    }
  }
}

const nextConfig: NextConfig = {
  turbopack: {
    root: process.cwd(),
  },
  experimental: {
    // 문의 접수는 Java가 AI 분석까지 마친 뒤 응답하므로 기본 30초보다 길게 둔다(콘솔 앱과 같은 값)
    proxyTimeout: 200_000,
  },
};

export default function config(phase: string): NextConfig {
  if (phase === PHASE_PRODUCTION_BUILD) checkVercelBuild();
  return nextConfig;
}
