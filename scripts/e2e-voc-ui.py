"""고객 의견 화면 브라우저 E2E (MVP 2 첫 조각, ADR-051, CONTRACTS 9.1).

종료 Case 두 건을 공개 API로 만들고 수집·분석한 뒤 화면에서 확인한다.
- 원문 강조가 코드 포인트 기준으로 정확한지(이모지 뒤 구간)
- 팀장이 값을 바꾸면 AI 원래 값과 교정 이력이 함께 보이는지(AC-VOC-04)
- 원문을 드래그해 놓친 의견을 추가할 수 있는지
- 담당하지 않은 상담사의 교정이 거절되는지(AC-VOC-18)
세 스택(PostgreSQL relayops-postgres, Java AI 사용, Python AI_PROVIDER=local, Next.js)이 떠 있어야 한다.

고객 문의는 고객 화면 앱(--customer, 기본 3001)으로, 콘솔 조작은 콘솔 앱(--web)으로 보낸다(ADR-055).

실행: python scripts/e2e-voc-ui.py [--web http://localhost:3000] [--customer http://localhost:3001] [--shots 폴더]
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import urllib.request
from pathlib import Path

from playwright.sync_api import Page, expect, sync_playwright

PSQL = ["docker", "exec", "relayops-postgres", "psql", "-U", "relayops", "-d", "relayops", "-qAt", "-v", "ON_ERROR_STOP=1", "-c"]
COMPOUND = "맛은 좋은데 포장이 터져서 왔어요"
EMOJI = ["👍👍 배송 진짜 빨라요", "근데 박스가 좀 찌그러졌어요"]


def sql(query: str) -> str:
    return subprocess.run(PSQL + [query], capture_output=True, text=True, encoding="utf-8", check=True).stdout.strip()


CUSTOMER_APP = "http://localhost:3001"


def call(web: str, method: str, path: str, headers: dict[str, str], body: object | None = None) -> dict:
    data = None if body is None else json.dumps(body).encode()
    base = CUSTOMER_APP if path.startswith("/customer/") else web
    request = urllib.request.Request(f"{base}/backend{path}", data=data, method=method, headers={
        "Content-Type": "application/json", "X-Organization-Id": "1", **headers})
    with urllib.request.urlopen(request, timeout=90) as response:
        text = response.read().decode()
        return json.loads(text) if text else {}


def closed_case(web: str, messages: list[str]) -> int:
    customer, manager = {"X-Customer-Id": "1"}, {"X-Actor-Id": "1"}
    case_id = call(web, "POST", "/customer/conversations", customer, {"subject": "E2E 고객 의견", "message": messages[0]})["conversation"]["id"]
    for body in messages[1:]:
        call(web, "POST", f"/customer/conversations/{case_id}/messages", customer, {"body": body})
    status = call(web, "GET", f"/customer/conversations/{case_id}", customer)["conversation"]["status"]
    if status in ("IN_PROGRESS", "SNOOZED"):
        call(web, "POST", f"/console/conversations/{case_id}/messages", manager, {"body": "확인 후 처리했습니다.", "internal": False})
        call(web, "PATCH", f"/console/conversations/{case_id}/status", manager, {"status": "RESOLVED", "reason": "E2E 안내 완료"})
    call(web, "POST", f"/customer/conversations/{case_id}/resolution", customer, {"resolved": True})
    return case_id


def prepare(web: str) -> tuple[int, int]:
    compound = closed_case(web, [COMPOUND])
    emoji = closed_case(web, EMOJI)
    call(web, "POST", "/console/voc/collections", {"X-Actor-Id": "1"}, {"limit": 500})
    sources = []
    for case_id in (compound, emoji):
        source = int(sql(f"SELECT id FROM voc_sources WHERE conversation_id={case_id}"))
        call(web, "POST", f"/console/voc/sources/{source}/extractions", {"X-Actor-Id": "1"})
        sources.append(source)
    return sources[0], sources[1]


def open_source(page: Page, quote: str) -> None:
    page.locator(".voc-row", has_text=quote).first.click()
    expect(page.locator(".voc-text")).to_be_visible()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3000")
    parser.add_argument("--customer", default="http://localhost:3001")
    parser.add_argument("--shots", type=Path)
    args = parser.parse_args()
    global CUSTOMER_APP
    CUSTOMER_APP = args.customer
    compound_source, emoji_source = prepare(args.web)
    if args.shots:
        args.shots.mkdir(parents=True, exist_ok=True)
    errors: list[str] = []

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(args.web)
        page.get_by_title("고객 의견").click()
        expect(page.get_by_role("heading", name="고객 의견").or_(page.locator("strong", has_text="고객 의견"))).to_be_visible()

        # 1. 이모지 뒤 구간도 원문 글자와 정확히 겹친다 (Array.from 기준)
        open_source(page, "근데 박스가 좀 찌그러졌어요")
        marks = page.locator(".voc-text mark")
        expect(marks).to_have_count(2)
        assert marks.nth(1).inner_text() == "근데 박스가 좀 찌그러졌어요", marks.nth(1).inner_text()
        assert "negative" in (marks.nth(1).get_attribute("class") or "")
        assert "positive" in (marks.nth(0).get_attribute("class") or "")
        if args.shots:
            page.screenshot(path=str(args.shots / "voc-1-emoji-spans.png"))

        # 2. 팀장 교정: 원래 값과 교정 이력이 함께 남는다 (AC-VOC-04)
        open_source(page, "포장이 터져서 왔어요")
        card = page.locator(".voc-card", has_text="포장이 터져서 왔어요")
        card.click()
        card.get_by_role("button", name="값 바꾸기").click()
        card.get_by_label("감정 신호").select_option("NEUTRAL")
        card.get_by_label("사유").fill("E2E: 사실 전달에 가까움")
        card.get_by_role("button", name="교정 저장").click()
        expect(card.locator(".voc-badges")).to_contain_text("사람 교정")
        expect(card.locator(".voc-original")).to_contain_text("부정")
        expect(card.locator(".voc-history")).to_contain_text("E2E: 사실 전달에 가까움")

        # 3. 원문을 드래그해 놓친 의견 추가 ("맛은" = 코드 포인트 0~2)
        page.evaluate("""() => {
            const box = document.querySelector('.voc-text');
            const walker = document.createTreeWalker(box, NodeFilter.SHOW_TEXT);
            const node = walker.nextNode();
            const range = document.createRange();
            range.setStart(node, 0); range.setEnd(node, 2);
            const selection = window.getSelection(); selection.removeAllRanges(); selection.addRange(range);
            box.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
        }""")
        expect(page.locator(".voc-span q")).to_have_text("맛은")
        page.get_by_role("button", name="놓친 의견 추가").click()
        form = page.locator(".voc-section .voc-form").first
        form.get_by_label("대상").select_option("PRODUCT")
        form.get_by_label("속성").select_option("QUALITY")
        form.get_by_label("감정 신호").select_option("POSITIVE")
        form.get_by_label("사유").fill("E2E: 놓친 의견")
        form.get_by_role("button", name="의견 추가").click()
        expect(page.locator(".voc-card", has_text="사람 추가")).to_be_visible()
        if args.shots:
            page.screenshot(path=str(args.shots / "voc-2-corrected-and-added.png"), full_page=True)

        # 4. 담당하지 않은 상담사는 교정할 수 없다 (AC-VOC-18)
        page.locator(".voc-list select").first.select_option("2")
        expect(page.locator(".voc-run-bar")).to_have_count(0)  # 수집·분석 버튼은 팀장에게만
        open_source(page, "맛은 좋은데")
        agent_card = page.locator(".voc-card", has_text="맛은 좋은데")
        agent_card.click()
        agent_card.get_by_role("button", name="의견 아님").click()
        agent_card.get_by_label("사유").fill("E2E: 권한 없음 확인")
        agent_card.get_by_role("button", name="의견 아님으로 저장").click()
        expect(page.locator(".error-bar")).to_contain_text("담당 Case")

        # 5. 휴대폰 너비에서 목록·원문 전환
        mobile = browser.new_page(viewport={"width": 390, "height": 844})
        mobile.goto(args.web)
        mobile.get_by_title("고객 의견").click()
        mobile.locator(".voc-row", has_text="근데 박스가 좀 찌그러졌어요").first.click()
        expect(mobile.locator(".voc-text")).to_be_visible()
        assert mobile.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "가로 스크롤 발생"
        if args.shots:
            mobile.screenshot(path=str(args.shots / "voc-3-mobile.png"))
        browser.close()

    corrections = sql("SELECT count(*) FROM classification_corrections c JOIN voc_observations o ON o.id=c.observation_id "
                      f"WHERE o.source_id={compound_source}")
    human = sql(f"SELECT quote FROM voc_observations WHERE source_id={compound_source} AND origin='HUMAN'")
    assert corrections == "1", f"교정 기록 {corrections}건(팀장 1건만 있어야 함)"
    assert human == "맛은", human
    assert not errors, errors
    print(f"고객 의견 화면 E2E 통과: 원천 #{compound_source}·#{emoji_source}, 교정 1건, 사람 추가 1건, 상담사 교정 거절")
    return 0


if __name__ == "__main__":
    sys.exit(main())
