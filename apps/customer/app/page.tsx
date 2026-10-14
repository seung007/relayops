import { CustomerApp } from "./customer-app";

// 시험 고객 목록은 앱 설정 DEMO_CUSTOMER_IDS(쉼표 구분)로 정한다(ADR-055 결정 4). 고객 목록 API는 만들지 않는다.
export const dynamic = "force-dynamic";

function demoCustomerIds(): number[] {
  const ids = (process.env.DEMO_CUSTOMER_IDS ?? "1")
    .split(",").map(value => Number(value.trim())).filter(value => Number.isInteger(value) && value > 0);
  return ids.length ? [...new Set(ids)] : [1];
}

export default function Page() {
  return <CustomerApp customerIds={demoCustomerIds()} />;
}
