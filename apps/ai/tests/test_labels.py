"""표시용 한글 이름이 Java 분류 목록(voc-taxonomy.yaml)과 같은지 확인한다."""

from pathlib import Path

import yaml

from app.labels import ATTRIBUTE_NAMES, SUBJECT_NAMES, TAXONOMY_VERSION, attribute_name, subject_name

YAML = Path(__file__).resolve().parents[2] / "backend/src/main/resources/config/voc-taxonomy.yaml"


def test_labels_match_java_taxonomy():
    root = yaml.safe_load(YAML.read_text(encoding="utf-8"))
    assert root["version"] == TAXONOMY_VERSION
    assert SUBJECT_NAMES == {s: v["name"] for s, v in root["subjects"].items()}
    assert ATTRIBUTE_NAMES == {(s, a): x["name"] for s, v in root["subjects"].items() for a, x in v["attributes"].items()}


def test_unknown_codes_fall_back_to_code():
    assert subject_name("PRODUCT") == "상품" and attribute_name("PRODUCT", "DEFECT") == "불량·파손"
    assert subject_name("NEW") == "NEW" and attribute_name("PRODUCT", "NEW") == "NEW"
