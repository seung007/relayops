"""AC-VOC-28: Java가 내보낸 평가셋 버전(하네스 --cases 형식)을 고객 의견 평가 하네스가 그대로 실행하고, 결과 파일에 버전이 남는다.
하네스(app/evaluation/voc_observations.py)는 고치지 않는다. 버전은 사례 id(`{label}:{후보 번호}`)와 `datasetVersion`에 실린다."""

import json

from app.evaluation.voc_observations import run
from app.voc.local_baseline import LocalVocBaseline

EXPORTED = [
    {"id": "fb-2026-10-15:7", "split": "feedback", "category": "feedback-correction", "datasetVersion": "fb-2026-10-15",
     "messages": ["포장이 터져서 왔어요 ***-****-****"],
     "expected": [{"quote": "포장이 터져서 왔어요", "subjectType": "PACKAGING", "attribute": "DAMAGE", "polarity": "NEGATIVE"}]},
]


def test_harness_runs_exported_set_and_result_keeps_version(tmp_path):
    out = tmp_path / "voc-feedback.jsonl"
    written = run(LocalVocBaseline(), EXPORTED, out, None, 10, log=lambda _: None)
    assert written == 1
    record = json.loads(out.read_text(encoding="utf-8").splitlines()[0])
    assert record["id"] == "fb-2026-10-15:7" and record["split"] == "feedback"
