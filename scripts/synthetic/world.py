"""합성 데이터 "세계 v1" 생성기 (설계 v6 2부 B 9절, D6·D54, TEST-PLAN 4.6).

Python 표준 라이브러리만 쓴다. 같은 시드면 바이트 단위로 같은 파일이 나온다(난수는 random.Random(seed) 하나만 쓰고,
시각·해시 순서·환경에 기대지 않는다). 출력은 저장소에 넣지 않고 manifest.json(건수·SHA-256)만 넣는다.

출력(--out 폴더):
  batches/1-crm.json, 2-commerce.json, 3-interaction.json   수집 API 형식(CONTRACTS 10.1), 원천 순서 정순
  answers/identity.json   원천 레코드 → 인물(정답), 식별 시나리오 목록
  answers/injected.json   주입 문제 I1~I6과 경계 사례의 원천 레코드 ID
  answers/gold.json       정답 분석기 world-gold용: 원문 SHA-256 → 의견 조각(CONTRACTS 10.3)
  manifest.json           시드·건수·파일별 SHA-256

실행: python scripts/synthetic/world.py --seed 20261006 --out data/world/20261006

한계(정직하게 적음): 주입 문제 I3와 안전 동음이의 문장은 설계상 "사전을 모르는 별도 작성자"가 써야 하지만
이 생성기에서는 생성기 작성자가 썼다. 보고용 평가 전에 사람이 문장을 바꿔 넣어야 한다.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
from datetime import datetime, timedelta, timezone
from pathlib import Path

GENERATOR_VERSION = "world-v1.0"
KST = timezone(timedelta(hours=9))
START = datetime(2024, 10, 1, tzinfo=KST)
END = datetime(2026, 9, 30, 23, 0, tzinfo=KST)

SURNAMES = list("김이박최정강조윤장임한오서신권황안송류전홍고문양손배백허유남심노하곽성차주우구민나진지엄채원천방공현함변염여추도소석선설마길연위표명기반왕금옥육인맹제모탁국어은편용")
GIVEN = ["민준", "서연", "도윤", "하은", "지호", "수아", "예준", "지유", "시우", "서윤", "주원", "하린", "지후", "윤서", "준서",
         "채원", "현우", "지민", "건우", "다은", "우진", "수빈", "선우", "예린", "연우", "소율", "민재", "지아", "현준", "은서"]
CATEGORIES = ["FOOD", "APPAREL", "HOME_APPLIANCE", "COSMETICS", "KITCHEN"]
PRODUCT_NAMES = {
    "FOOD": ["과자 세트", "견과 믹스", "그래놀라", "수제 잼", "드립백 커피", "현미 누룽지", "단백질 바", "녹차 티백"],
    "APPAREL": ["기본 티셔츠", "후드 집업", "슬랙스", "니트 가디건", "청바지", "린넨 셔츠", "패딩 조끼", "트레이닝 바지"],
    "HOME_APPLIANCE": ["미니 블렌더", "전기 포트", "핸디 청소기", "가습기", "에어프라이어", "무선 다리미", "전동 칫솔", "제습기"],
    "COSMETICS": ["수분 크림", "선크림", "클렌징 폼", "토너 패드", "립밤", "핸드크림", "앰플 세럼", "바디 로션"],
    "KITCHEN": ["프라이팬", "도마 세트", "유리 밀폐용기", "스텐 냄비", "실리콘 주걱", "칼 세트", "텀블러", "수저 세트"],
}

# 배경 의견 문장 틀: (문장, 대상, 속성, 감정). 문장 그대로가 정답 조각이다.
NEGATIVE = [
    ("생각보다 품질이 별로예요", "PRODUCT", "QUALITY"), ("사이즈가 생각보다 작아요", "PRODUCT", "SIZE_FIT"),
    ("사진이랑 색이 달라요", "PRODUCT", "DESCRIPTION_MISMATCH"), ("가격에 비해 아쉬워요", "PRODUCT", "PRICE"),
    ("포장이 찌그러져서 왔어요", "PACKAGING", "DAMAGE"), ("박스가 너무 커요", "PACKAGING", "EXCESS"),
    ("배송이 너무 늦었어요", "DELIVERY", "DELAY"), ("송장 조회가 안 돼요", "DELIVERY", "TRACKING"),
    ("답변이 너무 늦어요", "SERVICE", "RESPONSE_TIME"), ("반품비가 너무 비싸요", "POLICY", "SHIPPING_FEE"),
]
POSITIVE = [
    ("품질이 좋아요", "PRODUCT", "QUALITY"), ("가격 대비 괜찮아요", "PRODUCT", "PRICE"),
    ("배송이 빨라요", "DELIVERY", "DELAY"), ("포장이 꼼꼼해요", "PACKAGING", "DAMAGE"),
    ("친절하게 알려주셔서 감사해요", "SERVICE", "ATTITUDE"),
]
CANCEL_REASONS = [("다른 데서 더 싸게 샀어요", "PRODUCT", "PRICE"), ("배송이 너무 늦을 것 같아요", "DELIVERY", "DELAY"),
                  ("주문을 잘못했어요", "ORDER", "ORDER_CHANGE")]
RETURN_REASONS = {"SIZE": ("사이즈가 안 맞아요", "PRODUCT", "SIZE_FIT"), "DEFECT": ("제품에 하자가 있어요", "PRODUCT", "DEFECT"),
                  "DAMAGED": ("포장이 찢어져서 왔어요", "PACKAGING", "DAMAGE"), "WRONG_ITEM": ("다른 상품이 왔어요", "DELIVERY", "WRONG_ITEM"),
                  "CHANGE_OF_MIND": ("마음이 바뀌었어요", "OTHER", "GENERAL"), "OTHER": ("그냥 반품할게요", "OTHER", "GENERAL")}
CHAT_REASONS = [("언제 도착하나요", "DELIVERY", "TRACKING", "NEUTRAL", "B1"), ("배송이 너무 늦어요", "DELIVERY", "DELAY", "NEGATIVE", "B1"),
                ("주소를 바꾸고 싶어요", "ORDER", "ORDER_CHANGE", "NEUTRAL", "A3"), ("환불이 언제 되나요", "POLICY", "REFUND", "NEUTRAL", "C4")]
# 안전 동음이의 문장(후보·안전 표현이 되면 안 됨). 설계상 별도 작성자가 써야 하는 문장(모듈 설명 참고)
HOMONYMS = [("배송이 연기됐어요", "DELIVERY", "DELAY", "NEGATIVE"), ("화상 상담이 편했어요", "SERVICE", "ATTITUDE", "POSITIVE"),
            ("밤새서 기다렸어요", "DELIVERY", "DELAY", "NEGATIVE"), ("사기 그릇이 예뻐요", "PRODUCT", "QUALITY", "POSITIVE"),
            ("연기가 많이 나는 요리에 좋아요", "PRODUCT", "QUALITY", "POSITIVE")]


def iso(value: datetime) -> str:
    return value.isoformat(timespec="seconds")


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def dump(data: object) -> bytes:
    return (json.dumps(data, ensure_ascii=False, sort_keys=True, indent=1) + "\n").encode("utf-8")


class World:
    def __init__(self, seed: int):
        self.rng = random.Random(seed)
        self.seed = seed
        self.products: list[dict] = []
        self.persons: list[dict] = []
        self.crm: list[dict] = []
        self.commerce_customers: list[dict] = []
        self.interaction_customers: list[dict] = []
        self.orders: list[dict] = []
        self.reviews: list[dict] = []
        self.chats: list[dict] = []
        self.truth: dict[str, str] = {}          # "{원천}:{원천 고객 ID}" → 인물 ID
        self.scenarios: dict[str, list[str]] = {}
        self.gold: dict[str, list[dict]] = {}
        self.injected: dict[str, list[str]] = {}
        self.order_seq = 0

    # ── 기본 데이터 ─────────────────────────────────────────────
    def build_products(self) -> None:
        for category in CATEGORIES:
            for index, name in enumerate(PRODUCT_NAMES[category]):
                price = self.rng.randrange(8, 120) * 1000
                cost = int(price * self.rng.uniform(0.4, 0.7)) // 10 * 10
                self.products.append({"sku": f"{category[:3]}-{index + 1:02d}", "name": name, "category": category,
                                      "unitCost": cost, "listPrice": price})

    def build_persons(self) -> None:
        names = set()
        for n in range(300):
            while True:
                name = self.rng.choice(SURNAMES) + self.rng.choice(GIVEN)
                if name not in names:
                    names.add(name)
                    break
            kind = "loyal" if n < 60 else "regular" if n < 210 else "oneoff" if n < 285 else "churn"
            self.persons.append({"id": f"P{n + 1:03d}", "name": name, "email": f"user{n + 1:03d}@example.com",
                                 "phone": f"010-{2000 + n:04d}-{self.rng.randrange(1000, 9999):04d}", "kind": kind,
                                 "churnAt": iso(START + timedelta(days=self.rng.randrange(120, 600))) if kind == "churn" else None})

    def build_crm(self) -> None:
        # CRM 회원 약 260명. 가족 공용 이메일 8쌍(같은 CRM에 회원 둘, 전화 다름)과 한쪽만 전화가 있는 공용 이메일 3쌍
        members = self.persons[:260]
        for p in members:
            record = {"sourceCustomerId": f"m-{p['id']}", "recordKind": "MEMBER", "displayName": p["name"],
                      "email": p["email"], "phone": p["phone"]}
            self.crm.append(record)
            self.truth[f"CRM:m-{p['id']}"] = p["id"]
        families = self.rng.sample(range(0, 258, 2), 11)
        for i, start in enumerate(sorted(families)):
            a, b = self.crm[start], self.crm[start + 1]
            b["email"] = a["email"]
            if i >= 8:
                b["phone"] = None
                self.scenarios.setdefault("sharedEmailOnePhoneMissing", []).append(f"CRM:{b['sourceCustomerId']}")
            else:
                self.scenarios.setdefault("familySharedEmail", []).append(f"CRM:{b['sourceCustomerId']}")

    # ── 주문·후기 ───────────────────────────────────────────────
    def order_times(self, person: dict) -> list[datetime]:
        gap = {"loyal": (12, 30), "regular": (60, 95), "oneoff": None, "churn": (30, 60)}[person["kind"]]
        if gap is None:
            return [START + timedelta(days=self.rng.randrange(0, 720), hours=self.rng.randrange(9, 22))]
        times, t = [], START + timedelta(days=self.rng.randrange(0, 40))
        stop = datetime.fromisoformat(person["churnAt"]) if person["churnAt"] else END
        while t < stop and t < END - timedelta(days=10):
            times.append(t + timedelta(hours=self.rng.randrange(9, 22)))
            t += timedelta(days=self.rng.randrange(*gap))
        return times

    def add_text_source(self, record_id: str, text_parts: list[tuple], store: dict, key: str) -> None:
        text = " ".join(part[0] for part in text_parts)
        store[key] = text
        self.gold[sha256(text.encode("utf-8"))] = [
            {"quote": part[0], "subjectType": part[1], "attribute": part[2], "polarity": part[3],
             **({"severity": part[4]} if len(part) > 4 and part[4] else {})} for part in text_parts]
        self.injected.setdefault("_all", []).append(record_id)

    def background_parts(self) -> list[tuple]:
        if self.rng.random() < 0.55:
            parts = [(*self.rng.choice(POSITIVE), "POSITIVE")]
        else:
            parts = [(*self.rng.choice(NEGATIVE), "NEGATIVE")]
        if self.rng.random() < 0.3:
            extra = (*self.rng.choice(POSITIVE), "POSITIVE")
            if extra[0] != parts[0][0]:
                parts.append(extra)
        return parts

    def customer_ref(self, person: dict, order_id: str) -> str:
        """회원은 회원 계정, 일부는 비회원 주문(guest:{주문 ID})."""
        if person["id"] <= "P260" and self.rng.random() < 0.97:
            return f"u-{person['id']}"
        return f"guest:{order_id}"

    def build_orders(self) -> None:
        commerce_ids: dict[str, dict] = {}
        for person in self.persons:
            for at in self.order_times(person):
                self.order_seq += 1
                order_id = f"o-{self.order_seq:05d}"
                ref = self.customer_ref(person, order_id)
                if ref not in commerce_ids:
                    commerce_ids[ref] = self.commerce_customer(person, ref)
                product = self.rng.choice(self.products)
                quantity = 1 if self.rng.random() < 0.8 else 2
                order = {"sourceOrderId": order_id, "sourceCustomerId": ref, "orderedAt": iso(at),
                         "items": [{"sku": product["sku"], "quantity": quantity, "unitPrice": product["listPrice"]}],
                         "payment": {"amount": product["listPrice"] * quantity}}
                roll = self.rng.random()
                if roll < 0.05:
                    order["cancellation"] = {"canceledAt": iso(at + timedelta(hours=2))}
                    if self.rng.random() < 0.5:
                        parts = [(*self.rng.choice(CANCEL_REASONS), "NEGATIVE")]
                        self.add_text_source(f"cancel:{order_id}", parts, order["cancellation"], "reasonText")
                else:
                    shipped, delivered = at + timedelta(days=1), at + timedelta(days=self.rng.randrange(2, 5))
                    order["fulfillment"] = {"status": "DELIVERED", "shippedAt": iso(shipped), "deliveredAt": iso(delivered)}
                    if roll < 0.12:
                        code = self.rng.choice(sorted(RETURN_REASONS))
                        ret = {"requestedAt": iso(delivered + timedelta(days=2)), "reasonCode": code, "productSku": product["sku"],
                               "receivedAt": iso(delivered + timedelta(days=5)), "refundedAt": iso(delivered + timedelta(days=7)),
                               "refundAmount": product["listPrice"] * quantity}
                        if self.rng.random() < 0.6:
                            sentence = RETURN_REASONS[code]
                            self.add_text_source(f"return:{order_id}", [(*sentence, "NEGATIVE")], ret, "reasonText")
                        order["return"] = ret
                    elif self.rng.random() < 0.25:
                        self.add_review(order, product, delivered, self.background_parts() if self.rng.random() < 0.8 else None)
                self.orders.append(order)
                order["_person"] = person["id"]
        self.commerce_customers = sorted(commerce_ids.values(), key=lambda c: c["sourceCustomerId"])

    def commerce_customer(self, person: dict, ref: str) -> dict:
        record = {"sourceCustomerId": ref, "recordKind": "MEMBER" if ref.startswith("u-") else "GUEST",
                  "displayName": person["name"], "email": person["email"], "phone": person["phone"]}
        if ref.startswith("u-"):
            record["verifiedLinks"] = [{"sourceSystem": "CRM", "sourceCustomerId": f"m-{person['id']}"}]
        else:
            self.guest_variation(record, person)
        self.truth[f"COMMERCE:{ref}"] = person["id"]
        return record

    # 식별 시나리오 정원(설계 v6 9절). 회원의 비회원 주문에 차례로 배정하고, 정원이 차면 이메일 일치 비회원으로 둔다
    QUOTAS = [("phoneOnly", 20), ("typoEmail", 6), ("placeholderPhone", 5), ("crossedEmailPhone", 4),
              ("ownEmailParentPhone", 15), ("emailChanged", 10)]

    def guest_variation(self, record: dict, person: dict) -> None:
        """식별 시나리오(정답): 비회원 주문의 연락처를 시나리오별로 바꾼다. 회원이 아닌 인물(P261~)은 그대로 둔다."""
        key = f"COMMERCE:{record['sourceCustomerId']}"
        if person["id"] > "P260":
            self.scenarios.setdefault("nonMemberGuest", []).append(key)
            return
        open_quotas = [name for name, limit in self.QUOTAS if len(self.scenarios.get(name, [])) < limit]
        scenario = self.rng.choice(open_quotas) if open_quotas and self.rng.random() < 0.6 else "guestEmailMatch"
        other = self.persons[self.rng.randrange(0, 260)]
        if other["id"] == person["id"]:
            other = self.persons[(int(person["id"][1:]) % 260)]
        if scenario == "phoneOnly":
            record["email"] = None
        elif scenario == "typoEmail":
            record["email"] = person["email"].replace("@", ".@", 1)
        elif scenario == "placeholderPhone":
            record["phone"] = "0000000000" if len(self.scenarios.get(scenario, [])) % 2 == 0 else "0505-123-4567"
        elif scenario == "crossedEmailPhone":
            record["phone"] = other["phone"]
            record["email"] = person["email"]
        elif scenario == "ownEmailParentPhone":
            record["email"] = f"kid-{person['email']}"
            record["phone"] = other["phone"]
        elif scenario == "emailChanged":
            record["email"] = f"new-{person['email']}"
        self.scenarios.setdefault(scenario, []).append(key)

    def add_review(self, order: dict, product: dict, delivered: datetime, parts: list[tuple] | None) -> None:
        review = {"sourceReviewId": f"r-{order['sourceOrderId']}", "sourceOrderId": order["sourceOrderId"], "sku": product["sku"],
                  "sourceCustomerId": order["sourceCustomerId"], "rating": self.rng.randrange(1, 6),
                  "writtenAt": iso(delivered + timedelta(days=self.rng.randrange(1, 6)))}
        if parts:
            self.add_text_source(f"review:{review['sourceReviewId']}", parts, review, "text")
            review["rating"] = 2 if parts[0][3] == "NEGATIVE" else 5
        self.reviews.append(review)

    # ── 주입 문제와 경계 사례 ─────────────────────────────────────
    def injected_review(self, label: str, product: dict, at: datetime, parts: list[tuple], person: dict | None = None) -> None:
        person = person or self.rng.choice(self.persons[:260])
        self.order_seq += 1
        order_id = f"o-{self.order_seq:05d}"
        ref = f"u-{person['id']}"
        if not any(c["sourceCustomerId"] == ref for c in self.commerce_customers):
            self.commerce_customers.append(self.commerce_customer(person, ref))
        order = {"sourceOrderId": order_id, "sourceCustomerId": ref, "orderedAt": iso(at - timedelta(days=5)),
                 "items": [{"sku": product["sku"], "quantity": 1, "unitPrice": product["listPrice"]}],
                 "payment": {"amount": product["listPrice"]},
                 "fulfillment": {"status": "DELIVERED", "shippedAt": iso(at - timedelta(days=4)), "deliveredAt": iso(at - timedelta(days=3))},
                 "_person": person["id"]}
        self.orders.append(order)
        review = {"sourceReviewId": f"r-{order_id}", "sourceOrderId": order_id, "sku": product["sku"], "sourceCustomerId": ref,
                  "rating": 1, "writtenAt": iso(at)}
        self.add_text_source(f"review:{review['sourceReviewId']}", parts, review, "text")
        self.reviews.append(review)
        self.injected.setdefault(label, []).append(f"review:{review['sourceReviewId']}")

    def build_injected(self) -> None:
        by_name = {p["name"]: p for p in self.products}
        blender, cream, tee = by_name["미니 블렌더"], by_name["수분 크림"], by_name["기본 티셔츠"]
        # I1 반복: 생활가전 1종 불량 2026-02-01~04-14 원천 14·고객 10+
        i1_people = self.rng.sample(self.persons[:260], 11)
        # 같은 뜻의 다른 표현을 돌려 쓴다(같은 문장 반복을 피함). 정답 라벨은 같고, 무작위 순서에 영향을 주지 않게 k로 고른다.
        i1_texts = ["전원이 안 켜져요", "버튼을 눌러도 아무 반응이 없어요", "두 번 쓰고 나서 전원이 안 들어와요",
                    "충전했는데도 작동을 안 해요", "받자마자 켜지지 않아서 실망했어요", "어제까지 되다가 갑자기 안 켜져요"]
        for k in range(14):
            at = datetime(2026, 2, 1, 10, tzinfo=KST) + timedelta(days=k * 5)
            self.injected_review("I1", blender, at, [(i1_texts[k % 6], "PRODUCT", "DEFECT", "NEGATIVE")], i1_people[k % 11])
        # I2 급증: 배송 지연 2026-06-08~06-14 10건·고객 8+
        i2_texts = ["배송이 일주일째 안 와요", "주문한 지 열흘인데 아직 못 받았어요", "배송 조회가 며칠째 그대로예요",
                    "출고됐다는데 도착을 안 해요", "언제 오는지 안내도 없이 늦어지네요", "배송이 너무 늦어서 기다리다 지쳤어요"]
        for k in range(10):
            at = datetime(2026, 6, 8, 11, tzinfo=KST) + timedelta(hours=k * 15)
            self.injected_review("I2", self.rng.choice(self.products), at, [(i2_texts[k % 6], "DELIVERY", "DELAY", "NEGATIVE")])
        # I3 고위험: 화장품 1종 피부 이상 2건(사전 표현 1, 사전에 없는 표현 1)
        self.injected_review("I3", cream, datetime(2026, 7, 10, 9, tzinfo=KST),
                             [("바르고 나서 두드러기가 났어요", "PRODUCT", "DEFECT", "NEGATIVE")])
        self.injected_review("I3", cream, datetime(2026, 7, 20, 9, tzinfo=KST),
                             [("바른 곳이 빨갛게 부어올랐어요", "PRODUCT", "DEFECT", "NEGATIVE", "CRITICAL")])
        # I4 원천 한정: 의류 1종 사이즈 표기 차이 2026-08 반품 사유 글 8건
        for k in range(8):
            person = self.rng.choice(self.persons[:260])
            self.order_seq += 1
            order_id = f"o-{self.order_seq:05d}"
            ref = f"u-{person['id']}"
            if not any(c["sourceCustomerId"] == ref for c in self.commerce_customers):
                self.commerce_customers.append(self.commerce_customer(person, ref))
            at = (datetime(2026, 8, 2, 10, tzinfo=KST) + timedelta(days=k * 3))
            ret = {"requestedAt": iso(at), "reasonCode": "SIZE", "productSku": tee["sku"], "receivedAt": iso(at + timedelta(days=3)),
                   "refundedAt": iso(at + timedelta(days=5)), "refundAmount": tee["listPrice"]}
            self.add_text_source(f"return:{order_id}", [("표기된 사이즈보다 한 치수 작아요", "PRODUCT", "SIZE_FIT", "NEGATIVE")], ret, "reasonText")
            self.orders.append({"sourceOrderId": order_id, "sourceCustomerId": ref, "orderedAt": iso(at - timedelta(days=6)),
                                "items": [{"sku": tee["sku"], "quantity": 1, "unitPrice": tee["listPrice"]}],
                                "payment": {"amount": tee["listPrice"]},
                                "fulfillment": {"status": "DELIVERED", "deliveredAt": iso(at - timedelta(days=3))},
                                "return": ret, "_person": person["id"]})
            self.injected.setdefault("I4", []).append(f"return:{order_id}")
        # I5 상품 무관 키 서서히 증가(2026-04~06): 응답 속도 불만 28일 평균 1.5 → 9
        day = datetime(2026, 4, 1, 12, tzinfo=KST)
        for week in range(13):
            for _ in range(1 + week // 2):
                self.injected_chat("I5", day + timedelta(days=week * 7 + self.rng.randrange(0, 7)),
                                   ("답변이 너무 늦어요", "SERVICE", "RESPONSE_TIME", "NEGATIVE", "B1"))
        # I6 기본 HIGH 속성의 진짜 문제: 2026-05 이중 결제 3건(사전 HIGH 표현 2, 고객 3)
        for k, sentence in enumerate(["결제가 두 번 됐어요", "이중 결제가 됐어요", "카드에서 같은 금액이 또 빠져나갔어요"]):
            self.injected_chat("I6", (datetime(2026, 5, 5, 15, tzinfo=KST) + timedelta(days=k * 7)), (sentence, "ORDER", "PAYMENT", "NEGATIVE", "E4"))
        # 경계 사례: 상품 키 56일 창 안 4건·2명(배경 없는 상품), 한 고객 5건, 안전 동음이의 5
        quiet = by_name["수저 세트"]
        two = self.rng.sample(self.persons[:260], 2)
        for k in range(4):
            self.injected_review("BOUNDARY_4x2", quiet, (datetime(2025, 9, 1, 10, tzinfo=KST) + timedelta(days=k * 10)),
                                 [("손잡이가 금방 헐거워져요", "PRODUCT", "DEFECT", "NEGATIVE")], two[k % 2])
        one = self.persons[42]
        for k in range(5):
            self.injected_review("BOUNDARY_ONE_CUSTOMER", by_name["텀블러"], (datetime(2025, 11, 1, 10, tzinfo=KST) + timedelta(days=k * 7)),
                                 [("뚜껑이 잘 안 닫혀요", "PRODUCT", "DEFECT", "NEGATIVE")], one)
        for k, (sentence, subject, attribute, polarity) in enumerate(HOMONYMS):
            self.injected_review("SAFETY_HOMONYM", self.rng.choice(self.products), (datetime(2025, 6, 1, 10, tzinfo=KST) + timedelta(days=k * 9)),
                                 [(sentence, subject, attribute, polarity)])

    def injected_chat(self, label: str, at: datetime, reason: tuple) -> None:
        person = self.rng.choice(self.persons)
        chat_id = f"ch-{len(self.chats) + 1:04d}"
        contact = self.interaction_contact(person)
        messages = [{"senderType": "CUSTOMER", "body": reason[0], "sentAt": iso(at)},
                    {"senderType": "AGENT", "body": "확인 후 안내드리겠습니다", "sentAt": iso(at + timedelta(minutes=5))}]
        chat = {"sourceChatId": chat_id, "sourceCustomerId": contact, "sourceOrderId": None, "contactReasonCode": reason[4],
                "closedAt": iso(at + timedelta(hours=1)), "messages": messages}
        self.gold[sha256(reason[0].encode("utf-8"))] = [{"quote": reason[0], "subjectType": reason[1], "attribute": reason[2],
                                                         "polarity": reason[3]}]
        self.chats.append(chat)
        self.injected.setdefault(label, []).append(f"chat:{chat_id}")

    def interaction_contact(self, person: dict) -> str:
        ref = f"i-{person['id']}"
        if not any(c["sourceCustomerId"] == ref for c in self.interaction_customers):
            record = {"sourceCustomerId": ref, "recordKind": "CONTACT", "displayName": person["name"], "email": person["email"],
                      "phone": None}
            self.interaction_customers.append(record)
            self.truth[f"INTERACTION:{ref}"] = person["id"]
        return ref

    def build_chats(self) -> None:
        # 외부 상담 기록 약 120건. 공용 이메일로만 상담하는 비회원 가족(인물 5%)은 가족의 이메일로 상담한다
        for k in range(120 - len(self.chats)):
            person = self.rng.choice(self.persons)
            at = START + timedelta(days=self.rng.randrange(0, 720), hours=self.rng.randrange(9, 20))
            reason = self.rng.choice(CHAT_REASONS)
            contact = self.interaction_contact(person)
            chat = {"sourceChatId": f"ch-{len(self.chats) + 1:04d}", "sourceCustomerId": contact, "sourceOrderId": None,
                    "contactReasonCode": reason[4], "closedAt": iso(at + timedelta(hours=1)),
                    "messages": [{"senderType": "CUSTOMER", "body": reason[0], "sentAt": iso(at)},
                                 {"senderType": "AGENT", "body": "확인해 드릴게요", "sentAt": iso(at + timedelta(minutes=3))}]}
            self.gold[sha256(reason[0].encode("utf-8"))] = [{"quote": reason[0], "subjectType": reason[1], "attribute": reason[2],
                                                             "polarity": reason[3]}]
            self.chats.append(chat)
        families = self.rng.sample(self.persons[260:], 15)
        for person in families:
            relative = self.rng.choice(self.persons[:260])
            ref = self.interaction_contact(person)  # 상담 고객 레코드가 없으면 만든다
            for record in self.interaction_customers:
                if record["sourceCustomerId"] == ref:
                    record["email"] = relative["email"]
                    self.scenarios.setdefault("familyGuestSharedEmailContact", []).append(f"INTERACTION:{ref}")
        # 데모 고객: RelayOps 고유 키 연결(D12)
        self.interaction_customers.append({"sourceCustomerId": "demo-customer-1", "recordKind": "CONTACT", "displayName": "김민지",
                                           "email": None, "phone": None})
        self.truth["INTERACTION:demo-customer-1"] = "DEMO-1"

    # ── 출력 ─────────────────────────────────────────────────────
    def build(self) -> None:
        self.build_products()
        self.build_persons()
        self.build_crm()
        self.build_orders()
        self.build_injected()
        self.build_chats()
        self.injected.pop("_all", None)

    def files(self) -> dict[str, bytes]:
        orders = sorted(({k: v for k, v in o.items() if not k.startswith("_")} for o in self.orders), key=lambda o: o["sourceOrderId"])
        reviews = sorted(self.reviews, key=lambda r: r["sourceReviewId"])
        batch = f"world-v1-{self.seed}"
        return {
            "batches/1-crm.json": dump({"sourceSystem": "CRM", "batchKey": f"{batch}-crm", "customers": self.crm}),
            "batches/2-commerce.json": dump({"sourceSystem": "COMMERCE", "batchKey": f"{batch}-commerce", "products": self.products,
                                             "customers": sorted(self.commerce_customers, key=lambda c: c["sourceCustomerId"]),
                                             "orders": orders, "reviews": reviews}),
            "batches/3-interaction.json": dump({"sourceSystem": "INTERACTION", "batchKey": f"{batch}-interaction",
                                                "customers": sorted(self.interaction_customers, key=lambda c: c["sourceCustomerId"]),
                                                "chats": self.chats}),
            "answers/identity.json": dump({"truth": self.truth, "scenarios": {k: sorted(v) for k, v in self.scenarios.items()}}),
            "answers/injected.json": dump(self.injected),
            "answers/gold.json": dump(self.gold),
        }

    def counts(self) -> dict[str, int]:
        texts = sum(1 for o in self.orders for key in ("cancellation", "return") if o.get(key, {}).get("reasonText"))
        return {"persons": len(self.persons), "products": len(self.products), "crmCustomers": len(self.crm),
                "commerceCustomers": len(self.commerce_customers), "interactionCustomers": len(self.interaction_customers),
                "orders": len(self.orders), "reviews": len(self.reviews),
                "reviewsWithText": sum(1 for r in self.reviews if r.get("text")), "reasonTexts": texts,
                "chats": len(self.chats), "goldTexts": len(self.gold)}


def generate(seed: int, out: Path) -> dict:
    world = World(seed)
    world.build()
    files = world.files()
    for name, data in files.items():
        path = out / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    manifest = {"generator": GENERATOR_VERSION, "seed": seed, "period": [iso(START), iso(END)], "counts": world.counts(),
                "files": {name: sha256(data) for name, data in sorted(files.items())}}
    (out / "manifest.json").write_bytes(dump(manifest))
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", type=int, default=20261006)
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--manifest-copy", type=Path, default=None, help="저장소에 남길 manifest 사본 경로")
    args = parser.parse_args()
    out = args.out or Path("data/world") / str(args.seed)
    manifest = generate(args.seed, out)
    if args.manifest_copy:
        args.manifest_copy.parent.mkdir(parents=True, exist_ok=True)
        args.manifest_copy.write_bytes(dump(manifest))
    print(json.dumps(manifest["counts"], ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
