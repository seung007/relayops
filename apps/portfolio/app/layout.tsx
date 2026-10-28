import type { Metadata, Viewport } from "next";
import "./globals.css";

export const metadata: Metadata = {
  title: "RelayOps · 이커머스 고객 관계 CRM 포트폴리오",
  description: "고객 기록 → 관계 판단 → 직책별 업무 → 결과 → 다음 개선을 구현한 B2B SaaS CRM 프로젝트 설명(합성 데이터)",
  robots: { index: true, follow: true },
};

export const viewport: Viewport = { width: "device-width", initialScale: 1 };

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return <html lang="ko"><body>{children}</body></html>;
}
