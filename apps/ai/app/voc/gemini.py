"""고객 의견 조각 Gemini Provider (CONTRACTS 9.2).

모델은 원문 인용(quote)과 분류만 낸다. 위치는 Python이 원문에서 quote를 찾아 계산하고(spans.locate),
분류 값 목록 검사와 저장 여부는 Java가 정한다. 호출 시간 제한은 Java의 60초보다 짧게 둔다.
"""

from __future__ import annotations

import os

from langchain_google_genai import ChatGoogleGenerativeAI
from pydantic import BaseModel, Field

from .models import VocObservation, VocRequest, VocResponse
from .spans import locate


class GeminiVocItem(BaseModel):
    quote: str = Field(description="원문에서 이어진 부분을 글자 그대로 복사한 인용")
    subject_type: str
    attribute: str
    polarity: str
    # 범위를 여기서 막으면 조각 하나 때문에 실행 전체가 형식 오류가 된다. 0~1 밖의 값은 Java가 비운다
    confidence: float | None = None


class GeminiVocDraft(BaseModel):
    observations: list[GeminiVocItem] = Field(default_factory=list)


class GeminiWholeLabel(BaseModel):
    has_opinion: bool
    subject_type: str | None = None
    attribute: str | None = None
    polarity: str | None = None
    confidence: float | None = None


class GeminiVocProvider:
    prompt_version = "voc-obs-v1"

    def __init__(self) -> None:
        api_key = os.getenv("GEMINI_API_KEY")
        if not api_key:
            raise RuntimeError("GEMINI_API_KEY is not configured")
        self.model_name = os.getenv("VOC_GEMINI_MODEL") or os.getenv("GEMINI_MODEL", "gemini-3.7-flash")
        # 한도 초과에도 반복 호출하는 라이브러리 기본 재시도를 끈다. 실패는 Java가 실행 기록에 남긴다.
        self.model = ChatGoogleGenerativeAI(
            model=self.model_name,
            google_api_key=api_key,
            temperature=0,
            max_retries=0,
            timeout=float(os.getenv("VOC_GEMINI_TIMEOUT_SECONDS", "50")),
        )

    def extract(self, request: VocRequest) -> VocResponse:
        if request.max_observations == 1:
            observations = self._whole(request)
        else:
            draft = self.model.with_structured_output(GeminiVocDraft).invoke(self.prompt(request))
            spans = locate(request.text, [item.quote for item in draft.observations])
            observations = [
                VocObservation(
                    span_start=None if span is None else span[0],
                    span_end=None if span is None else span[1],
                    quote=item.quote,
                    subject_type=item.subject_type,
                    attribute=item.attribute,
                    polarity=item.polarity,
                    confidence=item.confidence,
                )
                for item, span in zip(draft.observations, spans)
            ]
        return VocResponse(provider="gemini", model=self.model_name, prompt_version=self.prompt_version,
                           taxonomy_version=request.taxonomy.version, observations=observations)

    def _whole(self, request: VocRequest) -> list[VocObservation]:
        """가설 비교(DOMAIN 13절)의 "원문 전체를 하나로 분류". 구간은 글 전체다."""
        label = self.model.with_structured_output(GeminiWholeLabel).invoke(self.prompt(request, whole=True))
        if not label.has_opinion or not (label.subject_type and label.attribute and label.polarity):
            return []
        return [VocObservation(span_start=0, span_end=len(request.text), quote=request.text,
                               subject_type=label.subject_type, attribute=label.attribute,
                               polarity=label.polarity, confidence=label.confidence)]

    @staticmethod
    def prompt(request: VocRequest, whole: bool = False) -> str:
        taxonomy = request.taxonomy
        lines = []
        for item in taxonomy.subjects:
            header = f"- {item.code}" + (f" ({item.name})" if item.name else "") + (f": {item.note}" if item.note else "")
            lines.append(header)
            for attribute in item.attributes:
                guide = item.attribute_guide.get(attribute)
                lines.append(f"    - {attribute}" + (f": {guide}" if guide else ""))
        polarities = "\n".join(
            f"- {code}" + (f": {taxonomy.polarity_guide[code]}" if code in taxonomy.polarity_guide else "")
            for code in taxonomy.polarities)
        context = f"참고 문의 유형(분류 근거가 아님): {request.context.cs_type}\n" if request.context.cs_type else ""
        if whole:
            task = (
                "고객 글 전체를 하나의 의견으로 보고 가장 중요한 대상·속성·감정 신호 하나만 고른다. "
                "인사·주문번호뿐이라 의견이 없으면 has_opinion을 false로 한다."
            )
        else:
            task = (
                "고객 글에서 의견 조각을 찾는다. 의견 조각 하나는 대상 하나·속성 하나·감정 신호 하나다.\n"
                "- quote는 원문에서 이어진 부분을 글자 그대로 복사한다. 띄어쓰기·문장부호·이모지를 고치거나 요약·번역하지 마라.\n"
                "- 한 문장에 대상이나 감정 신호가 다른 의견이 섞여 있으면 나눈다. 같은 의견을 여러 개로 쪼개지 마라.\n"
                "- 단순 요청·질문도 평가가 없으면 NEUTRAL 의견이다. 인사·감사 인사만 있거나 주문번호뿐이면 빈 배열을 낸다.\n"
                f"- 최대 {request.max_observations}개.\n"
                "- 여러 메시지는 빈 줄로 이어져 있다. 의견이 메시지를 넘어 이어지면 quote에 빈 줄까지 그대로 포함한다."
            )
        return (
            "당신은 이커머스 고객 의견 분석 제안자다. 분류는 아래 목록의 코드만 쓴다.\n"
            f"{task}\n\n"
            f"대상(subject_type)과 속성(attribute) — 분류 값 목록 {taxonomy.version}:\n" + "\n".join(lines) + "\n\n"
            f"감정 신호(polarity):\n{polarities}\n\n"
            f"{context}"
            f"고객 글:\n<<<\n{request.text}\n>>>"
        )
