"use client";

// 고객 화면 위쪽 막대. 고객에게는 회사 안 메뉴·점수를 보이지 않는다.
import Link from "next/link";
import { usePathname } from "next/navigation";

export function CsTop() {
  const path = usePathname();
  return <header className="cs-top">
    <Link className="cs-brand" href="/"><img src="/brand/hero_mascot.webp" alt="" />고객 문의</Link>
    <nav aria-label="고객 메뉴">
      <Link href="/" aria-current={path === "/" ? "page" : undefined}>내 문의</Link>
      <Link href="/visitor" aria-current={path.startsWith("/visitor") ? "page" : undefined}>비회원 문의</Link>
    </nav>
  </header>;
}
