"""모델이 낸 원문 인용(quote)을 원문에서 찾아 구간을 계산한다 (CONTRACTS 9.2).

모델에게 숫자 위치를 세게 하지 않는다. Python 문자열 색인은 유니코드 코드 포인트 단위라서 Java 계약과 같은 기준이다.
원문과 quote는 고치지 않는다. 같은 문장이 여러 번 나오면 왼쪽부터 아직 쓰지 않은 위치를 쓰고,
모두 썼으면 가장 왼쪽 위치를 다시 쓴다(완전히 같은 제안은 Java가 중복으로 제외한다).
"""

from __future__ import annotations


def occurrences(text: str, quote: str) -> list[int]:
    found: list[int] = []
    if not quote:
        return found
    start = text.find(quote)
    while start != -1:
        found.append(start)
        start = text.find(quote, start + 1)
    return found


def locate(text: str, quotes: list[str]) -> list[tuple[int, int] | None]:
    used: set[tuple[int, int]] = set()
    spans: list[tuple[int, int] | None] = []
    for quote in quotes:
        starts = occurrences(text, quote)
        if not starts:
            spans.append(None)
            continue
        candidates = [(start, start + len(quote)) for start in starts]
        span = next((candidate for candidate in candidates if candidate not in used), candidates[0])
        used.add(span)
        spans.append(span)
    return spans
