from __future__ import annotations

import time
from functools import lru_cache

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse
from langchain_core.exceptions import OutputParserException
from pydantic import ValidationError

from app import observability
from app.analysis.checks import CheckFailure
from app.analysis.providers import build_provider
from app.contracts import (AnalyzeRequest, AnalysisResponse, PolicyGenerationRequest, PolicyGenerationResponse, PolicySearchHit, PolicySearchRequest,
                           PolicySearchResponse, PolicySyncRequest)
from app.retrieval import GenerationConflict, GenerationUnavailable, PolicyIndex
from app.security import ServiceCaller, require_service_caller
from app.voc import VocRequest, VocResponse, build_voc_provider
from app.voc.providers import VocProvider
from app.summary import SummaryRequest, SummaryResponse, build_summary_provider
from app.summary.rules import SummaryProvider
from app.improvement import ProposalDraftRequest, ProposalDraftResponse, build_draft_provider
from app.improvement.providers import DraftProvider
from app.workflow import AnalysisWorkflow
from app.cstype.contracts import ClassifyRequest, ClassifyResponse, TypeScore
from app.cstype.model import Bundle, evaluation_summary, input_hash, load_bundle, suggest

app = FastAPI(title="RelayOps AI", version="0.1.0")
# 관측(R5): 지표는 별도 내부 포트, 접근 로그는 한 줄 JSON, Java가 보낸 traceparent를 이어 Zipkin에 보고(환경 변수가 있을 때만)
app.add_middleware(observability.ObservabilityMiddleware)
observability.start()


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
    bundle = load_bundle()
    observability.model_loaded(bundle.version, bundle.model is not None)
    return bundle


@app.post("/ai/classify", response_model=ClassifyResponse, response_model_by_alias=True)
def classify(request: ClassifyRequest, bundle: Bundle = Depends(cstype_bundle)) -> ClassifyResponse:
    """설계서 5부 3장 "첫 구현". 상담 유형 제안만 한다. 기각이어도 200이며, 처리 경로·권한·자동 발송은 Java 규칙 그대로다."""
    started = time.perf_counter()
    result = suggest(bundle, request.texts, request.allowed_model_versions, request.taxonomy_version, request.deadline)
    observability.INFERENCE_SECONDS.labels(task="cstype").observe(time.perf_counter() - started)
    observability.INFERENCES.labels(task="cstype", result="rejected" if result.rejected else "suggested", model_version=bundle.version).inc()
    return ClassifyResponse(
        request_id=request.request_id, suggested_type=result.suggested_type,
        scores=[TypeScore(type=label, score=score) for label, score in result.scores], rejected=result.rejected,
        reason=result.reason, model_version=result.model_version,
        input_hash=input_hash(request.source_id, request.source_revision, request.input_cutoff, request.texts),
        elapsed_ms=result.elapsed_ms)


@app.get("/ai/cstype/evaluation")
def cstype_evaluation(caller: ServiceCaller = Depends(require_service_caller), bundle: Bundle = Depends(cstype_bundle)) -> dict[str, object]:
    """사용 중 상담 유형 모델의 저장된 합성 평가 요약. 묶음이 안 실렸으면 404(규칙 판에는 평가 요약이 없음)."""
    summary = evaluation_summary()
    if bundle.model is None or summary is None or summary["modelVersion"] != bundle.version:
        raise HTTPException(status_code=404, detail={"error": {"code": "NO_EVALUATION"}})
    return summary


@app.get("/health")
def health() -> dict[str, object]:
    """상태 확인. 상담 유형 모델 묶음이 manifest·해시 검사를 통과해 실렸는지도 알린다(실패면 규칙 판으로 돌아간 이유). 비밀값은 없다."""
    bundle = cstype_bundle()
    return {"status": "ok", "cstypeModel": {"version": bundle.version, "loaded": bundle.model is not None, "problem": bundle.problem}}


@app.put("/ai/policies")
def replace_policies(request: PolicySyncRequest, index: PolicyIndex = Depends(policy_index)) -> dict[str, int | str]:
    count = index.replace_all(request.organization_id, request.index_version, request.policies)
    return {"indexVersion": request.index_version, "count": count}


@app.put("/ai/policy-generations/{organization_id}/{generation_id}", response_model=PolicyGenerationResponse, response_model_by_alias=True)
def build_policy_generation(organization_id: str, generation_id: str, request: PolicyGenerationRequest,
                            caller: ServiceCaller = Depends(require_service_caller),
                            index: PolicyIndex = Depends(policy_index)) -> PolicyGenerationResponse:
    """판 하나를 격리해 만들고 검사한다(부록 B-8 "정책 색인 판 첫 구현"). 사용 중 판 전환은 Java 포인터만 정한다."""
    if not caller.allows(organization_id):
        raise HTTPException(status_code=403, detail={"error": {"code": "ORGANIZATION_NOT_ALLOWED"}})
    try:
        built = index.build_generation(organization_id, generation_id, request.manifest_digest, request.expected_document_count, request.policies)
    except GenerationConflict:
        raise HTTPException(status_code=409, detail={"error": {"code": "GENERATION_DIGEST_CONFLICT"}})
    return PolicyGenerationResponse(organization_id=built.organization_id, generation_id=built.generation_id, status=built.status,
                                    document_count=built.document_count, failure_code=built.failure_code)


@app.post("/ai/policy-search", response_model=PolicySearchResponse, response_model_by_alias=True)
def policy_search(request: PolicySearchRequest, caller: ServiceCaller = Depends(require_service_caller),
                  index: PolicyIndex = Depends(policy_index)) -> PolicySearchResponse:
    """판 지정 검색과 관련성 판단(부록 B-8 "정책 내용 검증 첫 구현"). 기각한 조각은 근거에 넣지 않고 수만 알린다."""
    if not caller.allows(request.organization_id):
        observability.POLICY_SEARCHES.labels(result="ORGANIZATION_NOT_ALLOWED").inc()
        raise HTTPException(status_code=403, detail={"error": {"code": "ORGANIZATION_NOT_ALLOWED"}})
    started = time.perf_counter()
    try:
        relevant, rejected = index.judged_search(request.organization_id, request.generation_id, request.query, request.limit)
    except GenerationUnavailable:
        observability.POLICY_SEARCHES.labels(result="INDEX_GENERATION_UNAVAILABLE").inc()
        raise HTTPException(status_code=409, detail={"error": {"code": "INDEX_GENERATION_UNAVAILABLE"}})
    finally:
        observability.POLICY_SEARCH_SECONDS.observe(time.perf_counter() - started)
    observability.POLICY_SEARCHES.labels(result="EVIDENCE" if relevant else "NO_EVIDENCE").inc()
    return PolicySearchResponse(
        generation_id=request.generation_id,
        evidence=[PolicySearchHit(policy_id=h.evidence.policy_id, policy_version_id=h.evidence.policy_version_id, version=h.evidence.version,
                                  generation_id=h.generation_id, source_ref=h.evidence.source_ref, chunk_number=h.chunk_number, span_start=h.span_start,
                                  span_end=h.span_end, chunk_sha256=h.chunk_sha256, coverage=h.coverage, excerpt=h.evidence.excerpt) for h in relevant],
        rejected_count=len(rejected), rejected_reason="LOW_TERM_COVERAGE" if rejected else None)


@app.delete("/ai/policies/{organization_id}/{policy_id}")
def delete_policy(organization_id: str, policy_id: int, index: PolicyIndex = Depends(policy_index)) -> dict[str, int]:
    return {"deleted": index.delete(organization_id, policy_id)}


@app.post("/ai/analyze", response_model=AnalysisResponse, response_model_by_alias=True)
def analyze(request: AnalyzeRequest, service: AnalysisWorkflow = Depends(workflow)) -> AnalysisResponse:
    try:
        return service.invoke(request)
    except CheckFailure:
        raise
    except GenerationUnavailable:  # 지정한 판이 없거나 READY가 아니면 다른 판으로 몰래 돌아가지 않는다
        raise HTTPException(status_code=409, detail={"error": {"code": "INDEX_GENERATION_UNAVAILABLE"}})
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
