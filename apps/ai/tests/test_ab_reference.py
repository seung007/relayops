"""문구 A/B 승리 확률·사후 95% 구간 기준값(설계서 2부 5장 "문구·혜택 A/B", 시험표 AB7).

Java(`AbStatistics`)는 닫힌 식으로 계산하고, 여기서는 scipy 수치 적분과 분위수로 같은 입력의 기준값을 만든다.
운영 의존성이 아니라 대조용이다. 기준값 파일은 Java 시험이 읽는다.
다시 만들기: `uv run python tests/test_ab_reference.py`
"""
import json
from pathlib import Path

from scipy import integrate, stats

FIXTURE = Path(__file__).resolve().parents[2] / "backend/src/test/resources/ab/win-probability-reference.json"

# (A 전환, A 고객, B 전환, B 고객): AB1·AB3·AB8과 0전환·전원 전환·불균형·큰 표본
CASES = [
    (60, 600, 90, 600),
    (30, 400, 36, 400),
    (4, 600, 5, 600),
    (0, 1, 0, 1),
    (1, 2, 0, 3),
    (3, 3, 0, 5),
    (10, 50, 3, 700),
    (200, 1000, 230, 1000),
    (90, 600, 60, 600),
]


def reference(xa, na, xb, nb):
    a_a, b_a, a_b, b_b = 1 + xa, 1 + na - xa, 1 + xb, 1 + nb - xb
    win, _ = integrate.quad(lambda x: stats.beta.pdf(x, a_b, b_b) * stats.beta.cdf(x, a_a, b_a), 0, 1,
                            epsabs=1e-13, epsrel=1e-12, limit=500, points=[xa / na, xb / nb])
    return {
        "conversionsA": xa, "customersA": na, "conversionsB": xb, "customersB": nb,
        "winProbabilityB": win,
        "intervalA": [stats.beta.ppf(0.025, a_a, b_a), stats.beta.ppf(0.975, a_a, b_a)],
        "intervalB": [stats.beta.ppf(0.025, a_b, b_b), stats.beta.ppf(0.975, a_b, b_b)],
    }


def build():
    return {"method": "scipy.integrate.quad(beta.pdf_B * beta.cdf_A) and beta.ppf", "cases": [reference(*c) for c in CASES]}


def test_fixture_matches_scipy():
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    fresh = build()
    assert len(saved["cases"]) == len(fresh["cases"])
    for s, f in zip(saved["cases"], fresh["cases"]):
        assert abs(s["winProbabilityB"] - f["winProbabilityB"]) < 1e-9
        for key in ("intervalA", "intervalB"):
            assert all(abs(x - y) < 1e-9 for x, y in zip(s[key], f[key]))


if __name__ == "__main__":
    FIXTURE.write_text(json.dumps(build(), indent=2) + "\n", encoding="utf-8")
    print(FIXTURE)
