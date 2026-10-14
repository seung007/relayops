"""반복 문제·개선 화면 브라우저 E2E (MVP 2~3 단계 3~5b 콘솔, 설계 v6 D53, 출력물 설계 S3~S7·5절).

수집 API로 새 상품·고객·후기를 넣고 팀장이 위험 표현 구간을 의견으로 추가한 뒤(사전 CRITICAL),
화면에서 탐지 → 확정 → 고객 가치 실행 → 영향 분석 → 제안 → 승인 요청 → 승인 → 보고서 → 전달 → 과제 진행 →
전달함 → 근거 자료 등록 → 검수 단계 변경 거절(기준값 없음) → 상담사는 고객 가치를 볼 수 없음을 확인한다.
세 스택과 콘솔 앱이 떠 있어야 한다. 실제 Gemini를 부르지 않는다.

실행: python scripts/e2e-improve-ui.py [--web http://localhost:3000] [--shots 폴더]
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

from playwright.sync_api import Page, expect, sync_playwright

RUN = format(int(time.time() * 1000), "x")
PRODUCT = f"시험 믹서 {RUN}"
TEXT = f"먹고 나서 배탈이 났어요 {RUN}"


def call(web: str, method: str, path: str, body: dict | None = None, actor: int = 1) -> dict:
    request = urllib.request.Request(f"{web}/backend{path}", data=None if body is None else json.dumps(body).encode(), method=method,
                                     headers={"Content-Type": "application/json", "X-Organization-Id": "1", "X-Actor-Id": str(actor)})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode())


def seed(web: str) -> None:
    written = (datetime.now(timezone.utc) - timedelta(days=2)).isoformat()
    ordered = (datetime.now(timezone.utc) - timedelta(days=4)).isoformat()
    call(web, "POST", "/console/cdp/ingestions", {
        "sourceSystem": "COMMERCE", "batchKey": f"imp-{RUN}",
        "products": [{"sku": f"MX-{RUN}", "name": PRODUCT, "category": "KITCHEN", "unitCost": 20000, "listPrice": 50000}],
        "customers": [{"sourceCustomerId": f"imp-c-{RUN}", "recordKind": "MEMBER", "displayName": "한시험", "email": f"imp-{RUN}@example.com"}],
        "orders": [{"sourceOrderId": f"imp-o-{RUN}", "sourceCustomerId": f"imp-c-{RUN}", "orderedAt": ordered,
                    "items": [{"sku": f"MX-{RUN}", "quantity": 1, "unitPrice": 50000}], "payment": {"amount": 50000}}],
        "reviews": [{"sourceReviewId": f"imp-r-{RUN}", "sourceOrderId": f"imp-o-{RUN}", "sku": f"MX-{RUN}", "sourceCustomerId": f"imp-c-{RUN}",
                     "rating": 1, "text": TEXT, "writtenAt": written}]})
    # 수집 응답에 원천 ID가 없어 원장에서 원문으로 찾는다(세 스택 E2E와 같은 방식, RELAYOPS_E2E_PSQL)
    psql = os.environ.get("RELAYOPS_E2E_PSQL", "docker exec relayops-postgres psql -U relayops -d relayops").split()
    out = subprocess.run([*psql, "-tAc", f"SELECT id FROM voc_sources WHERE original_text='{TEXT}'"], capture_output=True, text=True, timeout=30)
    source_id = int(out.stdout.strip().splitlines()[0]) if out.stdout.strip() else None
    if source_id is None:
        raise SystemExit("FAIL 준비: 후기 원천을 찾지 못함 " + out.stderr)
    call(web, "POST", f"/console/voc/sources/{source_id}/extractions")  # Local Baseline 분석(사람 추가는 분석 뒤에만)
    start = TEXT.index("배탈")
    try:
        add_observation(web, source_id, start)
    except urllib.error.HTTPError as error:  # Local Baseline이 같은 구간을 이미 뽑았으면 그 조각을 쓴다
        if error.code != 409:
            raise


def add_observation(web: str, source_id: int, start: int) -> None:
    call(web, "POST", f"/console/voc/sources/{source_id}/observations", {
        "spanStart": 0, "spanEnd": start + len("배탈이 났어요"), "subjectType": "PRODUCT", "attribute": "QUALITY", "polarity": "NEGATIVE",
        "reason": "E2E 위험 표현 의견"})


def actor(page: Page, value: str) -> None:
    page.get_by_label("작업자").select_option(value)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web", default="http://localhost:3000")
    parser.add_argument("--shots", type=Path)
    args = parser.parse_args()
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
        actor(page, "3")  # CS/CX 관리자: 탐지·확정
        page.get_by_role("button", name="탐지 실행").click()
        item = page.locator(".case-row").filter(has_text=PRODUCT)
        expect(item).to_be_visible(timeout=20000)
        expect(item.get_by_text("고위험")).to_be_visible()
        item.click()
        expect(page.get_by_text(TEXT[:8], exact=False).first).to_be_visible()
        page.get_by_label("결정 사유").fill("위험 표현 확인")
        page.get_by_role("button", name="확정", exact=True).click()
        expect(page.locator(".panel-title").filter(has_text=PRODUCT).get_by_text("확정")).to_be_visible()
        page.get_by_label("작업 의견 ISSUE", exact=False).fill("상품팀 회신: 로트 확인 중")
        page.get_by_label("받는 쪽 대신").first.select_option("PRODUCT")
        page.get_by_role("button", name="남기기").first.click()
        expect(page.get_by_text("상품 대신 기록", exact=False).first).to_be_visible()
        page.get_by_role("button", name="재계산").click()
        expect(page.get_by_text("재계산:", exact=False)).to_be_visible()

        actor(page, "1")  # 팀장: 고객 가치 실행
        page.get_by_role("button", name="고객 가치").click()
        page.get_by_role("button", name="실행(팀장)").click()
        expect(page.get_by_text("value-v1", exact=False)).to_be_visible(timeout=20000)

        page.locator(".intel-bar").get_by_role("button", name="반복 문제", exact=True).click()
        actor(page, "3")
        page.get_by_role("button", name="전체").click()
        page.locator(".case-row").filter(has_text=PRODUCT).first.click()
        page.get_by_label("사업 영향 가설").fill("불량 의견 고객의 재구매가 줄 수 있다는 가설")
        page.get_by_role("button", name="영향 분석 만들기").click()
        expect(page.get_by_text("의견 고객군")).to_be_visible()
        expect(page.get_by_text("불량률이 아닙니다", exact=False)).to_be_visible()
        page.get_by_role("button", name="AI 초안 만들기").click()
        expect(page.get_by_text("proposal-template-v1", exact=False)).to_be_visible(timeout=30000)
        page.get_by_role("button", name="제안 작성").click()
        for label, value in [("문제", "배탈 후기"), ("범위", PRODUCT), ("원인 가설", "원료 보관 가설"), ("해결안", "입고 검사 강화"),
                             ("사업 영향 가설", "재구매 유지 가설")]:
            page.get_by_role("textbox", name=label, exact=True).last.fill(value)
        page.get_by_role("button", name="제안 저장").click()
        page.get_by_role("button", name="승인 요청").click()
        expect(page.get_by_role("button", name="승인 요청됨", exact=True)).to_be_visible()

        actor(page, "1")  # 팀장: 승인
        page.get_by_role("button", name="전체").click()
        page.locator(".case-row").filter(has_text=PRODUCT).first.click()
        page.locator(".case-row").filter(has_text="배탈 후기").click()
        page.get_by_text("승인·반려(팀장)").click()
        page.get_by_label("승인 사유").fill("검토 완료")
        page.get_by_role("button", name="승인", exact=True).click()
        page.get_by_role("button", name="보고서").click()
        expect(page.get_by_text(f"[개선 보고서]", exact=False)).to_be_visible()
        expect(page.get_by_text("8. 확인할 지표")).to_be_visible()
        if args.shots:
            page.screenshot(path=str(args.shots / "report.png"), full_page=True)
        page.locator(".report-actions").get_by_role("button", name="상품", exact=False).click()
        page.get_by_role("button", name="전달", exact=True).click()
        expect(page.get_by_text("전달함으로 보냈습니다", exact=False)).to_be_visible()
        page.get_by_role("button", name="닫기").click()

        page.get_by_title("개선 과제").click()
        task = page.locator(".context-section").filter(has_text=PRODUCT).first
        expect(task).to_be_visible()
        task.get_by_role("button", name="진행 중").click()
        expect(page.locator(".context-section").filter(has_text=PRODUCT).first.get_by_text("진행 중").first).to_be_visible()
        page.get_by_role("button", name="보고서 전달함").click()
        expect(page.get_by_text("배탈 후기").first).to_be_visible()
        page.get_by_role("button", name="근거 자료").click()
        page.get_by_label("제목").fill(f"벤더 사례 {RUN}")
        page.get_by_label("URL").fill("https://example.com/case")
        page.get_by_label("주장 원문").fill("도입 뒤 재구매 83% 증가")
        page.get_by_label("적용 조건").fill("대형 몰")
        page.get_by_role("button", name="등록").click()
        expect(page.get_by_text(f"벤더 사례 {RUN}", exact=False)).to_be_visible()
        page.get_by_label("근거 유형").select_option("INTERNAL_METRIC")  # 내부 근거(단계 5b)
        page.get_by_label("제목").fill(f"반품률 {RUN}")
        page.get_by_label("지표 코드").fill("PRODUCT_RETURN_RATE")
        page.get_by_label("주장 원문").fill("지난달 반품 2건")
        page.get_by_role("button", name="등록").click()
        expect(page.get_by_text(f"내부 지표 · 반품률 {RUN}", exact=False)).to_be_visible()
        page.get_by_role("button", name="평가 후보").click()  # 사람 추가 조각이 있는 원천이 후보(D51)
        candidate = page.locator(".context-section").filter(has_text=RUN).filter(has_text="사람 추가")
        expect(candidate).to_be_visible(timeout=20000)
        candidate.get_by_role("button", name="승인", exact=True).click()
        expect(candidate).to_have_count(0)
        page.get_by_label("평가셋 이름").fill(f"e2e-{RUN}")
        page.get_by_role("button", name="평가셋 만들기").click()
        expect(page.get_by_text(f"e2e-{RUN} ·", exact=False)).to_be_visible()
        with page.expect_download() as download:
            page.locator(".inline-form").filter(has_text=f"e2e-{RUN}").get_by_role("button", name="내보내기").click()
        cases = json.loads(Path(download.value.path()).read_text(encoding="utf-8"))
        if not any(c["id"].startswith(f"e2e-{RUN}:") and RUN in c["messages"][0] for c in cases):
            errors.append("내보낸 평가셋에 이번 후보가 없음")
        page.get_by_role("button", name="검수 단계").click()
        page.get_by_label("단계 사유").fill("올림")
        page.get_by_role("button", name="단계 변경(팀장)").click()
        expect(page.locator(".error-bar")).to_contain_text("기준값")

        page.get_by_title("반복 문제").click()
        actor(page, "2")  # 상담사: Issue 읽기는 되고 고객 가치는 403
        expect(page.locator(".case-row").first).to_be_visible()
        page.get_by_role("button", name="고객 가치").click()
        expect(page.locator(".error-bar")).to_be_visible()
        browser.close()
    if errors:
        print("FAIL 페이지 오류", errors)
        return 1
    print(f"PASS  반복 문제·개선 화면: 탐지·확정·고객 가치·영향 분석·제안·승인 요청·승인·보고서·전달·과제·전달함·근거 자료(외부·내부)·평가 후보 승인·평가셋 내보내기·검수 단계 409·상담사 가치 차단 (run {RUN})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
