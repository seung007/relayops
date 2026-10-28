import type { NextConfig } from "next";

// /backend/… 전달 대상은 빌드할 때 정해진다. 로컬은 127.0.0.1:8080 기본값을 쓰지만, Vercel 빌드(VERCEL=1)는 공개 Java API 입구(https)가
// 없으면 실패시킨다: 로컬 주소로 배포돼 화면만 뜨고 기능이 끊긴 채 "연결됨"으로 보이지 않게.
const backend = process.env.RELAYOPS_BACKEND_URL ?? (process.env.VERCEL ? "" : "http://127.0.0.1:8080");
if (process.env.VERCEL && !/^https:\/\/[^/]+$/.test(backend)) {
  throw new Error("Vercel 빌드에는 RELAYOPS_BACKEND_URL(https://<Java API 입구>, 끝에 / 없이)이 필요합니다.");
}

const nextConfig: NextConfig = {
  turbopack: {
    root: process.cwd(),
  },
  experimental: {
    // 기본 30초면 실제 LLM 의견 분석(원천당 Java 제한 60초, 한 번에 최대 3건)이 화면에서 먼저 끊긴다
    proxyTimeout: 200_000,
  },
  async rewrites() {
    return [
      // 콘솔 앱은 /api/console/…만 전달한다. 고객 API는 고객 화면 앱(apps/customer)이 부른다(ADR-055)
      {
        source: "/backend/console/:path*",
        destination: `${backend}/api/console/:path*`,
      },
    ];
  },
};

export default nextConfig;
