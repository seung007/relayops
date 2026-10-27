import type { Metadata } from "next";
import "./globals.css";
import { CsTop } from "@/lib/top";

export const metadata: Metadata = {
  title: "RelayOps 고객 문의",
  description: "주문·배송 문의 접수와 처리 상태 확인",
};

export default function RootLayout({ children }: Readonly<{ children: React.ReactNode }>) {
  return (
    <html lang="ko">
      <body><CsTop />{children}</body>
    </html>
  );
}
