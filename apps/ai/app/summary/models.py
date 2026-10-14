"""CONTRACTS 10.3 `POST /ai/customers/summary`. 입력에 고객 가치·세그먼트·VIP 기준 충족을 넣지 않는다(원칙 7)."""

from __future__ import annotations

from pydantic import Field

from app.contracts.models import ContractModel


class SummaryCase(ContractModel):
    case_id: int
    closed_at: str | None = None
    summary: str | None = None
    resolution: str | None = None


class SummaryObservation(ContractModel):
    source_id: int
    source_type: str
    quote: str
    subject: str
    attribute: str
    sentiment: str


class SummaryRequest(ContractModel):
    customer_ref: str
    as_of: str
    cases: list[SummaryCase] = Field(default_factory=list, max_length=20)
    observations: list[SummaryObservation] = Field(default_factory=list, max_length=60)


class SummaryLine(ContractModel):
    text: str = Field(min_length=1)
    citations: list[str]


class SummaryResponse(ContractModel):
    provider: str
    model: str
    prompt_version: str
    situation: list[SummaryLine] = Field(max_length=5)
    needs: list[SummaryLine] = Field(max_length=5)
    problems: list[SummaryLine] = Field(max_length=5)
    actions: list[SummaryLine] = Field(max_length=5)
    outcomes: list[SummaryLine] = Field(max_length=5)
