"""상담사 콘솔 역할별 거래 결정 브라우저 E2E (FR-008·FR-010·FR-117, ADR-038).

표준 전체 취소는 `실행 확인` Queue에서 담당 상담사가, 위임 한도를 넘는 취소는 `예외 승인 대기` Queue에서 팀장이
결정하는지 실제 화면으로 확인한다. 권한이 없는 작업자에게는 결정 버튼이 보이지 않아야 한다.
세 스택(PostgreSQL relayops-postgres, Java AI 사용, Python, Next.js)이 떠 있어야 한다. Local Baseline 기준.

실행: python scripts/e2e-console-ui.py [--web http://localhost:3000] [--customer http://localhost:3001] [--shots 폴더]
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import Page, expect, sync_playwright

PSQL = ["docker", "exec", "relayops-postgres", "psql", "-U", "relayops", "-d", "relayops", "-qAt", "-v", "ON_ERROR_STOP=1", "-c"]
MANAGER, AGENT = "1", "2"
RUN = format(int(time.time()), "x")


def sql(query: str) -> str:
    return subprocess.run(PSQL + [query], capture_output=True, text=True, encoding="utf-8", check=True).stdout.strip()


def fixture(tag: str, amount: int) -> int:
    customer = sql(f"INSERT INTO customers(organization_id,external_key,name) VALUES(1,'ui-{RUN}-{tag}','UI {tag} {RUN}') RETURNING id")
    order = sql(f"INSERT INTO orders(organization_id,customer_id,order_number,status,amount) "
                f"VALUES(1,{customer},'UI-{RUN}-{tag}','PAID',{amount}) RETURNING id")
    sql(f"INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) VALUES(1,{order},'UI 상품',1,{amount});"
        f"INSERT INTO payments(organization_id,order_id,status,amount) VALUES(1,{order},'PAID',{amount});"
        f"INSERT INTO fulfillments(organization_id,order_id,status,expected_ship_date) VALUES(1,{order},'READY',CURRENT_DATE+2);"
        f"INSERT INTO mock_commerce_orders(organization_id,order_id,amount,status,fault_mode) VALUES(1,{order},{amount},'READY','NONE')")
    return int(customer)


def request_cancellation(web: str, customer: int) -> tuple[int, int]:
    body = json.dumps({"subject": "주문 취소", "message": "주문 취소해주세요. 아직 출고 전이에요"}).encode()
    req = urllib.request.Request(f"{web}/backend/customer/conversations", data=body, method="POST", headers={
        "Content-Type": "application/json", "X-Organization-Id": "1", "X-Customer-Id": str(customer)})
    case_id = json.loads(urllib.request.urlopen(req).read())["conversation"]["id"]
    for _ in range(60):
        row = sql(f"SELECT id FROM approvals WHERE conversation_id={case_id} AND status='PENDING'")
        if row:
            return case_id, int(row)
        time.sleep(0.5)
    raise AssertionError(f"Case {case_id} 승인 요청이 생기지 않음")


def act_as(page: Page, actor: str) -> None:
    page.get_by_label("작업자").select_option(actor)
    page.wait_for_timeout(800)


def open_case(page: Page, queue: str, name: str) -> None:
    page.get_by_label("행동 Queue").get_by_role("button", name=queue).click()
    page.locator(".case-row", has_text=name).first.click()
    page.wait_for_timeout(800)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3000")
    # 고객 문의 접수는 고객 화면 앱을 거친다(ADR-055)
    parser.add_argument("--customer", default="http://localhost:3001")
    parser.add_argument("--shots", default=None)
    args = parser.parse_args()
    shots = Path(args.shots) if args.shots else None
    if shots:
        shots.mkdir(parents=True, exist_ok=True)

    standard_customer = fixture("std", 30000)      # 상담사 위임 한도(100,000원) 안
    exception_customer = fixture("exc", 150000)    # 한도 초과 → 팀장 예외 승인
    standard_case, standard_approval = request_cancellation(args.customer, standard_customer)
    exception_case, exception_approval = request_cancellation(args.customer, exception_customer)
    assert sql(f"SELECT required_authority FROM approvals WHERE id={standard_approval}") == "AGENT"
    assert sql(f"SELECT required_authority FROM approvals WHERE id={exception_approval}") == "MANAGER"

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 1440, "height": 1000})
        errors: list[str] = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(args.web)
        page.get_by_label("작업자").wait_for()

        # 팀장은 표준 취소를 대신 결정하지 않는다. 먼저 담당 상담사를 배정한다
        act_as(page, MANAGER)
        open_case(page, "실행 확인", f"UI std {RUN}")
        approval = page.locator(".context-section.approval")
        expect(approval.get_by_text("담당 상담사 실행 확인 필요")).to_be_visible()
        expect(approval.get_by_role("button", name="확인 후 실행")).to_have_count(0)
        page.locator(".context-section").filter(has_text="담당과 진행").get_by_label("담당 상담사").select_option(AGENT)
        page.wait_for_timeout(1000)

        # 담당 상담사는 표준 취소를 실행 확인한다
        act_as(page, AGENT)
        open_case(page, "실행 확인", f"UI std {RUN}")
        if shots:
            page.screenshot(path=str(shots / "1-agent-execution-confirmation.png"))
        page.locator(".context-section.approval").get_by_role("button", name="확인 후 실행").click()
        for _ in range(40):
            if sql(f"SELECT o.status FROM orders o JOIN cancellation_claims c ON c.order_id=o.id "
                   f"JOIN approvals a ON a.claim_id=c.id WHERE a.id={standard_approval}") == "CANCELED":
                break
            time.sleep(0.5)
        else:
            raise AssertionError("상담사 실행 확인 뒤 주문이 취소되지 않음")

        # 상담사는 예외 승인 버튼을 볼 수 없다
        open_case(page, "예외 승인 대기", f"UI exc {RUN}")
        approval = page.locator(".context-section.approval")
        expect(approval.get_by_text("팀장 예외 승인 필요")).to_be_visible()
        expect(approval.get_by_text("팀장 권한이 필요합니다.")).to_be_visible()
        expect(approval.get_by_role("button", name="승인 후 실행")).to_have_count(0)

        # 팀장은 예외를 거절한다. 거래는 바뀌지 않는다
        act_as(page, MANAGER)
        open_case(page, "예외 승인 대기", f"UI exc {RUN}")
        if shots:
            page.screenshot(path=str(shots / "2-manager-exception-approval.png"))
        # ADR-049: 거절은 법정 문서 기준 사유 코드를 고른 뒤에만 가능하다
        box = page.locator(".context-section.approval")
        expect(box.get_by_role("button", name="거절")).to_be_disabled()
        box.get_by_label("거절 사유").select_option("DUPLICATE_REQUEST")
        box.get_by_label("메모", exact=True).fill("같은 주문의 중복 요청")
        box.get_by_role("button", name="거절").click()
        for _ in range(20):
            if sql(f"SELECT status FROM approvals WHERE id={exception_approval}") == "REJECTED":
                break
            time.sleep(0.5)
        else:
            raise AssertionError("팀장 거절이 기록되지 않음")
        order_status = sql(f"SELECT o.status FROM orders o JOIN customers c ON c.id=o.customer_id WHERE c.id={exception_customer}")
        assert order_status == "PAID", order_status
        assert sql(f"SELECT rejection_reason_code FROM approvals WHERE id={exception_approval}") == "DUPLICATE_REQUEST"
        browser.close()

    if errors:
        print("FAIL 화면 오류:", errors)
        return 1
    print(f"PASS  콘솔 역할별 거래 결정: 표준 Case {standard_case} 상담사 실행 확인 후 취소, "
          f"예외 Case {exception_case} 상담사 버튼 없음·팀장 거절 후 주문 유지")
    return 0


if __name__ == "__main__":
    sys.exit(main())
