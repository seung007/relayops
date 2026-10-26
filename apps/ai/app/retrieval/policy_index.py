from __future__ import annotations

import hashlib
import os
import sqlite3
from dataclasses import dataclass
from pathlib import Path

from app.contracts.models import Evidence, PolicyDocument
from app.retrieval.chunks import consistent, split


LEGACY = ""


def manifest_digest(policies: list[PolicyDocument]) -> str:
    """판 입력 요약값. Java `PolicyIndexGenerations.digest`와 같은 규칙이다(정책 판 번호 순, 제목·본문은 각자 sha256)."""
    lines = []
    for policy in sorted(policies, key=lambda p: (p.policy_version_id, p.policy_id)):
        title = hashlib.sha256(policy.title.encode("utf-8")).hexdigest()
        body = hashlib.sha256(policy.body.encode("utf-8")).hexdigest()
        lines.append(f"{policy.policy_id}|{policy.policy_version_id}|{policy.version}|{policy.source_ref}|{title}|{body}\n")
    return hashlib.sha256("".join(lines).encode("utf-8")).hexdigest()


RELEVANCE_MIN_COVERAGE = 0.5
CANDIDATES = 10


@dataclass(frozen=True)
class Hit:
    """판 지정 검색의 근거 한 개(조각 계보와 관련성 판단 포함)."""
    evidence: Evidence
    generation_id: str
    chunk_number: int
    span_start: int
    span_end: int
    chunk_sha256: str
    coverage: float
    relevant: bool


class GenerationConflict(Exception):
    """같은 회사·판에 다른 입력 요약값."""


class GenerationUnavailable(Exception):
    """지정한 회사·판이 없거나 READY가 아니다. 다른 판이나 전역 색인으로 돌아가지 않는다."""


@dataclass(frozen=True)
class Generation:
    organization_id: str
    generation_id: str
    manifest_digest: str
    status: str
    document_count: int
    failure_code: str | None


class PolicyIndex:
    def __init__(self, path: str | None = None) -> None:
        configured = path or os.getenv("RELAYOPS_POLICY_INDEX_PATH", "data/policy-index.db")
        self.path = Path(configured)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._initialize()

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.path)
        connection.row_factory = sqlite3.Row
        return connection

    def _initialize(self) -> None:
        with self._connect() as connection:
            # 회사 칸이 없는 옛 색인은 파생 자료라 지우고 새로 만든다(다음 동기화가 다시 채운다).
            # 판 칸이 없는 색인도 같은 이유로 새로 만든다.
            columns = [row["name"] for row in connection.execute("PRAGMA table_info(policy_fts)").fetchall()]
            if columns and ("organization_id" not in columns or "generation_id" not in columns or "chunk_no" not in columns):
                connection.execute("DROP TABLE policy_fts")
            connection.execute("""
                CREATE TABLE IF NOT EXISTS policy_generations (
                    organization_id TEXT NOT NULL,
                    generation_id TEXT NOT NULL,
                    manifest_digest TEXT NOT NULL,
                    status TEXT NOT NULL CHECK (status IN ('STAGING', 'READY', 'FAILED', 'RETIRED')),
                    document_count INTEGER NOT NULL,
                    failure_code TEXT,
                    PRIMARY KEY (organization_id, generation_id)
                )
            """)
            connection.execute("""
                CREATE VIRTUAL TABLE IF NOT EXISTS policy_fts USING fts5(
                    organization_id UNINDEXED,
                    generation_id UNINDEXED,
                    policy_id UNINDEXED,
                    policy_version_id UNINDEXED,
                    version UNINDEXED,
                    index_version UNINDEXED,
                    source_ref UNINDEXED,
                    chunk_no UNINDEXED,
                    span_start UNINDEXED,
                    span_end UNINDEXED,
                    chunk_sha UNINDEXED,
                    title,
                    body,
                    tokenize='unicode61'
                )
            """)

    def replace_all(self, organization_id: str, index_version: str, policies: list[PolicyDocument]) -> int:
        """그 회사 행만 한 트랜잭션으로 바꾼다. 중간에 실패하면 이전 판이 그대로 남는다."""
        with self._connect() as connection:
            connection.execute("DELETE FROM policy_fts WHERE organization_id = ? AND generation_id = ?", (organization_id, LEGACY))
            connection.executemany(
                """
                INSERT INTO policy_fts(
                    organization_id, generation_id, policy_id, policy_version_id, version, index_version,
                    source_ref, chunk_no, span_start, span_end, chunk_sha, title, body
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, '', ?, ?)
                """,
                [
                    (
                        organization_id,
                        LEGACY,
                        policy.policy_id,
                        policy.policy_version_id,
                        policy.version,
                        index_version,
                        policy.source_ref,
                        len(policy.body),
                        policy.title,
                        policy.body,
                    )
                    for policy in policies
                ],
            )
        return len(policies)

    def delete(self, organization_id: str, policy_id: int) -> int:
        with self._connect() as connection:
            cursor = connection.execute("DELETE FROM policy_fts WHERE organization_id = ? AND generation_id = ? AND policy_id = ?",
                                        (organization_id, LEGACY, policy_id))
            return cursor.rowcount

    def build_generation(self, organization_id: str, generation_id: str, digest: str, expected_count: int,
                         policies: list[PolicyDocument]) -> Generation:
        """새 판을 STAGING으로 만들고 개수·요약값·회사 키를 검사해 READY 또는 FAILED로 둔다. 다른 판과 옛 경로는 건드리지 않는다.
        같은 회사·판·요약값 재요청은 그대로 돌려주고(멱등), 다른 요약값이면 GenerationConflict."""
        existing = self.generation(organization_id, generation_id)
        if existing is not None:
            if existing.manifest_digest != digest:
                raise GenerationConflict(generation_id)
            return existing
        failure = None
        if len(policies) != expected_count:
            failure = "DOCUMENT_COUNT_MISMATCH"
        elif manifest_digest(policies) != digest:
            failure = "MANIFEST_DIGEST_MISMATCH"
        elif any(not policy.body.strip() for policy in policies):
            failure = "EMPTY_DOCUMENT"
        pieces = {p.policy_version_id: split(p.body) for p in policies}
        if failure is None and any(not consistent(p.body, pieces[p.policy_version_id]) for p in policies):
            failure = "EXTRACTION_MISMATCH"
        with self._connect() as connection:
            connection.execute(
                "INSERT INTO policy_generations VALUES (?, ?, ?, 'STAGING', ?, NULL)",
                (organization_id, generation_id, digest, len(policies)))
            if failure is None:
                connection.executemany(
                    """
                    INSERT INTO policy_fts(
                        organization_id, generation_id, policy_id, policy_version_id, version, index_version,
                        source_ref, chunk_no, span_start, span_end, chunk_sha, title, body
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    [(organization_id, generation_id, p.policy_id, p.policy_version_id, p.version, generation_id,
                      f"{p.source_ref}#chunk-{c.number}", c.number, c.start, c.end, c.sha256, p.title, c.text)
                     for p in policies for c in pieces[p.policy_version_id]])
                stored = connection.execute(
                    "SELECT count(DISTINCT policy_version_id) FROM policy_fts WHERE organization_id = ? AND generation_id = ?",
                    (organization_id, generation_id)).fetchone()[0]
                if stored != expected_count:
                    failure = "STORED_COUNT_MISMATCH"
                    connection.execute("DELETE FROM policy_fts WHERE organization_id = ? AND generation_id = ?", (organization_id, generation_id))
            connection.execute(
                "UPDATE policy_generations SET status = ?, failure_code = ? WHERE organization_id = ? AND generation_id = ?",
                ("FAILED" if failure else "READY", failure, organization_id, generation_id))
        return self.generation(organization_id, generation_id)  # type: ignore[return-value]

    def generation(self, organization_id: str, generation_id: str) -> Generation | None:
        with self._connect() as connection:
            row = connection.execute(
                "SELECT * FROM policy_generations WHERE organization_id = ? AND generation_id = ?", (organization_id, generation_id)).fetchone()
        if row is None:
            return None
        return Generation(row["organization_id"], row["generation_id"], row["manifest_digest"], row["status"], row["document_count"],
                          row["failure_code"])

    def search(self, organization_id: str, query: str, limit: int = 3, generation_id: str | None = None) -> list[Evidence]:
        """generation_id를 주면 그 회사의 READY 판만 검색한다. 없거나 READY가 아니면 GenerationUnavailable(다른 판으로 돌아가지 않음)."""
        if generation_id is not None:
            return [hit.evidence for hit in self.judged_search(organization_id, generation_id, query, limit)[0]]
        scope = LEGACY
        terms = self._terms(query)
        if not terms:
            return []
        expression = " AND ".join(f'"{term}"' for term in terms)
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT policy_id, policy_version_id, version, index_version,
                       source_ref, snippet(policy_fts, 12, '', '', ' … ', 24) AS excerpt
                FROM policy_fts
                WHERE policy_fts MATCH ? AND organization_id = ? AND generation_id = ?
                ORDER BY bm25(policy_fts)
                LIMIT ?
                """,
                (expression, organization_id, scope, limit),
            ).fetchall()
        return [
            Evidence(
                policy_id=int(row["policy_id"]),
                policy_version_id=int(row["policy_version_id"]),
                version=row["version"],
                index_version=row["index_version"],
                source_ref=row["source_ref"],
                excerpt=row["excerpt"],
            )
            for row in rows
        ]

    def judged_search(self, organization_id: str, generation_id: str, query: str, limit: int = 3) -> tuple[list[Hit], list[Hit]]:
        """판 지정 검색: 질문 낱말 하나라도 있는 조각을 BM25 순으로 후보 10개, 낱말 포함 비율 0.5 이상만 관련으로 돌려준다.
        반환은 (관련 상위 limit개, 기각 후보)."""
        found = self.generation(organization_id, generation_id)
        if found is None or found.status != "READY":
            raise GenerationUnavailable(generation_id)
        terms = self._terms(query)
        if not terms:
            return [], []
        expression = " OR ".join(f'"{term}"' for term in terms)
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT policy_id, policy_version_id, version, index_version, source_ref, chunk_no, span_start, span_end, chunk_sha, body,
                       snippet(policy_fts, 12, '', '', ' … ', 24) AS excerpt
                FROM policy_fts
                WHERE policy_fts MATCH ? AND organization_id = ? AND generation_id = ?
                ORDER BY bm25(policy_fts)
                LIMIT ?
                """,
                (expression, organization_id, generation_id, CANDIDATES),
            ).fetchall()
        relevant: list[Hit] = []
        rejected: list[Hit] = []
        for row in rows:
            coverage = sum(1 for term in terms if term in row["body"]) / len(terms)
            hit = Hit(
                evidence=Evidence(policy_id=int(row["policy_id"]), policy_version_id=int(row["policy_version_id"]), version=row["version"],
                                  index_version=row["index_version"], source_ref=row["source_ref"], excerpt=row["excerpt"]),
                generation_id=generation_id, chunk_number=int(row["chunk_no"]), span_start=int(row["span_start"]), span_end=int(row["span_end"]),
                chunk_sha256=row["chunk_sha"], coverage=round(coverage, 4), relevant=coverage >= RELEVANCE_MIN_COVERAGE)
            (relevant if hit.relevant else rejected).append(hit)
        return relevant[:limit], rejected

    @staticmethod
    def _terms(query: str) -> list[str]:
        cleaned = "".join(character if character.isalnum() else " " for character in query)
        return [term for term in cleaned.split() if len(term) >= 2][:10]
