"""화면·초안에 쓰는 분류 한글 이름(표시 전용). 기준은 Java `config/voc-taxonomy.yaml`이고,
`tests/test_labels.py`가 두 목록이 같은지 확인한다. 분류 판단에는 쓰지 않는다."""

from __future__ import annotations

TAXONOMY_VERSION = "voc-taxonomy-v1"

SUBJECT_NAMES: dict[str, str] = {
    "PRODUCT": "상품",
    "PACKAGING": "포장",
    "DELIVERY": "배송",
    "ORDER": "주문·결제",
    "SERVICE": "상담·응대",
    "POLICY": "정책",
    "OTHER": "기타",
}

ATTRIBUTE_NAMES: dict[tuple[str, str], str] = {
    ("PRODUCT", "QUALITY"): "품질·맛·성능",
    ("PRODUCT", "SIZE_FIT"): "사이즈·크기",
    ("PRODUCT", "DEFECT"): "불량·파손",
    ("PRODUCT", "DESCRIPTION_MISMATCH"): "설명과 다름",
    ("PRODUCT", "PRICE"): "가격",
    ("PACKAGING", "DAMAGE"): "포장 파손·샘",
    ("PACKAGING", "EXCESS"): "과대 포장",
    ("DELIVERY", "DELAY"): "지연",
    ("DELIVERY", "WRONG_ITEM"): "오배송",
    ("DELIVERY", "MISSING_ITEM"): "구성품 누락",
    ("DELIVERY", "TRACKING"): "배송 조회·안내",
    ("ORDER", "CANCELLATION"): "취소 절차",
    ("ORDER", "PAYMENT"): "결제",
    ("ORDER", "ORDER_CHANGE"): "주문·배송지 변경",
    ("SERVICE", "RESPONSE_TIME"): "응답 속도",
    ("SERVICE", "ACCURACY"): "안내 정확성",
    ("SERVICE", "ATTITUDE"): "응대 태도",
    ("SERVICE", "REPEAT_EXPLANATION"): "같은 설명 반복",
    ("POLICY", "RETURN_EXCHANGE"): "교환·반품 규정",
    ("POLICY", "REFUND"): "환불 시점·금액",
    ("POLICY", "SHIPPING_FEE"): "배송비",
    ("OTHER", "GENERAL"): "기타",
}


def subject_name(subject: str | None) -> str:
    return SUBJECT_NAMES.get(subject or "", subject or "")


def attribute_name(subject: str | None, attribute: str | None) -> str:
    return ATTRIBUTE_NAMES.get((subject or "", attribute or ""), attribute or "")
