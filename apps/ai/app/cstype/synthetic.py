"""상담 유형 분류용 합성 문의(설계서 5부 3장 "데이터"). 모든 문장과 정답은 "합성·임시 정답"이다.

- 유형마다 상황 계열(family) 6개. 계열 하나가 같은 상황을 말하는 표현 묶음이고, 학습·검증·시험은 계열 단위로 나눈다
  (같은 계열의 변형 문장이 여러 분할에 들어가 성능이 부풀지 않게).
- 계열 안에서는 상품·인사말·끝맺음·말투·띄어쓰기·오타·두 번째 의도 덧붙이기를 정해진 난수로 바꾼다.
- 시드가 같으면 같은 데이터가 나온다. 사람이 확정한 정답과 섞지 않는다.
"""

from __future__ import annotations

import hashlib
import json
import random
from dataclasses import asdict, dataclass

from app.cstype.labels import LABELS, UNKNOWN

GENERATOR_VERSION = "cstype-synthetic-v1"

ITEMS = ["원피스", "운동화", "청소기", "샴푸", "프라이팬", "니트", "가습기", "선크림", "커피머신", "패딩", "블루투스 이어폰", "견과류 세트",
         "에어프라이어", "수건 세트", "책상", "유아 의자", "립스틱", "전기포트", "캠핑 의자", "청바지"]

# 유형마다 상황 계열 6개. {item}은 상품 이름으로 바뀐다.
FAMILIES: dict[str, list[str]] = {
    "A1": ["상세페이지 사진이랑 받은 {item} 색이 완전히 달라요", "광고에는 정품 가죽이라더니 {item} 재질이 합성이에요",
           "설명에 있던 기능이 {item}에 아예 없어요", "모델 컷이랑 실제 {item} 디자인이 다르게 왔어요",
           "용량이 표기된 것보다 {item}가 훨씬 작아요", "후기 사진이랑 상품 설명이 실제 {item}와 너무 달라서 속은 느낌이에요"],
    "A2": ["결제할 때 {item} 가격이 화면이랑 다르게 찍혔어요", "주문 다음날 {item} 가격이 내려갔는데 차액 돌려주나요",
           "쿠폰 적용가로 보였는데 {item} 결제는 정가로 됐어요", "장바구니 가격이랑 {item} 최종 결제 금액이 안 맞아요",
           "할인 표시가 있었는데 {item} 할인이 안 들어갔어요", "같은 {item}인데 앱이랑 웹 가격이 달라서 차액 요청합니다"],
    "A3": ["라이브방송에서 산 {item} 특가 조건이 이상해요", "공동구매로 산 {item} 교환은 어디에 말해야 하나요",
           "해외구매대행으로 산 {item} 통관이 막혔대요", "중고거래 앱 연계로 산 {item} 판매자가 누군지 모르겠어요",
           "SNS 마켓에서 산 {item} 영수증을 안 줘요", "오픈마켓 입점 판매자 {item} 주문인데 본사랑 다르게 처리돼요"],
    "B1": ["{item} 주문한 지 일주일인데 아직 출고 전이에요", "배송 예정일 지났는데 {item}가 안 와요",
           "{item} 언제 도착하나요 너무 늦어지네요", "송장은 나왔는데 {item} 배송 조회가 며칠째 그대로예요",
           "오늘 도착이라더니 {item} 배송이 또 미뤄졌어요", "선물용 {item}인데 날짜 맞춰 오나요 아직 소식이 없어요"],
    "B2": ["배송 완료라고 뜨는데 {item}를 못 받았어요", "문 앞에 뒀다는데 {item} 박스가 없어요",
           "택배기사님이 다른 집에 {item}를 놓고 간 것 같아요", "{item} 택배가 중간에 사라졌대요 분실 처리 어떻게 하죠",
           "경비실에도 없고 {item} 행방을 몰라요", "배송완료 사진이 우리집이 아니에요 {item} 어디 갔나요"],
    "B3": ["{item} 박스가 찌그러져서 왔고 안에 제품도 깨졌어요", "배송 중에 {item}가 파손돼서 도착했어요",
           "{item} 포장이 젖어서 왔고 제품이 상했어요", "택배 받자마자 보니 {item}에 금이 가 있어요",
           "{item} 유리 부분이 깨진 채로 배송됐어요", "상자 모서리가 터져서 {item}가 긁혀서 왔어요"],
    "B4": ["{item} 세트인데 구성품 하나가 빠져 있어요", "주문한 거랑 다른 {item}가 왔어요",
           "{item} 색상 다른 게 배송됐어요", "부속품 충전기가 {item} 박스에 없어요",
           "두 개 시켰는데 {item}가 하나만 왔어요", "사이즈 M 시켰는데 {item} L 사이즈가 들어 있어요"],
    "B5": ["무료배송이라더니 {item} 배송비가 따로 결제됐어요", "{item} 도서산간 추가 배송비가 너무 비싸요",
           "합배송인데 {item} 배송비가 두 번 나갔어요", "{item} 반품 아닌데 왕복 배송비를 내라네요",
           "배송비 조건이 {item} 결제 화면이랑 달라요", "{item} 묶음배송 안 해줘서 배송비만 늘었어요"],
    "C1": ["{item} 마음이 바뀌어서 반품하고 싶어요", "{item} 사이즈가 작아서 반품할게요",
           "생각했던 거랑 달라서 {item} 단순변심 반품 가능한가요", "{item} 안 쓰고 그대로인데 반품 신청하려고요",
           "{item} 핏이 안 맞아서 다른 사이즈로 바꾸거나 반품하고 싶어요", "충동구매한 {item} 돌려보내도 되나요"],
    "C2": ["{item} 반품 보냈는데 사용 흔적 있다고 거부당했어요", "택 뗐다고 {item} 반품을 안 받아준대요",
           "{item} 포장 뜯었다는 이유로 반품 불가라는데 말이 되나요", "판매자가 {item} 훼손됐다고 반품 거절했어요",
           "검수에서 {item} 오염이라며 반송한대요 저는 안 썼어요", "{item} 반품 기간 안에 보냈는데 기간 지났다고 거부해요"],
    "C3": ["{item} 반품비가 왜 이렇게 비싸요", "{item} 불량인데 반품 배송비를 저한테 내라고 해요",
           "{item} 반품하는데 추가 비용을 청구했어요", "{item} 왕복 택배비 말고 검수비까지 받는대요",
           "{item} 교환 배송비 부담을 누가 하나요", "초기불량 {item}인데 반품비 차감하고 환불한대요"],
    "C4": ["{item} 반품 완료됐는데 환불이 아직 안 들어왔어요", "환불이 언제 들어오나요 {item} 반품한 지 2주예요",
           "{item} 카드 취소가 안 됐어요", "{item} 환불을 포인트로 준다는데 현금으로 받고 싶어요",
           "{item} 부분 환불 금액이 이상해요", "무통장으로 결제한 {item} 환불 계좌는 어디에 적나요"],
    "C5": ["{item} 반품하는데 사은품도 같이 보내야 하나요", "사은품을 써버렸는데 {item} 반품이 되나요",
           "{item} 사은품 반환 안 하면 돈을 내라네요", "사은품 포장을 뜯었는데 {item} 반품 가능한가요",
           "{item} 증정품 값을 환불에서 빼겠대요", "사은품 잃어버렸는데 {item} 반품할 수 있나요"],
    "C6": ["{item} 판매자랑 연락이 안 돼요", "{item} 문의를 남겨도 판매자가 답이 없어요",
           "판매자 전화번호가 없는 번호래요 {item} 어떻게 하죠", "{item} 판매자가 사라진 것 같아요 폐업했나요",
           "일주일째 {item} 판매자 답장이 없어요", "{item} 판매자 메일도 반송되고 연락 방법이 없어요"],
    "D1": ["받자마자 {item} 전원이 안 켜져요", "{item} 처음 써보는데 소리가 이상하게 나요 불량 같아요",
           "새 {item}인데 박음질이 다 풀려 있어요", "{item} 개봉하니 부품이 덜그럭거려요 제조 불량인가요",
           "{item} 처음부터 작동이 안 돼요", "새로 산 {item}에 얼룩이랑 흠집이 처음부터 있었어요"],
    "D2": ["{item} 한 번 세탁했더니 줄어들었어요 하자 아닌가요", "{item} 몇 번 신었는데 밑창이 떨어졌어요",
           "{item} 사용 중에 갑자기 고장났는데 제 잘못이래요", "세탁 표시대로 빨았는데 {item} 색이 빠졌어요",
           "{item} 쓰다가 갈라졌는데 소비자 과실이라고 해요", "{item} 두 달 썼는데 보풀이 심해요 품질 문제 아닌가요"],
    "D3": ["{item} 무상 수리 기간이 얼마예요", "{item} 수리 말고 교환 받을 수 있나요",
           "{item} 같은 고장이 세 번째인데 환불 기준이 어떻게 되나요", "{item} 수리비가 너무 많이 나와요 기준이 뭔가요",
           "{item} 부품이 없어서 수리 못 한대요 환급 되나요", "{item} 교환이랑 환불 중에 뭐가 되는지 기준 알려주세요"],
    "D4": ["{item} 설치기사님이 설치하다가 벽을 깨뜨렸어요", "설치 중에 {item}가 파손됐어요",
           "{item} 설치하면서 바닥에 흠집이 났어요", "설치기사가 {item} 연결하다 부품을 부러뜨렸어요",
           "{item} 조립 설치 서비스 받았는데 설치 중에 망가졌어요", "{item} 설치 후에 보니 기사님이 긁어놨어요"],
    "D5": ["{item} 바르고 얼굴에 두드러기가 났어요", "{item} 먹고 배탈이 났어요",
           "{item}에서 이물질이 나왔어요", "{item} 쓰고 피부가 따갑고 빨개졌어요",
           "유통기한 지난 {item}가 왔어요 먹어도 되나요", "아이가 {item} 쓰고 발진이 생겼어요 성분이 뭐예요"],
    "D6": ["사은품으로 받은 {item}가 고장났어요", "증정품 {item}가 불량이에요 교환되나요",
           "사은품 {item}가 깨져서 왔어요", "덤으로 준 {item}가 작동을 안 해요",
           "이벤트 사은품 {item}가 하자가 있어요", "사은품 {item}도 a/s 받을 수 있나요 고장났어요"],
    "D7": ["세탁소에 맡긴 {item}가 망가져서 왔어요", "연계 세탁 서비스 이용했는데 {item}가 줄었어요",
           "{item} 세탁 맡겼더니 색이 변했어요 세탁소 책임인가요", "제휴 세탁업체가 {item}를 훼손했어요",
           "세탁 후 {item}에 구멍이 났어요 업체는 원래 그랬대요", "{item} 클리닝 맡겼다가 단추가 다 없어졌어요"],
    "E1": ["{item} 가품 같아요 정품 맞나요", "{item} 정품 인증이 안 돼요",
           "{item} 시리얼 넘버가 조회가 안 돼요 짝퉁 아닌가요", "매장 {item}랑 비교해보니 가짜 같아요",
           "{item} 로고 마감이 이상해요 정품 확인해주세요", "{item} 정품 보증서가 없어요 진품인지 의심돼요"],
    "E2": ["{item} 주문 취소하는데 위약금을 내라고 해요", "{item} 계약 해지하면 위약금이 얼마예요",
           "제작 들어갔다고 {item} 취소 수수료를 받는대요", "{item} 렌탈 중도 해지 위약금이 너무 커요",
           "{item} 예약 취소했더니 계약금을 안 돌려줘요", "{item} 맞춤 주문 취소 위약금 기준이 궁금해요"],
    "E3": ["상품권으로 {item} 결제가 안 돼요", "{item} 사고 남은 상품권 잔액 환급 되나요",
           "모바일 상품권 유효기간이 지났는데 {item} 살 수 있나요", "상품권 결제한 {item} 환불은 어떻게 받나요",
           "기프티콘으로 {item} 교환하려는데 사용 불가래요", "상품권 잔액 60% 썼는데 {item} 나머지 현금으로 받을 수 있나요"],
    "E4": ["주문 안 한 {item} 결제가 됐어요", "{item} 결제가 두 번 됐어요",
           "{item} 정기결제 해지했는데 또 빠져나갔어요", "모르는 {item} 대금이 카드에 청구됐어요",
           "{item} 무료체험이라더니 결제됐어요", "{item} 취소했는데 대금이 계속 청구돼요"],
    "E5": ["중학생 아이가 제 카드로 {item}를 샀어요 취소되나요", "미성년자가 부모 동의 없이 {item}를 주문했어요",
           "고등학생 아들이 {item} 할부 계약을 했어요", "아이가 게임하다 {item} 결제를 했어요 미성년자 취소 원해요",
           "열다섯 살 딸이 {item} 구매했는데 법정대리인 취소할게요", "초등학생이 몰래 {item}를 샀어요 환불 요청합니다"],
    "E6": ["{item} 약관에 환불 불가라고 적혀 있는데 유효한가요", "판매자 면책 조항 때문에 {item} 보상 못 받는대요",
           "{item} 이용약관이 너무 일방적이에요", "{item} 약관에 책임 없다고 되어 있는데 맞나요",
           "구매 약관에 {item} 하자도 교환 안 된다고 써있어요", "{item} 약관 변경을 동의 없이 했어요"],
    UNKNOWN: ["안녕하세요 문의드립니다", "확인 좀 부탁드려요", "상담원 연결해주세요", "저번에 말씀드린 건 어떻게 됐나요",
              "여보세요 답변 기다리고 있어요", "궁금한 게 있는데요"],
}

OPENERS = ["", "", "안녕하세요 ", "저기요 ", "문의드려요 ", "급해요 ", "안녕하세요 고객입니다 ", "어제 주문한 사람인데요 "]
CLOSERS = ["", "", " 빨리 답 주세요", " 확인 부탁드립니다", " 어떻게 해야 하나요?", " ㅠㅠ", " 답변 기다릴게요", "!!", " 처리해주세요"]
SECONDARY = {  # 두 번째 의도(짧게). 정답은 첫 의도.
    "B1": "그리고 배송도 늦었어요", "C4": "환불도 빨리 해주세요", "C1": "안 되면 반품할게요", "E4": "결제도 이상하고요",
    "D1": "불량인 것 같기도 하고요", "B5": "배송비도 아깝네요",
}
TYPO_SWAPS = [("요", "여"), ("습니다", "슴다"), ("어요", "어여"), ("해주세요", "해주세여"), ("는데", "는대"), ("안 ", "않"), ("돼", "되")]


@dataclass(frozen=True)
class Example:
    text: str
    label: str
    family: str
    synthetic: bool = True


def _vary(text: str, rng: random.Random) -> str:
    if rng.random() < 0.3:
        old, new = rng.choice(TYPO_SWAPS)
        text = text.replace(old, new, 1)
    if rng.random() < 0.2:
        text = text.replace(" ", "", rng.randint(1, 3))
    if rng.random() < 0.15:
        text = text.replace(" ", "  ", 1)
    return text


def generate(seed: int = 20261026, per_family: int = 40) -> list[Example]:
    rng = random.Random(seed)
    examples: list[Example] = []
    for label in LABELS:
        for index, template in enumerate(FAMILIES[label]):
            family = f"{label}-{index}"
            seen: set[str] = set()
            attempts = 0
            while len(seen) < per_family and attempts < per_family * 20:
                attempts += 1
                core = template.format(item=rng.choice(ITEMS))
                text = rng.choice(OPENERS) + core + rng.choice(CLOSERS)
                if label != UNKNOWN and rng.random() < 0.15:
                    other = rng.choice([k for k in SECONDARY if k != label])
                    text = f"{text} {SECONDARY[other]}"
                text = _vary(text, rng)
                if text in seen:
                    continue
                seen.add(text)
                examples.append(Example(text=text, label=label, family=family))
    return examples


def split_by_family(examples: list[Example]) -> dict[str, list[Example]]:
    """계열 0~3 학습, 4 검증, 5 시험. 같은 계열은 한 분할에만 들어간다."""
    parts: dict[str, list[Example]] = {"train": [], "validation": [], "test": []}
    for example in examples:
        index = int(example.family.rsplit("-", 1)[1])
        parts["train" if index <= 3 else "validation" if index == 4 else "test"].append(example)
    return parts


def fingerprint(examples: list[Example]) -> str:
    payload = json.dumps([asdict(e) for e in examples], ensure_ascii=False, sort_keys=True).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def char_ngrams(text: str, n: int = 3) -> set[str]:
    compact = "".join(text.split())
    return {compact[i:i + n] for i in range(max(0, len(compact) - n + 1))}


def leakage(parts: dict[str, list[Example]], threshold: float = 0.8) -> dict[str, int]:
    """분할 사이 정확히 같은 문장 수와 글자 3-gram 자카드 유사도가 threshold 이상인 쌍(시험 문장 기준) 수."""
    train_texts = {e.text for e in parts["train"]}
    exact = sum(1 for split in ("validation", "test") for e in parts[split] if e.text in train_texts)
    train_grams = [char_ngrams(e.text) for e in parts["train"]]
    near = 0
    for e in parts["test"]:
        grams = char_ngrams(e.text)
        for other in train_grams:
            union = len(grams | other)
            if union and len(grams & other) / union >= threshold:
                near += 1
                break
    return {"exactDuplicates": exact, "nearDuplicateTestItems": near}
