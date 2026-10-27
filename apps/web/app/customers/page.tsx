"use client";

// 고객 찾기. 이름·연락처 검색은 아직 새 로그인 방식에 잇지 않았다(요청하지 않음). 지금은 고객 번호로 고객 상세를 연다.
import { Search } from "lucide-react";
import { useRouter } from "next/navigation";
import { FormEvent, useState } from "react";
import { PageHead } from "@/lib/shell";
import { useSession } from "@/lib/session";
import { Forbidden, Unavailable } from "@/lib/states";

export default function CustomersPage() {
  const router = useRouter();
  const { can } = useSession();
  const [number, setNumber] = useState("");
  const [query, setQuery] = useState("");
  const [tried, setTried] = useState(false);

  function open(event: FormEvent) {
    event.preventDefault();
    const id = number.trim();
    if (/^\d+$/.test(id)) router.push(`/customers/${id}`);
  }

  if (!can("CUSTOMER_STATE_READ")) return <div className="page"><PageHead crumb="고객" title="고객 찾기" /><Forbidden /></div>;

  return (
    <div className="page">
      <PageHead crumb="고객" title="고객 찾기" desc="고객 한 명의 생애 단계, 관계 위험, 주문·상담 기록을 한 화면에서 봐요." />
      <section className="card rise" style={{ marginBottom: 16 }}>
        <div className="card-head"><h2>고객 번호로 열기</h2><span className="sub">주문·상담 화면에 적힌 고객 번호</span></div>
        <form className="search-row" onSubmit={open}>
          <label><Search size={16} aria-hidden="true" /><span className="visually-hidden">고객 번호</span>
            <input inputMode="numeric" value={number} onChange={(event) => setNumber(event.target.value.replace(/[^0-9]/g, ""))} placeholder="예: 1024" />
          </label>
          <button className="btn primary" disabled={!number}>고객 보기</button>
        </form>
      </section>
      <section className="card rise">
        <div className="card-head"><h2>이름·연락처로 찾기</h2></div>
        <form className="search-row" onSubmit={(event) => { event.preventDefault(); setTried(true); }}>
          <label><Search size={16} aria-hidden="true" /><span className="visually-hidden">이름 또는 연락처</span>
            <input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="이름, 전화 끝 4자리, 이메일" />
          </label>
          <button className="btn" disabled={!query.trim()}>찾기</button>
        </form>
        {tried && <Unavailable title="이름·연락처 검색은 아직 연결 전이에요">쓴 검색어는 그대로 두었어요. 지금은 고객 번호로 열 수 있어요.</Unavailable>}
      </section>
    </div>
  );
}
