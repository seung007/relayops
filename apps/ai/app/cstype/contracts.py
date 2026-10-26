"""POST /ai/classify 요청·응답(설계서 5부 3장 "첫 구현"). 이름은 JSON에서 camelCase."""

from __future__ import annotations

from datetime import datetime

from pydantic import Field

from app.contracts.models import ContractModel


class ClassifyRequest(ContractModel):
    request_id: str = Field(min_length=1, max_length=100)
    organization_id: str = Field(min_length=1, max_length=40)
    source_id: str = Field(min_length=1, max_length=100)
    source_revision: int = Field(ge=0)
    texts: list[str] = Field(min_length=1, max_length=3)
    input_cutoff: str = Field(min_length=1, max_length=60)
    taxonomy_version: str
    allowed_model_versions: list[str] = Field(min_length=1)
    deadline: datetime | None = None


class TypeScore(ContractModel):
    type: str
    score: float


class ClassifyResponse(ContractModel):
    request_id: str
    suggested_type: str
    scores: list[TypeScore]
    rejected: bool
    reason: str | None
    model_version: str
    input_hash: str
    elapsed_ms: float
