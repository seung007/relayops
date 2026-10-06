"""고객 의견 조각 Local Baseline (`voc-rules-v1`).

키 없이 같은 입력에 늘 같은 결과를 내는 비교 기준선이다. 실제 LLM 품질을 대신하지 않는다.
1. 메시지·문장·대조 연결어미(는데·지만 등)에서 글을 마디로 나눈다.
2. 평가가 없는 도입 마디("배송 조회를 눌러봤는데")는 다음 마디에 붙인다. 메시지 경계를 넘을 수 있다.
3. 마디마다 대상·속성 규칙과 감정 신호 규칙을 적용한다.
4. 대상이 없는 마디("벌써 열흘째예요")는 같은 메시지의 앞 의견에 붙이고, 바로 이어진 같은 분류 마디는 하나로 합친다.
구간은 원문 위치에서 바로 자르므로 quote가 늘 원문과 같다.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Callable

from .models import VocObservation, VocRequest, VocResponse

# 순서가 우선순위다. 구체적인 규칙(반품비)이 일반 규칙(반품)보다 앞선다.
SUBJECT_RULES: list[tuple[str, str, re.Pattern[str]]] = [
    (subject, attribute, re.compile(pattern)) for subject, attribute, pattern in [
        ("POLICY", "SHIPPING_FEE", r"배송비|반품비|택배비|왕복\s?배송"),
        ("POLICY", "REFUND", r"환불|환급"),
        ("POLICY", "RETURN_EXCHANGE", r"반품|교환"),
        ("ORDER", "CANCELLATION", r"취소"),
        ("ORDER", "PAYMENT", r"결제|카드|이중\s?청구"),
        ("ORDER", "ORDER_CHANGE", r"주소|배송지|옵션\s?변경|주문\s?변경|바꾸고\s?싶"),
        ("SERVICE", "REPEAT_EXPLANATION", r"몇\s?번이나|또\s?처음부터|같은\s?(말|설명)|계속\s?설명|다시\s?설명"),
        ("SERVICE", "ACCURACY", r"안내\s?받|안내가\s?(틀|다르|잘못)|잘못\s?안내|말이\s?다르|안내해\s?주신"),
        ("SERVICE", "RESPONSE_TIME", r"답변|답장|답해|연락이\s?없|응답"),
        ("SERVICE", "ATTITUDE", r"친절|상담\s?해\s?주신|응대|태도"),
        ("DELIVERY", "TRACKING", r"송장|조회|배송\s?추적"),
        ("DELIVERY", "WRONG_ITEM", r"다른\s?(상품|제품|색|색상|물건)|잘못\s?(왔|온|배송)|오배송"),
        ("DELIVERY", "MISSING_ITEM", r"빠져|누락|하나가\s?(없|안)|구성품"),
        ("PACKAGING", "EXCESS", r"과대\s?포장|(박스|상자|포장)[가-힣\s]{0,10}(너무\s?(크|커)|크게|과하)"),
        ("PACKAGING", "DAMAGE", r"(포장|박스|상자|택배)[가-힣\s]{0,10}(터|찢|젖|찌그러|파손|뜯|구겨|샜|새서)"),
        ("PRODUCT", "DEFECT", r"불량|고장|안\s?켜|작동[이을]?\s?안|깨져|깨졌|금이\s?가|하자|망가"),
        ("PRODUCT", "DESCRIPTION_MISMATCH", r"사진(이랑|과|하고)|설명(이랑|과|하고)|색이\s?달|상세\s?페이지"),
        ("PRODUCT", "SIZE_FIT", r"사이즈|치수|작아요|커요|작네|크네|핏"),
        ("PRODUCT", "PRICE", r"가격|비싸|저렴|가성비"),
        ("PRODUCT", "QUALITY", r"맛|품질|퀄리티|재질|냄새|성능|신선|식감"),
        ("DELIVERY", "DELAY", r"배송|도착|안\s?왔|안\s?와|늦게\s?(왔|와)"),
    ]
]

NEGATED_NEGATIVE = re.compile(r"(나쁘|느리|문제[가는]?\s?있)[가-힣]*지\s?(는\s?)?않")  # 나쁘지 않아요 → 긍정
NEGATED_POSITIVE = re.compile(
    r"(좋|괜찮|맛있|만족스럽|빠르|친절하)[가-힣]*지\s?(는\s?)?(않|못)|안\s?(좋|괜찮|맛있|빠르)|마음에\s?안\s?들")  # 좋지 않아요 → 부정
NEGATIVE = re.compile(
    r"늦|안\s?왔|안\s?와|아직|터져|터졌|찢|젖|찌그러|깨져|깨졌|파손|불량|고장|안\s?켜|달라|다르|다른\s?(상품|색)|비싸|별로"
    r"|실망|짜증|최악|빠져|누락|잘못|불친절|실패|안\s?돼|안\s?되|안\s?보|말이\s?안|너무\s?(크|커|작)|작아|커요|두\s?번"
    r"|몇\s?번이나|또\s?처음|왜|한참|모르겠|필요가\s?있나")
POSITIVE = re.compile(r"좋|맛있|빠르|빨리|빨라|빨랐|만족|감사|친절|최고|훌륭|괜찮|예뻐|예쁘|저렴|신선|마음에\s?들|딱\s?맞|멀쩡")

SENTENCE_END = re.compile(r"(?<=[.!?。])\s+|\n+")
CONNECTIVE = re.compile(r"(?:는데|은데|인데|던데|지만)(?:요)?,?\s+")
LEAD_IN_END = re.compile(r"(?:는데|은데|인데|던데|지만)(?:요)?,?$")
MESSAGE_BREAK = "\n\n"


@dataclass
class Clause:
    start: int
    end: int
    message: int
    labels: tuple[str, str, str] | None = None


def polarity(text: str) -> str | None:
    if NEGATED_NEGATIVE.search(text):
        return "POSITIVE"
    if NEGATED_POSITIVE.search(text):
        return "NEGATIVE"
    negative = [match.end() for match in NEGATIVE.finditer(text)]
    positive = [match.end() for match in POSITIVE.finditer(text) if not text[:match.start()].endswith("불")]
    if not negative and not positive:
        return None
    # 한국어는 서술어가 뒤에 오므로 마지막 신호를 따른다
    return "NEGATIVE" if max(negative, default=-1) > max(positive, default=-1) else "POSITIVE"


def subject(text: str) -> tuple[str, str] | None:
    for code, attribute, pattern in SUBJECT_RULES:
        if pattern.search(text):
            return code, attribute
    return None


def clauses(text: str) -> list[Clause]:
    found: list[Clause] = []
    message = 0
    position = 0
    for block in text.split(MESSAGE_BREAK):
        for sentence_start, sentence_end in _pieces(block, SENTENCE_END):
            sentence = block[sentence_start:sentence_end]
            for clause_start, clause_end in _pieces(sentence, CONNECTIVE, keep_separator=True):
                start = position + sentence_start + clause_start
                end = position + sentence_start + clause_end
                start, end = _trim(text, start, end)
                if start < end:
                    found.append(Clause(start, end, message))
        position += len(block) + len(MESSAGE_BREAK)
        message += 1
    return found


def _pieces(text: str, separator: re.Pattern[str], keep_separator: bool = False) -> list[tuple[int, int]]:
    pieces: list[tuple[int, int]] = []
    start = 0
    for match in separator.finditer(text):
        cut = match.end() if keep_separator else match.start()
        pieces.append((start, cut))
        start = match.end()
    pieces.append((start, len(text)))
    return pieces


def _trim(text: str, start: int, end: int) -> tuple[int, int]:
    while start < end and (text[start].isspace() or text[start] in ","):
        start += 1
    while end > start and (text[end - 1].isspace() or text[end - 1] in ","):
        end -= 1
    return start, end


Labels = tuple[str, str, str]


def extract(text: str, valid: Callable[[str, str, str], bool], limit: int) -> list[tuple[int, int, Labels]]:
    merged: list[Clause] = []
    pending: Clause | None = None
    for clause in clauses(text):
        if pending is not None:
            clause = Clause(pending.start, clause.end, clause.message)
            pending = None
        body = text[clause.start:clause.end]
        if LEAD_IN_END.search(body) and polarity(body) is None:
            pending = clause  # 평가 없는 도입 마디는 다음 마디와 한 의견으로 본다
            continue
        merged.append(clause)
    if pending is not None:
        merged.append(pending)

    observations: list[Clause] = []
    for clause in merged:
        body = text[clause.start:clause.end]
        found = subject(body)
        if found is None:
            previous = observations[-1] if observations else None
            if previous is not None and previous.message == clause.message:
                previous.end = clause.end  # 대상 없는 꼬리 마디는 앞 의견의 일부다
            continue
        labels = (found[0], found[1], polarity(body) or "NEUTRAL")
        if not valid(*labels):
            continue
        previous = observations[-1] if observations else None
        if previous is not None and previous.labels == labels and previous.message == clause.message:
            previous.end = clause.end
            continue
        observations.append(Clause(clause.start, clause.end, clause.message, labels))

    result = [(item.start, item.end, item.labels) for item in observations if item.labels is not None]
    if limit == 1 and result:
        # 가설 비교용 "원문 전체를 하나로 분류": 첫 의견의 분류를 글 전체에 붙인다
        return [(0, len(text), result[0][2])]
    return result[:limit]


class LocalVocBaseline:
    provider = "local-baseline"
    model_name = "voc-rules-v1"
    prompt_version = "voc-obs-v1"

    def extract(self, request: VocRequest) -> VocResponse:
        text = request.text
        found = extract(text, request.taxonomy.valid, request.max_observations)
        return VocResponse(
            provider=self.provider,
            model=self.model_name,
            prompt_version=self.prompt_version,
            taxonomy_version=request.taxonomy.version,
            observations=[
                VocObservation(span_start=start, span_end=end, quote=text[start:end], subject_type=labels[0],
                               attribute=labels[1], polarity=labels[2], confidence=0.5)
                for start, end, labels in found
            ],
        )
