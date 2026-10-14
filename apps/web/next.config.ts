import type { NextConfig } from "next";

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
        destination: `${process.env.RELAYOPS_BACKEND_URL ?? "http://127.0.0.1:8080"}/api/console/:path*`,
      },
    ];
  },
};

export default nextConfig;
