import type { Metadata } from "next";
import "./globals.css";
import { Shell } from "@/lib/shell";

export const metadata: Metadata = {
  title: "RelayOps",
  description: "이커머스 팀이 고객과의 관계를 고객 단위로 관리하는 CRM",
};

export default function RootLayout({ children }: Readonly<{ children: React.ReactNode }>) {
  return (
    <html lang="ko">
      <body><Shell>{children}</Shell></body>
    </html>
  );
}
