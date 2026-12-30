import type { Metadata } from "next";
import "./globals.css";
import { Shell } from "@/lib/shell";

export const metadata: Metadata = {
  title: "RelayOps",
  description: "AI 기반 이커머스 고객 문의 분류·응대 자동화 백엔드",
};

export default function RootLayout({ children }: Readonly<{ children: React.ReactNode }>) {
  return (
    <html lang="ko">
      <body><Shell>{children}</Shell></body>
    </html>
  );
}
