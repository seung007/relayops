"""합성 데이터 "세계 v1" 생성기 결정론(TEST-PLAN 4.5 단계 1 "Python: 생성기 결정론", 4.6, 설계 v6 D6)."""

import hashlib
import importlib.util
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("world", ROOT / "scripts/synthetic/world.py")
world = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(world)


def test_same_seed_gives_identical_files_and_matches_committed_manifest(tmp_path):
    first = world.generate(20261006, tmp_path / "a")
    second = world.generate(20261006, tmp_path / "b")
    assert first == second
    for name in first["files"]:
        assert (tmp_path / "a" / name).read_bytes() == (tmp_path / "b" / name).read_bytes()
    committed = json.loads((ROOT / "scripts/synthetic/manifests/world-v1-20261006.json").read_text(encoding="utf-8"))
    assert committed == first


def test_other_seed_differs(tmp_path):
    assert world.generate(20261006, tmp_path / "a")["files"] != world.generate(20261007, tmp_path / "b")["files"]


def test_batches_follow_ingestion_contract_and_gold_quotes_are_in_text(tmp_path):
    manifest = world.generate(20261006, tmp_path)
    counts = manifest["counts"]
    assert counts["persons"] == 300 and counts["products"] == 40 and 3000 <= counts["orders"] <= 4500 and counts["chats"] == 120
    commerce = json.loads((tmp_path / "batches/2-commerce.json").read_text(encoding="utf-8"))
    gold = json.loads((tmp_path / "answers/gold.json").read_text(encoding="utf-8"))
    for order in commerce["orders"]:
        ret = order.get("return")
        if ret and ret.get("refundedAt"):
            assert ret.get("receivedAt"), "환불 시각이 있으면 도착일 필수(AC-VOC-33)"
    texts = [r["text"] for r in commerce["reviews"] if r.get("text")]
    texts += [o[k]["reasonText"] for o in commerce["orders"] for k in ("cancellation", "return") if o.get(k, {}).get("reasonText")]
    for text in texts:
        items = gold[hashlib.sha256(text.encode("utf-8")).hexdigest()]
        assert items and all(item["quote"] in text for item in items)
    injected = json.loads((tmp_path / "answers/injected.json").read_text(encoding="utf-8"))
    assert {k: len(v) for k, v in injected.items() if k.startswith("I")} == {"I1": 14, "I2": 10, "I3": 2, "I4": 8, "I5": 49, "I6": 3}
    scenarios = json.loads((tmp_path / "answers/identity.json").read_text(encoding="utf-8"))["scenarios"]
    assert len(scenarios["familySharedEmail"]) == 8 and len(scenarios["sharedEmailOnePhoneMissing"]) == 3
    assert len(scenarios["typoEmail"]) == 6 and len(scenarios["placeholderPhone"]) == 5
