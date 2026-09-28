from __future__ import annotations

from functools import lru_cache

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse

from app.analysis.checks import CheckFailure
from app.analysis.providers import build_provider
from app.contracts import AnalyzeRequest, AnalysisResponse, PolicySyncRequest
from app.retrieval import PolicyIndex
from app.workflow import AnalysisWorkflow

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


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.put("/ai/policies")
def replace_policies(request: PolicySyncRequest, index: PolicyIndex = Depends(policy_index)) -> dict[str, int | str]:
    count = index.replace_all(request.index_version, request.policies)
    return {"indexVersion": request.index_version, "count": count}


@app.delete("/ai/policies/{policy_id}")
def delete_policy(policy_id: int, index: PolicyIndex = Depends(policy_index)) -> dict[str, int]:
    return {"deleted": index.delete(policy_id)}


@app.post("/ai/analyze", response_model=AnalysisResponse, response_model_by_alias=True)
def analyze(request: AnalyzeRequest, service: AnalysisWorkflow = Depends(workflow)) -> AnalysisResponse:
    try:
        return service.invoke(request)
    except CheckFailure:
        raise
    except Exception as exception:  # Provider 장애·timeout은 답변 오류와 구분한다
        raise HTTPException(status_code=503, detail={"error": {"code": "PROVIDER_FAILURE"}}) from exception
