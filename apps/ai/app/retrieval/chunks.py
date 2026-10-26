"""정책 본문 조각(설계서 부록 B-8 "정책 내용 검증 첫 구현"). 빈 줄 기준 문단으로 나누고 문단 중간은 자르지 않는다.
위치는 유니코드 글자 단위 [시작, 끝)이고 Java는 같은 위치를 글자 단위로 다시 잘라 sha256을 대조한다."""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass

SEPARATOR = re.compile(r"\n[ \t]*\n\s*")


@dataclass(frozen=True)
class Chunk:
    number: int
    start: int
    end: int
    text: str
    sha256: str


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def split(body: str) -> list[Chunk]:
    chunks: list[Chunk] = []
    position = 0
    for piece_end, next_start in [(m.start(), m.end()) for m in SEPARATOR.finditer(body)] + [(len(body), len(body))]:
        raw = body[position:piece_end]
        stripped_left = len(raw) - len(raw.lstrip())
        text = raw.strip()
        if text:
            start = position + stripped_left
            chunks.append(Chunk(len(chunks) + 1, start, start + len(text), text, sha256(text)))
        position = next_start
    return chunks


def consistent(body: str, chunks: list[Chunk]) -> bool:
    """조각을 원문 위치로 다시 잘랐을 때 같은 글이고, 공백이 아닌 글자를 하나도 빠뜨리지 않았는가."""
    if any(body[c.start:c.end] != c.text or sha256(c.text) != c.sha256 for c in chunks):
        return False
    covered = "".join(c.text for c in chunks)
    return re.sub(r"\s", "", covered) == re.sub(r"\s", "", body)
