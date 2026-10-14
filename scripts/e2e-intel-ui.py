"""고객 확인 화면 브라우저 E2E (MVP 2~3 단계 1·2, 출력물 설계 S2).

수집 API로 공용 이메일 가족 레코드를 넣고, 화면에서 식별 충돌을 같은 고객으로 결정한 뒤
원천 고객 ID로 검색해 Customer 360(원천 레코드 2건·연결 근거)과 고객 누적 요약 만들기를 확인한다.
기획자로 바꾸면 Customer 360을 볼 수 없어야 한다. 세 스택과 콘솔 앱이 떠 있어야 한다. Local Baseline 기준.

실행: python scripts/e2e-intel-ui.py [--web http://localhost:3000] [--shots 폴더]
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import expect, sync_playwright

RUN = format(int(time.time() * 1000), "x")


def ingest(web: str, body: dict) -> dict:
    request = urllib.request.Request(f"{web}/backend/console/cdp/ingestions", data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": "1"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode())


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3000")
    parser.add_argument("--shots", type=Path)
    args = parser.parse_args()
    digits = RUN[-6:]
    email = f"ui-{RUN}@example.com"
    ingest(args.web, {"sourceSystem": "CRM", "batchKey": f"ui-{RUN}-crm", "customers": [
        {"sourceCustomerId": f"ui-m-{RUN}", "recordKind": "MEMBER", "displayName": "최가족", "email": email, "phone": f"010-{int(digits, 16) % 10000:04d}-1001"}]})
    second = ingest(args.web, {"sourceSystem": "COMMERCE", "batchKey": f"ui-{RUN}-com", "customers": [
        {"sourceCustomerId": f"ui-c-{RUN}", "recordKind": "MEMBER", "displayName": "최자녀", "email": email, "phone": f"010-{int(digits, 16) % 10000:04d}-1002"}]})
    if second["identity"]["reviewRequired"] != 1:
        print("FAIL 준비: 검토 대상이 생기지 않음", second)
        return 1
    if args.shots:
        args.shots.mkdir(parents=True, exist_ok=True)
    errors: list[str] = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 1400, "height": 900})
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(args.web)
        page.get_by_title("고객 확인").click()
        page.get_by_label("작업자").select_option("3")  # CS/CX 관리자
        page.get_by_role("button", name="식별 충돌 검토").click()
        expect(page.get_by_text("같은 고객으로 정하면 되돌릴 수 없습니다", exact=False)).to_be_visible()
        record = page.locator(".assist-transaction").filter(has_text=f"ui-c-{RUN}")
        expect(record).to_be_visible()
        expect(record.get_by_text("(d) 이메일은 같고 전화가 다름")).to_be_visible()
        candidate = record.locator("select")
        candidate.select_option(index=1)
        record.locator("input").fill("같은 가구 확인")
        record.get_by_role("button", name="같은 고객").click()
        expect(page.locator(".assist-transaction").filter(has_text=f"ui-c-{RUN}")).to_have_count(0)
        if args.shots:
            page.screenshot(path=str(args.shots / "1-review.png"))

        page.get_by_role("button", name="고객 360").click()
        page.get_by_label("고객 검색").fill(f"ui-c-{RUN}")
        page.get_by_label("고객 검색").press("Enter")
        expect(page.get_by_text("원천 레코드와 연결 근거")).to_be_visible()
        expect(page.locator(".intel-360").get_by_text(f"ui-m-{RUN}", exact=False)).to_be_visible()
        expect(page.locator(".intel-360").get_by_text(f"ui-c-{RUN}", exact=False)).to_be_visible()
        expect(page.get_by_text("요약 없음")).to_be_visible()
        page.get_by_role("button", name="만들기").click()
        expect(page.get_by_text("요약 없음")).to_have_count(0)
        expect(page.get_by_role("button", name="다시 만들기")).to_be_visible()
        if args.shots:
            page.screenshot(path=str(args.shots / "2-360.png"))

        page.get_by_label("작업자").select_option("4")  # 기획자
        page.get_by_role("button", name="고객 360").click()
        page.get_by_label("고객 검색").fill(f"ui-c-{RUN}")
        page.get_by_label("고객 검색").press("Enter")
        expect(page.locator(".error-bar")).to_be_visible()
        browser.close()
    if errors:
        print("FAIL 화면 오류:", errors)
        return 1
    print(f"PASS  고객 확인 화면: 식별 충돌 같은 고객 결정, Customer 360 원천 2건, 요약 만들기, 기획자 차단 (run {RUN})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
