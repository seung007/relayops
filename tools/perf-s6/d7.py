"""S6 D7: 회사별 정책 10·1,000·10,000개 색인(실제 Python 서비스, 서비스 토큰). 합성 정책 문서만 쓴다.
판 만들기 시간, 같은 판 검색 지연(50회), 새 판을 만드는 동안 사용 중 판 검색 지연, 다른 회사 근거 0, 근거 없는 질문 거절, 프로세스 메모리를 남긴다.
문서 수만으로 답변 정확성을 검증하지 않는다(정확성은 기존 근거·관련성 시험이 맡음).
  apps/ai 에서: .venv/bin/python -I ../../tools/perf-s6/d7.py <결과 JSON>
"""
import json, os, statistics, subprocess, sys, tempfile, threading, time, urllib.request

sys.path.insert(0, os.getcwd())
from app.contracts.models import PolicyDocument  # noqa: E402
from app.retrieval import manifest_digest  # noqa: E402

OUT = sys.argv[1]
TOKEN = "d7-local-token-0123456789"
PORT = 18998
tmp = tempfile.mkdtemp(prefix="relayops-d7-")
env = dict(os.environ, RELAYOPS_AI_INTERNAL_CREDENTIALS=f"{TOKEN}=*", RELAYOPS_POLICY_INDEX_PATH=os.path.join(tmp, "policy-index.db"), AI_PROVIDER="local")
proc = subprocess.Popen([sys.executable, "-m", "uvicorn", "app.main:app", "--port", str(PORT)], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def call(method, path, body=None):
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}{path}", method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"content-type": "application/json", "x-relayops-service-token": TOKEN})
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=600) as res:
            return res.status, json.loads(res.read() or b"{}"), (time.perf_counter() - t0) * 1000
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}"), (time.perf_counter() - t0) * 1000


for _ in range(100):
    try:
        if call("GET", "/health")[0] == 200:
            break
    except OSError:
        time.sleep(0.3)


def rss_mb():
    with open(f"/proc/{proc.pid}/status") as f:
        return next(int(l.split()[1]) for l in f if l.startswith("VmRSS")) // 1024


def docs(org_tag, n, offset=0):
    out = []
    for i in range(n):
        k = offset + i
        body = (f"{org_tag} 회사 운영 규정 {k}번. 규정코드 {org_tag}{k:05d} 적용 대상은 소모품 재구매 고객이며 교환은 수령 후 7일 안에 신청한다. "
                f"배송비는 단순 변심이면 고객이 부담하고 상품 하자이면 회사가 부담한다. 예외 조항 {k % 17}번은 관리자 승인 뒤 적용한다. " * 3)
        out.append(PolicyDocument(policy_id=k + 1, policy_version_id=k + 1, version="1", title=f"{org_tag} 규정 {k}", body=body, source_ref=f"synthetic/{org_tag}/{k}"))
    return out


def build(org, gen, policies):
    payload = {"manifestDigest": manifest_digest(policies), "expectedDocumentCount": len(policies),
               "policies": [p.model_dump(by_alias=True) for p in policies]}
    status, body, ms = call("PUT", f"/ai/policy-generations/{org}/{gen}", payload)
    return status, body.get("status"), body.get("documentCount"), ms


def search(org, gen, query):
    status, body, ms = call("POST", "/ai/policy-search", {"organizationId": org, "generationId": gen, "query": query, "limit": 3})
    return status, body, ms


def pct(xs, p):
    s = sorted(xs)
    return s[min(len(s) - 1, max(0, int(round(p / 100 * len(s))) - 1))]


result = {"rss_start_mb": rss_mb(), "sizes": []}
# 작은 회사 B: 정책 10개(다른 회사 근거 확인용)
result["small_company"] = build("B", "b-g1", docs("B", 10))
for n in (10, 1000, 10000):
    g1, g2 = f"a{n}-g1", f"a{n}-g2"
    built = build("A", g1, docs("A", n))
    lat = [search("A", g1, f"규정코드 A{(i * 37) % n:05d} 교환 신청 기한")[2] for i in range(50)]
    hit = search("A", g1, f"규정코드 A{n // 2:05d}")[1]
    # 다른 회사: B 판에서 A만의 규정코드를 찾으면 근거 0
    cross = search("B", "b-g1", f"규정코드 A{n // 2:05d} 교환 신청 기한")[1]
    cross_a = search("B", f"a{n}-g1", "교환 신청 기한 배송비 부담")
    noevidence = search("A", g1, "우주 정거장 궤도 수정 절차 연료 계산")[1]
    # 새 판(g2)을 만드는 동안 사용 중 판(g1) 검색 지연
    during, done = [], threading.Event()
    def searcher():
        while not done.is_set():
            during.append(search("A", g1, "교환 신청 기한 배송비 부담")[2])
    th = threading.Thread(target=searcher); th.start()
    built2 = build("A", g2, docs("A", n, offset=n))
    done.set(); th.join()
    entry = {"documents": n, "build": {"http": built[0], "status": built[1], "count": built[2], "ms": round(built[3])},
             "search_ms": {"p50": round(statistics.median(lat), 1), "p95": round(pct(lat, 95), 1), "max": round(max(lat), 1)},
             "expected_hit_found": any(e["sourceRef"].startswith(f"synthetic/A/{n // 2}#") for e in hit.get("evidence", [])),
             "expected_hit_rank": next((i + 1 for i, e in enumerate(hit.get("evidence", [])) if e["sourceRef"].startswith(f"synthetic/A/{n // 2}#")), None),
             "b_search_evidence_from_a": sum(1 for e in cross.get("evidence", []) if e["sourceRef"].startswith("synthetic/A/")),
             "b_search_evidence_total": len(cross.get("evidence", [])),
             "b_asks_a_generation": {"http": cross_a[0], "evidence": len(cross_a[1].get("evidence", []))},
             "no_evidence_query": {"evidence": len(noevidence.get("evidence", [])), "rejected": noevidence.get("rejectedCount")},
             "rebuild_while_serving": {"build_ms": round(built2[3]), "status": built2[1], "searches": len(during),
                                       "search_p95_ms": round(pct(during, 95), 1) if during else None, "search_max_ms": round(max(during), 1) if during else None},
             "rss_mb": rss_mb(), "index_file_mb": round(os.path.getsize(env["RELAYOPS_POLICY_INDEX_PATH"]) / 1048576, 1)}
    result["sizes"].append(entry)
    print(json.dumps(entry, ensure_ascii=False), flush=True)
proc.terminate()
json.dump(result, open(OUT, "w"), ensure_ascii=False, indent=1)
