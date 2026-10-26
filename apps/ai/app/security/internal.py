"""Java → Python 서비스 자격증명(설계서 3부 "회사 정책 색인 새 약속" 3번).

`RELAYOPS_AI_INTERNAL_CREDENTIALS`에 `토큰=회사1,회사2;토큰2=*` 형식으로 허용 회사를 둔다. 설정이 없으면 이 검사를 쓰는 주소는 닫힌다(503).
요청 본문·브라우저가 보낸 회사 번호를 믿지 않고, 토큰에 허용된 회사와 주소의 회사가 같아야 한다.
"""

from __future__ import annotations

import hmac
import os
from dataclasses import dataclass

from fastapi import Header, HTTPException

HEADER = "X-RelayOps-Service-Token"


@dataclass(frozen=True)
class ServiceCaller:
    allowed: frozenset[str]

    def allows(self, organization_id: str) -> bool:
        return "*" in self.allowed or organization_id in self.allowed


def _credentials() -> list[tuple[str, frozenset[str]]]:
    raw = os.getenv("RELAYOPS_AI_INTERNAL_CREDENTIALS", "").strip()
    pairs = []
    for part in raw.split(";"):
        if "=" not in part:
            continue
        token, organizations = part.split("=", 1)
        token = token.strip()
        if len(token) < 16:  # 짧은 토큰은 설정 실수로 보고 쓰지 않는다
            continue
        pairs.append((token, frozenset(o.strip() for o in organizations.split(",") if o.strip())))
    return pairs


def require_service_caller(x_relayops_service_token: str | None = Header(default=None)) -> ServiceCaller:
    credentials = _credentials()
    if not credentials:
        raise HTTPException(status_code=503, detail={"error": {"code": "INTERNAL_CREDENTIAL_NOT_CONFIGURED"}})
    presented = (x_relayops_service_token or "").encode("utf-8")
    for token, allowed in credentials:
        if hmac.compare_digest(presented, token.encode("utf-8")):
            return ServiceCaller(allowed)
    raise HTTPException(status_code=401, detail={"error": {"code": "INTERNAL_CREDENTIAL_INVALID"}})
