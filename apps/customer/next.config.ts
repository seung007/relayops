import type { NextConfig } from "next";

// 고객 화면 앱(ADR-055). Java의 /api/customer/…만 부른다. 콘솔 경로는 Java가 SURFACE_MISMATCH로 막는다.
const nextConfig: NextConfig = {
  turbopack: {
    root: process.cwd(),
  },
  experimental: {
    // 문의 접수는 Java가 AI 분석까지 마친 뒤 응답하므로 기본 30초보다 길게 둔다(콘솔 앱과 같은 값)
    proxyTimeout: 200_000,
  },
  async rewrites() {
    return [
      {
        source: "/backend/customer/:path*",
        destination: `${process.env.RELAYOPS_BACKEND_URL ?? "http://127.0.0.1:8080"}/api/customer/:path*`,
      },
    ];
  },
};

export default nextConfig;
