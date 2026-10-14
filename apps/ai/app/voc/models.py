"""CONTRACTS 9.2 `POST /ai/voc/observations` 입출력. 분류 값 목록은 Java가 요청마다 넘긴다."""

from __future__ import annotations

from pydantic import Field

from app.contracts.models import ContractModel


class TaxonomySubject(ContractModel):
    code: str = Field(min_length=1)
    name: str | None = None
    note: str | None = None
    attributes: list[str] = Field(min_length=1)
    attribute_guide: dict[str, str] = Field(default_factory=dict)


class Taxonomy(ContractModel):
    version: str = Field(min_length=1)
    subjects: list[TaxonomySubject] = Field(min_length=1)
    polarities: list[str] = Field(min_length=1)
    polarity_guide: dict[str, str] = Field(default_factory=dict)
    # CONTRACTS 10.3: 심각도 제안 값 목록. 제안은 Java가 올리기만 반영한다
    severities: list[str] = Field(default_factory=list)
    severity_guide: str | None = None

    def valid(self, subject_type: str, attribute: str, polarity: str) -> bool:
        return polarity in self.polarities and any(
            subject.code == subject_type and attribute in subject.attributes for subject in self.subjects)


class VocContext(ContractModel):
    cs_type: str | None = None
    # 원천 확장(10.3) 선택 맥락
    rating: int | None = None
    product_name: str | None = None
    return_reason_code: str | None = None


class VocRequest(ContractModel):
    source_id: int | None = None
    source_type: str = "SUPPORT_REQUEST"
    text: str = Field(min_length=1)
    context: VocContext = Field(default_factory=VocContext)
    taxonomy: Taxonomy
    max_observations: int = Field(default=10, ge=1, le=10)


class VocObservation(ContractModel):
    """구간은 코드 포인트 기준 [spanStart, spanEnd). 원문에서 quote를 찾지 못하면 둘 다 null이고 Java가 제외한다."""

    span_start: int | None
    span_end: int | None
    quote: str
    subject_type: str
    attribute: str
    polarity: str
    confidence: float | None = None
    severity: str | None = None


class VocResponse(ContractModel):
    provider: str
    model: str
    prompt_version: str
    taxonomy_version: str
    observations: list[VocObservation]
