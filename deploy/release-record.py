#!/usr/bin/env python3
"""릴리스 기록(release.json)을 만든다. 코드 SHA, 이미지 digest(태그가 아니라 내용 주소), 상담 유형 모델 판·해시, DB 스키마 판.

입력은 환경 변수(SHA, IMAGE_BASE, BACKEND, AI, WEB, CUSTOMER). digest가 하나라도 없거나 형식이 다르면 실패한다(latest로 대신하지 않음).
배포 스크립트는 이 파일의 이미지 주소만 쓰고, 되돌리기는 이전에 성공한 릴리스 기록이 있을 때만 한다.
"""
import json
import os
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def main() -> int:
    sha = os.environ["SHA"]
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        print("SHA는 40자리 16진수여야 합니다.", file=sys.stderr)
        return 1
    images = {}
    for name in ("backend", "ai", "web", "customer"):
        digest = os.environ.get(name.upper(), "")
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
            print(f"{name} 이미지 digest가 없습니다.", file=sys.stderr)
            return 1
        images[name] = f"{os.environ['IMAGE_BASE']}/relayops-{name}@{digest}"
    models = ROOT / "apps/ai/models/cstype"
    active = (models / "ACTIVE").read_text(encoding="utf-8").strip()
    manifest = json.loads((models / active / "manifest.json").read_text(encoding="utf-8"))
    migrations = sorted(ROOT.glob("apps/backend/src/main/resources/db/migration/V*__*.sql"), key=lambda p: int(p.name[1:].split("__")[0]))
    latest = migrations[-1].name
    record = {
        "schema": "relayops-release/1",
        "sha": sha,
        "createdAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "images": images,
        "model": {"cstype": {"version": manifest["modelVersion"], "sha256": manifest["modelSha256"]}},
        "database": {"schemaVersion": int(latest[1:].split("__")[0]), "migration": latest},
    }
    json.dump(record, sys.stdout, ensure_ascii=False, indent=2)
    print()
    return 0


if __name__ == "__main__":
    sys.exit(main())
