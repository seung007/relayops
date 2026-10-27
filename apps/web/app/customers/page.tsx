"use client";

// 고객 찾기: 원천 고객 ID·고객 키·가린 이름으로 찾는다(검색어 필수, 목록 전체를 내려받지 않음). 담당자는 검색 대신 담당 상담·작업에서 고객으로 들어간다.
import { Search } from "lucide-react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { FormEvent, useState } from "react";
import { crm } from "@/lib/crm-api";
import type { CustomerSearchItem } from "@/lib/contracts";
import { formatDate, PageHead } from "@/lib/shell";
import { useSession } from "@/lib/session";
import { Empty, Forbidden, InlineProblem } from "@/lib/states";
import { useAction } from "@/lib/use-load";

export default function CustomersPage() {
  const router = useRouter();
  const { can } = useSession();
  const [number, setNumber] = useState("");
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<CustomerSearchItem[] | null>(null);
  const search = useAction();

  function open(event: FormEvent) {
    event.preventDefault();
    const id = number.trim();
    if (/^\d+$/.test(id)) router.push(`/customers/${id}`);
  }

  async function find(event: FormEvent) {
    event.preventDefault();
    await search.run(async () => setResults((await crm.searchCustomers(query.trim())).items));
  }

  if (!can("CUSTOMER_STATE_READ") && !can("CUSTOMER_SEARCH")) return <div className="page"><PageHead crumb="고객" title="고객 찾기" /><Forbidden /></div>;

  return (
    <div className="page">
      <PageHead crumb="고객" title="고객 찾기" desc="고객 한 명의 생애 단계, 관계 위험, 주문·상담·회복 기록을 한 화면에서 봐요." />
      {can("CUSTOMER_SEARCH") && (
        <section className="card rise" style={{ marginBottom: 16 }}>
          <div className="card-head"><h2>고객 검색</h2><span className="sub">쇼핑몰 고객 ID·고객 키 또는 가린 이름(예: 김*지)</span></div>
          <form className="search-row" onSubmit={find}>
            <label><Search size={16} aria-hidden="true" /><span className="visually-hidden">검색어</span>
              <input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="고객 ID, 고객 키, 가린 이름" />
            </label>
            <button className="btn primary" disabled={search.busy || !query.trim()}>{search.busy ? "찾는 중" : "찾기"}</button>
          </form>
          <InlineProblem error={search.error} />
          {results && (results.length === 0 ? <Empty title="맞는 고객이 없어요" mascot={false}>검색어는 그대로 두었어요.</Empty> : (
            <div className="rows">
              {results.map((item) => (
                <Link key={item.customerId} className="row" href={`/customers/${item.customerId}`}>
                  <span><span className="name">{item.maskedName}</span><span className="meta" style={{ display: "block" }}>고객 {item.customerId}</span></span>
                  <span className="meta">{item.sourceRefs.map((ref) => ref.sourceSystem).join(" · ") || "원천 없음"}</span>
                  <span className="meta">{item.lastOrderedAt ? `마지막 주문 ${formatDate(item.lastOrderedAt)}` : "주문 없음"}</span>
                  <span className="more-link">상세 보기</span>
                </Link>
              ))}
            </div>
          ))}
        </section>
      )}
      <section className="card rise">
        <div className="card-head"><h2>고객 번호로 열기</h2><span className="sub">주문·상담 화면에 적힌 고객 번호</span></div>
        <form className="search-row" onSubmit={open}>
          <label><Search size={16} aria-hidden="true" /><span className="visually-hidden">고객 번호</span>
            <input inputMode="numeric" value={number} onChange={(event) => setNumber(event.target.value.replace(/[^0-9]/g, ""))} placeholder="예: 1024" />
          </label>
          <button className="btn" disabled={!number}>고객 보기</button>
        </form>
      </section>
    </div>
  );
}
