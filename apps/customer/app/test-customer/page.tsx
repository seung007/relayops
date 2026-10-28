import { notFound } from "next/navigation";
import { CustomerApp } from "../customer-app";

// 옛 시험 고객 선택(머리글로 고객을 고르는 개발용 화면, ADR-055 결정 4). 고객 기본 주소에서 떼어 냈고,
// ENABLE_TEST_CUSTOMER_SELECTOR=1인 로컬 개발에서만 열린다. 직원 로그인(f0) 설정의 서버는 이 머리글 주소를 막는다.
export const dynamic = "force-dynamic";

function demoCustomerIds(): number[] {
  const ids = (process.env.DEMO_CUSTOMER_IDS ?? "1")
    .split(",").map(value => Number(value.trim())).filter(value => Number.isInteger(value) && value > 0);
  return ids.length ? [...new Set(ids)] : [1];
}

export default function TestCustomerPage() {
  if (process.env.ENABLE_TEST_CUSTOMER_SELECTOR !== "1") notFound();
  return <CustomerApp customerIds={demoCustomerIds()} />;
}
