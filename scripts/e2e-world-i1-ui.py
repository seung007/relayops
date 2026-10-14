"""세계 v1 미니 블렌더 불량 사례(I1) 시연 흐름 브라우저 E2E (단계 6, DEPLOYMENT 11절 검토 순서 3~9).

화면에서 탐지(기준일 2026-03-01) → 확정(2026-03-02) → 고객 가치(2026-03-01) → 영향 분석(2026-03-02) → 제안 → 승인 요청
→ 승인(2026-04-05, 측정 2026-05-01부터 56일) → 보고서 → 상품 전달 → 과제 진행·측정 → 결과 기록(2026-07-31) → 계보까지 따라간다.

전제: 세계 v1(seed 20261006)을 수집하고 world-gold로 의견 분석을 마친 빈 원장, 콘솔 앱(3000).
`--seed`를 주면 이 스크립트가 /backend 경로로 수집·분석하고 psql로 합성 표시(synthetic_world)를 켠다(demo.mjs seed와 같은 순서).
AI 서버는 VOC_AI_PROVIDER=world-gold여야 한다. 실제 Gemini를 부르지 않는다.

실행: python scripts/e2e-world-i1-ui.py [--web http://localhost:3000] [--seed] [--shots 폴더]
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import urllib.request
from pathlib import Path

from playwright.sync_api import Page, expect, sync_playwright

WORLD = Path(__file__).resolve().parent.parent / "data" / "world" / "20261006"
PRODUCT = "미니 블렌더"


def call(web: str, method: str, path: str, body: dict | None = None, actor: int = 1) -> dict:
    request = urllib.request.Request(f"{web}/backend{path}", data=None if body is None else json.dumps(body).encode(), method=method,
                                     headers={"Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": str(actor)})
    with urllib.request.urlopen(request, timeout=120) as response:
        return json.loads(response.read().decode() or "{}")


def seed(web: str) -> None:
    if not (WORLD / "batches").exists():
        raise SystemExit(f"FAIL 준비: 세계 v1이 없음 ({WORLD}). npm run world:reset 또는 python scripts/synthetic/world.py --seed 20261006")
    for name in ["1-crm.json", "2-commerce.json", "3-interaction.json"]:
        call(web, "POST", "/console/cdp/ingestions", json.loads((WORLD / "batches" / name).read_text(encoding="utf-8")))
    while True:
        r = call(web, "POST", "/console/voc/extractions", {"limit": 10})
        if not (r.get("succeeded", 0) + r.get("partial", 0) + r.get("failed", 0)):
            break
    psql = os.environ.get("RELAYOPS_E2E_PSQL", "docker exec relayops-postgres psql -U relayops -d relayops").split()
    subprocess.run([*psql, "-tAc", "UPDATE organization_settings SET synthetic_world = TRUE WHERE organization_id = 1"], check=True, timeout=30)


def actor(page: Page, value: str) -> None:
    page.get_by_label("작업자").select_option(value)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3000")
    parser.add_argument("--seed", action="store_true")
    parser.add_argument("--shots", type=Path)
    args = parser.parse_args()
    if args.seed:
        seed(args.web)
    if args.shots:
        args.shots.mkdir(parents=True, exist_ok=True)
    errors: list[str] = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 1440, "height": 950})
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(args.web)
        page.get_by_title("반복 문제").click()

        # 3. CS/CX 관리자: 2026-03-01 탐지 → 미니 블렌더 후보 → 2026-03-02 확정
        actor(page, "3")
        page.get_by_label("탐지 기준일").fill("2026-03-01")
        page.get_by_role("button", name="탐지 실행").click()
        item = page.locator(".case-row").filter(has_text=PRODUCT).first
        expect(item).to_be_visible(timeout=30000)
        item.click()
        page.get_by_label("결정 기준일").fill("2026-03-02")
        page.get_by_label("결정 사유").fill("미니 블렌더 작동 불량 반복 확인")
        page.get_by_role("button", name="확정", exact=True).click()
        expect(page.locator(".panel-title").filter(has_text=PRODUCT).get_by_text("확정")).to_be_visible()

        # 4. 팀장: 고객 가치 2026-03-01
        actor(page, "1")
        page.get_by_role("button", name="고객 가치").click()
        page.get_by_label("가치 기준일").fill("2026-03-01")
        page.get_by_role("button", name="실행(팀장)").click()
        expect(page.get_by_text("value-v1", exact=False)).to_be_visible(timeout=60000)

        # 5. CS/CX 관리자: 영향 분석 2026-03-02(재구매 유지·상담 비용, 상품 반품률) → 제안 → 승인 요청
        page.locator(".intel-bar").get_by_role("button", name="반복 문제", exact=True).click()
        actor(page, "3")
        page.get_by_role("button", name="전체").click()
        page.locator(".case-row").filter(has_text=PRODUCT).first.click()
        page.get_by_label("영향 분석 기준일").fill("2026-03-02")
        page.locator("form").filter(has=page.get_by_label("영향 분석 기준일")).get_by_role("button", name="상담 비용").click()
        page.get_by_label("사업 영향 가설").fill("불량 의견 고객의 재구매 감소와 상담 비용 증가 가설")
        page.get_by_label("검증 지표").select_option("PRODUCT_RETURN_RATE")
        page.get_by_role("button", name="영향 분석 만들기").click()
        expect(page.get_by_text("의견 고객군")).to_be_visible()
        expect(page.get_by_text("노출 고객군", exact=False)).to_be_visible()
        page.get_by_role("button", name="제안 작성").click()
        for label, value in [("문제", "미니 블렌더 작동 불량 반복"), ("범위", PRODUCT), ("원인 가설", "모터 부품 로트 불량 가설"),
                             ("해결안", "입고 검사 강화와 로트 교체"), ("사업 영향 가설", "반품 감소와 재구매 유지 가설")]:
            page.get_by_role("textbox", name=label, exact=True).last.fill(value)
        page.get_by_label("제안 지표").last.select_option("PRODUCT_RETURN_RATE")
        page.get_by_role("button", name="제안 저장").click()
        page.get_by_role("button", name="승인 요청").click()
        expect(page.get_by_role("button", name="승인 요청됨", exact=True)).to_be_visible()

        # 7. 팀장: 승인 2026-04-05, 측정 2026-05-01부터 56일, 주 상품·보조 물류 → 보고서 → 상품 전달
        actor(page, "1")
        page.get_by_role("button", name="전체").click()
        page.locator(".case-row").filter(has_text=PRODUCT).first.click()
        page.locator(".case-row").filter(has_text="미니 블렌더 작동 불량 반복").first.click()
        page.get_by_text("승인·반려(팀장)").click()
        page.get_by_label("담당자").select_option("3")
        page.get_by_label("주 반영 대상").select_option("PRODUCT")
        page.locator(".stack-form").filter(has=page.get_by_label("주 반영 대상")).get_by_role("button", name="물류").click()
        page.get_by_label("승인 지표").select_option("PRODUCT_RETURN_RATE")
        page.get_by_label("기간").fill("56")
        page.get_by_label("승인 기준일").fill("2026-04-05")
        page.get_by_label("측정 시작일").fill("2026-05-01")
        page.get_by_label("승인 사유").fill("검토 완료")
        page.get_by_role("button", name="승인", exact=True).click()
        page.get_by_role("button", name="보고서").click()
        expect(page.get_by_text("8. 확인할 지표")).to_be_visible()
        expect(page.get_by_text("기준 기간 2026. 2. 8.~2026. 4. 5.", exact=False)).to_be_visible()
        expect(page.get_by_text("측정 기간 2026. 5. 1.~2026. 6. 26.", exact=False)).to_be_visible()
        expect(page.get_by_text("합성 데이터", exact=False).first).to_be_visible()
        if args.shots:
            page.screenshot(path=str(args.shots / "i1-report.png"), full_page=True)
        page.locator(".report-actions").get_by_role("button", name="상품", exact=False).click()
        page.get_by_role("button", name="전달", exact=True).click()
        expect(page.get_by_text("전달함으로 보냈습니다", exact=False)).to_be_visible()
        page.get_by_role("button", name="닫기").click()

        # 8. 담당(CS/CX 관리자): 과제 진행 중 → 측정 중 → 결과 기록 2026-07-31
        page.get_by_title("개선 과제").click()
        actor(page, "3")
        task = page.locator(".context-section").filter(has_text="미니 블렌더 작동 불량 반복").first
        expect(task).to_be_visible()
        task.get_by_role("button", name="진행 중").click()
        task = page.locator(".context-section").filter(has_text="미니 블렌더 작동 불량 반복").first
        task.get_by_role("button", name="측정 중").click()
        task = page.locator(".context-section").filter(has_text="미니 블렌더 작동 불량 반복").first
        task.get_by_label("결과 기준일", exact=False).fill("2026-07-31")
        task.get_by_label("외부 요인", exact=False).fill("계절 수요 변화")
        task.get_by_label("한계", exact=False).fill("합성 데이터, 전후 비교만")
        task.get_by_role("button", name="결과 기록").click()
        result = page.locator(".assist-transaction").filter(has_text="결과 보고").first
        expect(result.get_by_text("합성 데이터 시연 결과", exact=False)).to_be_visible(timeout=30000)
        expect(result.get_by_text("기준 2026. 2. 8.~2026. 4. 5.", exact=False)).to_be_visible()

        # 9. 계보: 결과 → 과제 → 제안 → Issue → 근거 → 원천 → 원천 레코드·주문
        lineage = result.locator(".lineage")
        expect(lineage).to_be_visible()
        expect(lineage.get_by_text(PRODUCT, exact=False).first).to_be_visible()
        expect(lineage.get_by_text("원천 레코드", exact=False)).to_be_visible()
        orders = lineage.locator("li").filter(has_text="주문").inner_text()
        if orders.rstrip().endswith("주문 -"):
            errors.append("계보에 주문이 없음: " + orders)
        if args.shots:
            page.screenshot(path=str(args.shots / "i1-outcome.png"), full_page=True)
        task.get_by_role("button", name="완료").click()
        browser.close()
    if errors:
        print("FAIL", errors)
        return 1
    print("PASS  세계 v1 I1: 탐지 2026-03-01 → 확정 → 고객 가치 → 영향 분석 → 제안·승인 요청 → 승인 2026-04-05 → 보고서·전달 → 과제 → 결과 2026-07-31 → 계보")
    return 0


if __name__ == "__main__":
    sys.exit(main())
