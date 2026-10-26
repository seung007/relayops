from __future__ import annotations

import os
import sqlite3
from pathlib import Path

from app.contracts.models import Evidence, PolicyDocument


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
            columns = [row["name"] for row in connection.execute("PRAGMA table_info(policy_fts)").fetchall()]
            if columns and "organization_id" not in columns:
                connection.execute("DROP TABLE policy_fts")
            connection.execute("""
                CREATE VIRTUAL TABLE IF NOT EXISTS policy_fts USING fts5(
                    organization_id UNINDEXED,
                    policy_id UNINDEXED,
                    policy_version_id UNINDEXED,
                    version UNINDEXED,
                    index_version UNINDEXED,
                    source_ref UNINDEXED,
                    title,
                    body,
                    tokenize='unicode61'
                )
            """)

    def replace_all(self, organization_id: str, index_version: str, policies: list[PolicyDocument]) -> int:
        """그 회사 행만 한 트랜잭션으로 바꾼다. 중간에 실패하면 이전 판이 그대로 남는다."""
        with self._connect() as connection:
            connection.execute("DELETE FROM policy_fts WHERE organization_id = ?", (organization_id,))
            connection.executemany(
                """
                INSERT INTO policy_fts(
                    organization_id, policy_id, policy_version_id, version, index_version,
                    source_ref, title, body
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                [
                    (
                        organization_id,
                        policy.policy_id,
                        policy.policy_version_id,
                        policy.version,
                        index_version,
                        policy.source_ref,
                        policy.title,
                        policy.body,
                    )
                    for policy in policies
                ],
            )
        return len(policies)

    def delete(self, organization_id: str, policy_id: int) -> int:
        with self._connect() as connection:
            cursor = connection.execute("DELETE FROM policy_fts WHERE organization_id = ? AND policy_id = ?", (organization_id, policy_id))
            return cursor.rowcount

    def search(self, organization_id: str, query: str, limit: int = 3) -> list[Evidence]:
        terms = self._terms(query)
        if not terms:
            return []
        expression = " AND ".join(f'"{term}"' for term in terms)
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT policy_id, policy_version_id, version, index_version,
                       source_ref, snippet(policy_fts, 7, '', '', ' … ', 24) AS excerpt
                FROM policy_fts
                WHERE policy_fts MATCH ? AND organization_id = ?
                ORDER BY bm25(policy_fts)
                LIMIT ?
                """,
                (expression, organization_id, limit),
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

    @staticmethod
    def _terms(query: str) -> list[str]:
        cleaned = "".join(character if character.isalnum() else " " for character in query)
        return [term for term in cleaned.split() if len(term) >= 2][:10]
