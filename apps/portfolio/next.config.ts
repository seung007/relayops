import type { NextConfig } from "next";

// 공개 포트폴리오 페이지: 정적 파일만 내보낸다(서버 코드·API 경로·외부 호출 없음). Vercel 무료 범위에서 그대로 올린다.
const config: NextConfig = {
  output: "export",
  images: { unoptimized: true },
  trailingSlash: true,
};

export default config;
