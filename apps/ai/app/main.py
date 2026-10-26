from __future__ import annotations

from functools import lru_cache

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse
from langchain_core.exceptions import OutputParserException
from pydantic import ValidationError

from app.analysis.checks import CheckFailure
from app.analysis.providers import build_provider
from app.contracts import AnalyzeRequest, AnalysisResponse, PolicySyncRequest
from app.retrieval import PolicyIndex
from app.voc import VocRequest, VocResponse, build_voc_provider
from app.voc.providers import VocProvider
from app.summary import SummaryRequest, SummaryResponse, build_summary_provider
from app.summary.rules import SummaryProvider
from app.improvement import ProposalDraftRequest, ProposalDraftResponse, build_draft_provider
from app.improvement.providers import DraftProvider
from app.workflow import AnalysisWorkflow
from app.cstype.contracts import ClassifyRequest, ClassifyResponse, TypeScore
from app.cstype.model import Bundle, input_hash, load_bundle, suggest

app = FastAPI(title="RelayOps AI", version="0.1.0")


@app.exception_handler(CheckFailure)
def invalid_ai_output(_: Request, failure: CheckFailure) -> JSONResponse:
    # CONTRACTS 4.2.1: 잘못된 분석을 정상 응답에 섞지 않는다. 고객 화면에 직접 노출하지 않는다.
    return JSONResponse(status_code=422, content=failure.body())


@lru_cache
def policy_index() -> PolicyIndex:
    return PolicyIndex()


def workflow(index: PolicyIndex = Depends(policy_index)) -> AnalysisWorkflow:
    try:
        return AnalysisWorkflow(build_provider(), index)
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail=str(exception)) from exception


@lru_cache
def cstype_bundle() -> Bundle:
    # 프로그램 시작 뒤 처음 쓸 때 한 번 읽는다. 해시가 안 맞으면 키워드 규칙으로 돌아가고 모든 제안을 기각으로 표시한다.
    return load_bundle()


@app.post("/ai/classify", response_model=ClassifyResponse, response_model_by_alias=True)
def classify(request: ClassifyRequest, bundle: Bundle = Depends(cstype_bundle)) -> ClassifyResponse:
    """설계서 5부 3장 "첫 구현". 상담 유형 제안만 한다. 기각이어도 200이며, 처리 경로·권한·자동 발송은 Java 규칙 그대로다."""
    result = suggest(bundle, request.texts, request.allowed_model_versions, request.taxonomy_version, request.deadline)
    return ClassifyResponse(
        request_id=request.request_id, suggested_type=result.suggested_type,
        scores=[TypeScore(type=label, score=score) for label, score in result.scores], rejected=result.rejected,
        reason=result.reason, model_version=result.model_version,
        input_hash=input_hash(request.source_id, request.source_revision, request.input_cutoff, request.texts),
        elapsed_ms=result.elapsed_ms)


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.put("/ai/policies")
def replace_policies(request: PolicySyncRequest, index: PolicyIndex = Depends(policy_index)) -> dict[str, int | str]:
    count = index.replace_all(request.organization_id, request.index_version, request.policies)
    return {"indexVersion": request.index_version, "count": count}


@app.delete("/ai/policies/{organization_id}/{policy_id}")
def delete_policy(organization_id: str, policy_id: int, index: PolicyIndex = Depends(policy_index)) -> dict[str, int]:
    return {"deleted": index.delete(organization_id, policy_id)}


@app.post("/ai/analyze", response_model=AnalysisResponse, response_model_by_alias=True)
def analyze(request: AnalyzeRequest, service: AnalysisWorkflow = Depends(workflow)) -> AnalysisResponse:
    try:
        return service.invoke(request)
    except CheckFailure:
        raise
    except Exception as exception:  # Provider 장애·timeout은 답변 오류와 구분한다
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception


def voc_provider() -> VocProvider:
    try:
        return build_voc_provider()
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception


@app.post("/ai/voc/observations", response_model=VocResponse, response_model_by_alias=True)
def voc_observations(request: VocRequest, provider: VocProvider = Depends(voc_provider)) -> VocResponse | JSONResponse:
    """CONTRACTS 9.2. Python은 형식만 본다. 원문 구간·분류 값 검사와 저장 여부는 Java가 정한다."""
    try:
        result = provider.extract(request)
    except (ValidationError, OutputParserException) as error:  # 모델 출력이 형식에 맞지 않음 → 422
        return JSONResponse(status_code=422, content={"error": {
            "code": "INVALID_AI_OUTPUT", "stage": "SCHEMA", "details": {"message": str(error)[:300]}}})
    except Exception as exception:  # Provider 장애·시간 초과는 형식 오류와 구분한다
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception
    if len(result.observations) > request.max_observations:
        return JSONResponse(status_code=422, content={"error": {
            "code": "INVALID_AI_OUTPUT", "stage": "SCHEMA",
            "details": {"observations": len(result.observations), "maxObservations": request.max_observations}}})
    return result


def summary_provider() -> SummaryProvider:
    try:
        return build_summary_provider()
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception


@app.post("/ai/customers/summary", response_model=SummaryResponse, response_model_by_alias=True)
def customer_summary(request: SummaryRequest, provider: SummaryProvider = Depends(summary_provider)) -> SummaryResponse | JSONResponse:
    """CONTRACTS 10.3·10.7. 인용 범위 검사와 저장 여부는 Java가 정한다."""
    try:
        return provider.summarize(request)
    except (ValidationError, OutputParserException) as error:  # 모델 출력이 형식(칸·줄 수·빈 문장)에 맞지 않음 → 422
        return JSONResponse(status_code=422, content={"error": {
            "code": "INVALID_AI_OUTPUT", "stage": "SCHEMA", "details": {"message": str(error)[:300]}}})
    except Exception as exception:
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception


def draft_provider() -> DraftProvider:
    try:
        return build_draft_provider()
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception


@app.post("/ai/improvements/proposals", response_model=ProposalDraftResponse, response_model_by_alias=True)
def improvement_proposal_draft(request: ProposalDraftRequest,
                               provider: DraftProvider = Depends(draft_provider)) -> ProposalDraftResponse | JSONResponse:
    """CONTRACTS 10.3. 형식 오류 422, 장애 503. 인용 범위·코드 검사와 저장 여부는 Java가 정한다(D42)."""
    try:
        return provider.draft(request)
    except (ValidationError, OutputParserException) as error:
        return JSONResponse(status_code=422, content={"error": {
            "code": "INVALID_AI_OUTPUT", "stage": "SCHEMA", "details": {"message": str(error)[:300]}}})
    except Exception as exception:
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception
