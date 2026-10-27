"""S6 D1 독립 정답: 설계서 2부 1장(고객 생애 단계 계산)의 문장만으로 단계를 계산해 발행된 상태와 비교한다.
Java 코드·Java가 저장한 상점 주기 행을 읽지 않는다. 원장 표(orders·payments·order_returns)와 실행 행의 기준 시각·설정 복사본만 읽는다.
사용: python3 -I verify.py <psql 명령 문자열> <회사 이름> <결과 JSON 경로>
"""
import csv, io, json, math, statistics, subprocess, sys
from collections import defaultdict
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo

PSQL, ORG_NAME, OUT = sys.argv[1], sys.argv[2], sys.argv[3]

def rows(sql):
    out = subprocess.run(PSQL.split() + ["-c", f"COPY ({sql}) TO STDOUT WITH CSV HEADER"], check=True, capture_output=True, text=True).stdout
    return list(csv.DictReader(io.StringIO(out)))

def ts(v):
    return datetime.fromisoformat(v.replace(" ", "T") + (":00" if v[-3] in "+-" else ""))

org = rows(f"SELECT id FROM organizations WHERE name = '{ORG_NAME}'")[0]["id"]
run = rows(f"""SELECT r.id, r.basis_date, r.as_of_at, r.settings_snapshot FROM customer_state_runs r
               JOIN crm_state_active_runs a ON a.state_run_id = r.id WHERE r.organization_id = {org} ORDER BY r.basis_date DESC LIMIT 1""")[0]
cfg = json.loads(run["settings_snapshot"])
ZONE = ZoneInfo(cfg["timezone"]); MULT = cfg["churnMultiplier"]; NEW_DAYS = cfg["newDays"]; DEFAULT_S = cfg["defaultStoreCycleDays"]
d = date.fromisoformat(run["basis_date"]); as_of = ts(run["as_of_at"])

# 유효 주문(용어 표 n): 결제 성공, 취소·전액 환불 제외. 원장 대응[추론]: 주문 PAID, 결제 행이 있으면 PAID, 반품 환불 시각 없음.
orders = rows(f"""SELECT o.id, o.customer_id, o.status, o.ordered_at,
                    (SELECT string_agg(p.status, ',') FROM payments p WHERE p.order_id = o.id AND p.organization_id = o.organization_id) AS pay,
                    (SELECT bool_or(r.refunded_at IS NOT NULL) FROM order_returns r WHERE r.order_id = o.id AND r.organization_id = o.organization_id) AS refunded
                  FROM orders o WHERE o.organization_id = {org}""")
valid = defaultdict(list)   # customer -> [(paid_at, order_id, 구매일)]
invalid_after = defaultdict(list)
future = 0
for o in orders:
    at = ts(o["ordered_at"])
    ok = o["status"] == "PAID" and all(p == "PAID" for p in (o["pay"] or "PAID").split(",")) and o["refunded"] != "t"
    if at > as_of:            # 미래 결제 시각은 격리(상태10)
        future += ok; continue
    if ok: valid[int(o["customer_id"])].append((at, int(o["id"]), at.astimezone(ZONE).date()))
    else: invalid_after[int(o["customer_id"])].append((at, int(o["id"])))
for v in valid.values(): v.sort()

# 상점 평균 주기 s(D): 구매일이 [D-365, D-1] 안, 같은 고객의 서로 다른 구매일 중 연속한 두 날짜가 모두 기간 안이면 그 차이. 산술평균 올림, 하한 7, 간격 < 30이면 기본값.
dates_all = {c: sorted({x[2] for x in v}) for c, v in valid.items()}
# 연속한 두 구매일 쌍을 한 번 모아 두고 날짜마다 "두 날짜 모두 기간 안"인 쌍만 고른다(기간이 이어진 구간이라 기간 안 부분 목록의 연속 쌍과 같음).
import numpy as np
_pairs = [(a.toordinal(), b.toordinal()) for ds in dates_all.values() for a, b in zip(ds, ds[1:])]
PA = np.array([p[0] for p in _pairs], dtype=np.int64); PB = np.array([p[1] for p in _pairs], dtype=np.int64)
s_cache = {}
def s_at(D):
    if D not in s_cache:
        lo, hi = (D - timedelta(days=365)).toordinal(), (D - timedelta(days=1)).toordinal()
        mask = (PA >= lo) & (PB <= hi)
        k = int(mask.sum())
        s_cache[D] = DEFAULT_S if k < 30 else max(7, -(-int((PB[mask] - PA[mask]).sum()) // k))
    return s_cache[D]

def personal_c(ds, s):
    # 개인 주기 c: 서로 다른 구매일 사이 연속 간격의 중앙값, 올림, 하한 7. 구매일이 1개뿐이면 c = s.
    if len(ds) < 2: return s
    return max(7, math.ceil(statistics.median([(b - a).days for a, b in zip(ds, ds[1:])])))

def returned_now(events, prior_last_id, D):
    # 상태표 2: 유효한 복귀 사건이 있고 시작일 <= D <= return_until, 복귀 시작 주문 뒤 다른 유효 주문 없음(= 시작 주문이 마지막 주문)
    return any(e["order"] == prior_last_id and e["start"] <= D <= e["until"] for e in events)

def classify(prior, D, s, events):
    n = len(prior)
    if n == 0: return "SIGNED_UP_ONLY"
    if returned_now(events, prior[-1][1], D): return "RETURNED"
    ds = sorted({x[2] for x in prior}); e = (D - ds[-1]).days; H = s * MULT
    if e > H: return "CHURNED"
    if n == 1: return "NEW" if e <= max(NEW_DAYS, s) else "OVERDUE_FIRST"
    return "ACTIVE" if e <= personal_c(ds, s) else "OVERDUE_REPEAT"

def reference(customer):
    v = [x for x in valid.get(customer, []) if x[2] <= d]
    events = []
    # 복귀 판정: (paid_at, order_id) 순서로 각 주문 o(구매일 D)마다 o보다 앞선 주문만으로 1~3 상태를 계산, 이탈이면 복귀 사건.
    for i in range(1, len(v)):
        D = v[i][2]; prior = v[:i]; s = s_at(D)
        if classify(prior, D, s, events) == "CHURNED":
            c = personal_c(sorted({x[2] for x in prior}), s)
            events.append({"order": v[i][1], "start": D, "until": D + timedelta(days=c)})
    return classify(v, d, s_at(d), events), events, v

published = {int(r["customer_id"]): r["stage"] for r in rows(f"SELECT customer_id, stage FROM customer_state_values WHERE state_run_id = {run['id']}")}
targets = [int(r["id"]) for r in rows(f"SELECT id FROM customers WHERE organization_id = {org} AND external_key LIKE 's6-%'")]

stats = defaultdict(int); stats["mismatches"] = 0; mismatches = []
for c in targets:
    stage, events, v = reference(c)
    stats["compared"] += 1; stats[f"stage_{stage}"] += 1
    if len(events) >= 2: stats["multi_return_events"] += 1
    if events and any(e2["start"] <= events[j]["until"] for j in range(len(events)) for e2 in events[j + 1:]): stats["overlapping_return_windows"] += 1
    if stage == "RETURNED":
        last_day = [x for x in v if x[2] == v[-1][2]]
        if len(last_day) > 1: stats["returned_with_same_day_orders"] += 1
    if events and v and events[-1]["order"] != v[-1][1] and v[-1][2] == events[-1]["start"]: stats["return_ended_by_same_day_later_order"] += 1
    if events and any(at > next(x[0] for x in v if x[1] == events[-1]["order"]) for at, _ in invalid_after.get(c, [])):
        stats["invalid_order_after_return_start"] += 1
        if stage == "RETURNED": stats["returned_kept_despite_invalid_later_order"] += 1
    if published.get(c) != stage:
        stats["mismatches"] += 1
        if len(mismatches) < 10: mismatches.append({"customer": c, "published": published.get(c), "reference": stage})
stats["missing_published"] = sum(1 for c in targets if c not in published)
stats["future_quarantined_valid_orders"] = future
result = {"run": run["id"], "basis_date": str(d), "settings": cfg, "store_cycle_today": s_at(d), **stats, "mismatch_samples": mismatches}
json.dump(result, open(OUT, "w"), ensure_ascii=False, indent=1)
print(json.dumps({k: result[k] for k in result if k != "settings"}, ensure_ascii=False))
