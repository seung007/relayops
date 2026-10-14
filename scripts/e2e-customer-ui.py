"""고객 화면 브라우저 E2E (AC-E2E-13).

문의 접수 → AI 자동 답변 표시(새로고침 없이) → 해결 확인 → 종료 표시까지 실제 화면을 조작한다.
데모 고객(김민지)과 데모 주문(발송 예정일 있음, V11)을 쓴다. 세 스택이 떠 있어야 한다.

고객 화면은 콘솔과 다른 앱이다(ADR-055). --web은 고객 화면 앱 주소다.

실행: python scripts/e2e-customer-ui.py [--web http://localhost:3001] [--shots 폴더]
필요: pip install playwright (브라우저는 playwright install chromium)
"""
from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

from playwright.sync_api import sync_playwright


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3001")
    parser.add_argument("--shots", default=None)
    args = parser.parse_args()
    shots = Path(args.shots) if args.shots else None
    if shots:
        shots.mkdir(parents=True, exist_ok=True)

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 1400, "height": 900})
        errors: list[str] = []
        page.on("pageerror", lambda error: errors.append(str(error)))

        page.goto(args.web)
        # 콘솔 메뉴가 고객 화면 앱에 실리지 않는다(ADR-055 결정 1)
        if page.locator(".app-rail").count() > 0 or page.get_by_text("상담함").count() > 0:
            errors.append("고객 화면 앱에 콘솔 메뉴 표시")
        page.get_by_label("시험 고객").select_option("1")
        page.get_by_label("문의 제목").fill("배송 문의")
        page.get_by_label("문의 내용").fill("주문한 상품 언제 발송되나요?")
        page.get_by_role("button", name="문의 접수").click()

        started = time.time()
        page.get_by_text("발송 예정일은").first.wait_for(timeout=15000)
        waited = time.time() - started
        page.get_by_text("문의가 해결되었나요?").wait_for(timeout=5000)
        # ADR-047: 금지어 "자동 응답" 대신 "AI 답변"으로 AI 작성임을 밝힌다
        page.locator(".customer-messages").get_by_text("AI 답변", exact=True).first.wait_for(timeout=5000)
        if page.get_by_text("자동 응답").count() > 0:
            errors.append("고객 화면에 금지어 '자동 응답' 표시")
        if shots:
            page.screenshot(path=str(shots / "1-ai-answer.png"))

        page.get_by_role("button", name="해결됐어요").click()
        page.get_by_text("이번 상담은 어떠셨나요?").wait_for(timeout=5000)
        page.locator(".customer-cases button").first.get_by_text("종료").wait_for(timeout=5000)
        if shots:
            page.screenshot(path=str(shots / "2-closed.png"))
        browser.close()

    if errors:
        print("FAIL 화면 오류:", errors)
        return 1
    print(f"PASS  AC-E2E-13 고객 화면: AI 답변 {waited:.1f}초 안에 표시, 해결 확인 후 목록·상세 모두 종료")
    return 0


if __name__ == "__main__":
    sys.exit(main())
