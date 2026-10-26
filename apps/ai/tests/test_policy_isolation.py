"""회사별 정책 색인(설계서 부록 B-8 "회사별 정책 색인 첫 구현"): 다른 회사 정책이 검색되지 않고, 동기화는 그 회사만 바꾸며,
중간 실패 때 이전 판이 남고, 회사 칸이 없는 옛 색인은 새로 만든다."""

from __future__ import annotations

import sqlite3
from pathlib import Path

import pytest

from app.contracts.models import PolicyDocument
from app.retrieval import PolicyIndex


def doc(policy_id: int, title: str, body: str) -> PolicyDocument:
    return PolicyDocument(policy_id=policy_id, policy_version_id=policy_id * 10, version="v1", title=title, body=body,
                          source_ref=f"policy://{policy_id}/v1")


def test_search_and_replace_are_scoped_to_one_company(tmp_path: Path) -> None:
    index = PolicyIndex(str(tmp_path / "policy.db"))
    index.replace_all("1", "idx-a", [doc(1, "출고 전 취소", "출고 전 주문은 담당자 승인 후 취소합니다.")])
    index.replace_all("2", "idx-b", [doc(2, "출고 전 취소", "B 회사는 출고 전 주문 취소에 위약금이 없습니다.")])
    a = index.search("1", "출고 취소")
    b = index.search("2", "출고 취소")
    assert [e.policy_id for e in a] == [1] and [e.policy_id for e in b] == [2]
    assert index.search("3", "출고 취소") == []

    index.replace_all("1", "idx-a2", [])
    assert index.search("1", "출고 취소") == []
    assert [e.policy_id for e in index.search("2", "출고 취소")] == [2], "다른 회사 동기화가 지우지 않음"
    assert index.delete("1", 2) == 0 and index.delete("2", 2) == 1


def test_a_failed_sync_keeps_the_previous_version(tmp_path: Path) -> None:
    index = PolicyIndex(str(tmp_path / "policy.db"))
    index.replace_all("1", "idx-a", [doc(1, "반품 정책", "반품은 7일 안에 신청합니다.")])
    with pytest.raises(Exception):
        index.replace_all("1", "idx-b", [doc(2, "새 정책", "새 본문"), None])  # type: ignore[list-item]
    assert [e.index_version for e in index.search("1", "반품")] == ["idx-a"]


def test_an_old_index_without_the_company_column_is_rebuilt(tmp_path: Path) -> None:
    path = tmp_path / "old.db"
    with sqlite3.connect(path) as connection:
        connection.execute("CREATE VIRTUAL TABLE policy_fts USING fts5(policy_id UNINDEXED, title, body, tokenize='unicode61')")
        connection.execute("INSERT INTO policy_fts(policy_id, title, body) VALUES (9, '옛 정책', '옛 본문 취소')")
    index = PolicyIndex(str(path))
    assert index.search("1", "취소") == []
    index.replace_all("1", "idx", [doc(1, "취소 정책", "취소 본문")])
    assert [e.policy_id for e in index.search("1", "취소")] == [1]
