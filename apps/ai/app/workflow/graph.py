from __future__ import annotations

from typing import TypedDict

from langgraph.graph import END, START, StateGraph
from pydantic import ValidationError

from app.analysis.checks import CheckFailure, check
from app.analysis.providers.base import AnalysisProvider
from app.contracts.models import AnalyzeRequest, AnalysisResponse, Evidence
from app.retrieval.policy_index import PolicyIndex


class WorkflowState(TypedDict, total=False):
    request: AnalyzeRequest
    query: str
    intent_hint: str
    evidence: list[Evidence]
    retrieval_attempts: int
    result: AnalysisResponse


class AnalysisWorkflow:
    def __init__(self, provider: AnalysisProvider, policy_index: PolicyIndex) -> None:
        self.provider = provider
        self.policy_index = policy_index
        builder = StateGraph(WorkflowState)
        builder.add_node("classify", self._classify)
        builder.add_node("retrieve", self._retrieve)
        builder.add_node("grade_evidence", self._grade_evidence)
        builder.add_node("rewrite_query", self._rewrite_query)
        builder.add_node("analyze", self._analyze)
        builder.add_edge(START, "classify")
        builder.add_edge("classify", "retrieve")
        builder.add_edge("retrieve", "grade_evidence")
        builder.add_conditional_edges(
            "grade_evidence",
            self._next_after_grade,
            {"rewrite": "rewrite_query", "analyze": "analyze"},
        )
        builder.add_edge("rewrite_query", "retrieve")
        builder.add_edge("analyze", END)
        self.graph = builder.compile()

    def invoke(self, request: AnalyzeRequest) -> AnalysisResponse:
        state = self.graph.invoke({"request": request, "retrieval_attempts": 0})
        return state["result"]

    @staticmethod
    def _classify(state: WorkflowState) -> dict:
        request = state["request"]
        text = " ".join(message.body for message in request.messages if message.sender_type == "CUSTOMER")
        hint = "ORDER_CANCELLATION" if any(word in text for word in ("취소", "없던 일", "안 받게")) else "GENERAL"
        return {"query": request.policy_query.strip() or text, "intent_hint": hint}

    def _retrieve(self, state: WorkflowState) -> dict:
        attempts = state.get("retrieval_attempts", 0) + 1
        request = state["request"]
        evidence = self.policy_index.search(request.organization_id, state["query"], generation_id=request.index_generation_id)
        return {"evidence": evidence, "retrieval_attempts": attempts}

    @staticmethod
    def _grade_evidence(state: WorkflowState) -> dict:
        return {}

    @staticmethod
    def _next_after_grade(state: WorkflowState) -> str:
        if state.get("evidence") or state.get("retrieval_attempts", 0) >= 2:
            return "analyze"
        return "rewrite"

    @staticmethod
    def _rewrite_query(state: WorkflowState) -> dict:
        query = state["query"]
        replacements = {"택배": "배송", "없던 일": "주문 취소", "안 받게": "주문 취소", "철회": "반품"}
        for source, target in replacements.items():
            query = query.replace(source, target)
        if state.get("intent_hint") == "ORDER_CANCELLATION" and "취소" not in query:
            query = f"주문 취소 {query}"
        return {"query": query}

    def _analyze(self, state: WorkflowState) -> dict:
        try:
            result = self.provider.analyze(state["request"], state.get("evidence", []))
        except ValidationError as exception:
            raise CheckFailure(
                "SCHEMA",
                [{"field": ".".join(str(part) for part in error["loc"]), "reason": error["msg"]}
                 for error in exception.errors()],
            ) from exception
        check(state["request"], result)
        return {"result": result}
