"""CONTRACTS 10.3 개선 제안 초안 요청·응답. 인용 범위·코드 검사와 저장 여부는 Java가 정한다(D42)."""

from __future__ import annotations

from pydantic import Field

from app.contracts.models import ContractModel


class DraftWindow(ContractModel):
    from_: str = Field(alias="from")
    to: str


class DraftIssue(ContractModel):
    subject_type: str
    attribute: str
    product_name: str | None = None
    title: str
    source_count: int
    customer_count: int
    window: DraftWindow | None = None
    source_breakdown: dict[str, int] = Field(default_factory=dict)
    severity_max: str | None = None


class DraftExcerpt(ContractModel):
    observation_id: int
    quote: str
    source_type: str


class DraftGroup(ContractModel):
    count: int = 0
    segment_shares: dict[str, float] = Field(default_factory=dict)
    observed_value_sum: int | None = None


class DraftImpact(ContractModel):
    complainants: DraftGroup = Field(default_factory=DraftGroup)
    exposed: DraftGroup = Field(default_factory=DraftGroup)


class DraftEvidence(ContractModel):
    id: int
    type: str
    title: str
    claim: str


class DraftMetric(ContractModel):
    code: str
    name: str
    definition: str


class ProposalDraftRequest(ContractModel):
    issue: DraftIssue
    excerpts: list[DraftExcerpt] = Field(default_factory=list, max_length=20)
    impact: DraftImpact = Field(default_factory=DraftImpact)
    evidence: list[DraftEvidence] = Field(default_factory=list)
    ltv_drivers: list[str] = Field(default_factory=list)
    metrics: list[DraftMetric] = Field(default_factory=list)


class ProposalDraftResponse(ContractModel):
    provider: str
    model: str
    prompt_version: str
    problem: str
    scope: str
    root_cause_hypothesis: str
    proposed_action: str
    ltv_drivers: list[str]
    business_impact_hypothesis: str
    metric_code: str
    cited_observation_ids: list[int]
    cited_evidence_ids: list[int] = Field(default_factory=list)
