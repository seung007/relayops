package com.relayops.crm.flow;

/**
 * 문구 A/B 판정 계산(설계서 2부 5장 "문구·혜택 A/B", D20·D29). 표본은 고객이고 사후 분포는 변형마다 Beta(1 + 전환, 1 + 비전환).
 * 승리 확률은 정수 매개변수 닫힌 식을 로그 베타로 계산해 같은 입력이면 같은 결과다. 기준값은 scipy 수치 적분(apps/ai 시험)과 대조한다.
 */
final class AbStatistics {
    static final int MIN_TOTAL_CONVERSIONS = 10;
    static final int MIN_CUSTOMERS_EXCLUSIVE = 500;
    static final double MIN_WIN_PROBABILITY_EXCLUSIVE = 0.90;
    static final double MAX_OVERLAP_EXCLUSIVE = 0.10;

    private AbStatistics() {
    }

    /** 귀속 기간이 닫힌 고객 수와 그중 전환 고객 수. */
    record Counts(int customers, int conversions) {
        double rate() {
            return customers == 0 ? Double.NaN : (double) conversions / customers;
        }
    }

    enum Kind { WINNER_SIGNIFICANT, DEADLINE_OBSERVED, KEEP_DEFAULT, CONTINUE }

    /** 판정. winner는 "A"·"B" 또는 null(기본 유지·계속). */
    record Judgement(Kind kind, String winner, Double winProbabilityB, Double overlap, double[] intervalA, double[] intervalB, String reason) {}

    /**
     * 도중이면 승자 조건을 채울 때만 승자, 아니면 계속. 최종이면 조건 충족 승자 → 관측 전환율이 높은 쪽 → 동률이거나 한 변형이 0명이면 기본 유지.
     */
    static Judgement judge(Counts a, Counts b, boolean last, String defaultVariant) {
        if (a.customers() == 0 || b.customers() == 0) {
            return new Judgement(last ? Kind.KEEP_DEFAULT : Kind.CONTINUE, last ? defaultVariant : null, null, null, null, null, "VARIANT_WITHOUT_CUSTOMERS");
        }
        double[] ia = interval(1 + a.conversions(), 1 + a.customers() - a.conversions());
        double[] ib = interval(1 + b.conversions(), 1 + b.customers() - b.conversions());
        double p = winProbability(1 + a.conversions(), 1 + a.customers() - a.conversions(), 1 + b.conversions(), 1 + b.customers() - b.conversions());
        String leader = p >= 0.5 ? "B" : "A";
        double leaderProbability = "B".equals(leader) ? p : 1 - p;
        double overlap = "B".equals(leader) ? overlap(ib, ia) : overlap(ia, ib);
        String unmet = null;
        if (a.conversions() + b.conversions() < MIN_TOTAL_CONVERSIONS) unmet = "TOTAL_CONVERSIONS_BELOW_10";
        else if (a.customers() <= MIN_CUSTOMERS_EXCLUSIVE || b.customers() <= MIN_CUSTOMERS_EXCLUSIVE) unmet = "CUSTOMERS_NOT_ABOVE_500";
        else if (!(leaderProbability > MIN_WIN_PROBABILITY_EXCLUSIVE)) unmet = "WIN_PROBABILITY_NOT_ABOVE_90";
        else if (!(overlap < MAX_OVERLAP_EXCLUSIVE)) unmet = "OVERLAP_NOT_BELOW_10";
        if (unmet == null) return new Judgement(Kind.WINNER_SIGNIFICANT, leader, p, overlap, ia, ib, "WINNER_CONDITIONS_MET");
        if (!last) return new Judgement(Kind.CONTINUE, null, p, overlap, ia, ib, unmet);
        int compare = Long.compare((long) a.conversions() * b.customers(), (long) b.conversions() * a.customers());
        if (compare == 0) return new Judgement(Kind.KEEP_DEFAULT, defaultVariant, p, overlap, ia, ib, "OBSERVED_RATES_TIED");
        return new Judgement(Kind.DEADLINE_OBSERVED, compare > 0 ? "A" : "B", p, overlap, ia, ib, unmet);
    }

    /** P(p_B > p_A) = Σ_{i=0}^{α_B−1} B(α_A+i, β_A+β_B) / ((β_B+i)·B(1+i, β_B)·B(α_A, β_A)). */
    static double winProbability(int alphaA, int betaA, int alphaB, int betaB) {
        double total = 0;
        double fixed = logBeta(alphaA, betaA);
        for (int i = 0; i < alphaB; i++) {
            total += Math.exp(logBeta(alphaA + i, betaA + betaB) - Math.log(betaB + i) - logBeta(1 + i, betaB) - fixed);
        }
        return Math.min(1, Math.max(0, total));
    }

    /** 선두 구간 중 다른 구간과 겹친 길이의 비율. */
    static double overlap(double[] leader, double[] other) {
        double shared = Math.max(0, Math.min(leader[1], other[1]) - Math.max(leader[0], other[0]));
        return shared / (leader[1] - leader[0]);
    }

    /** 사후 분포 95% 구간(2.5·97.5 백분위). */
    static double[] interval(double alpha, double beta) {
        return new double[]{quantile(alpha, beta, 0.025), quantile(alpha, beta, 0.975)};
    }

    static double quantile(double alpha, double beta, double p) {
        double low = 0;
        double high = 1;
        for (int i = 0; i < 200 && high - low > 1e-15; i++) {
            double mid = (low + high) / 2;
            if (regularizedBeta(mid, alpha, beta) < p) low = mid;
            else high = mid;
        }
        return (low + high) / 2;
    }

    /** 정규화 불완전 베타 I_x(a, b). 연분수(수정 Lentz). */
    static double regularizedBeta(double x, double a, double b) {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        double front = Math.exp(a * Math.log(x) + b * Math.log1p(-x) - logBeta(a, b));
        if (x < (a + 1) / (a + b + 2)) return front * continuedFraction(x, a, b) / a;
        return 1 - Math.exp(b * Math.log1p(-x) + a * Math.log(x) - logBeta(a, b)) * continuedFraction(1 - x, b, a) / b;
    }

    private static double continuedFraction(double x, double a, double b) {
        double tiny = 1e-300;
        double c = 1;
        double d = 1 - (a + b) * x / (a + 1);
        if (Math.abs(d) < tiny) d = tiny;
        d = 1 / d;
        double h = d;
        for (int m = 1; m <= 10000; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((a + m2 - 1) * (a + m2));
            d = 1 + aa * d;
            if (Math.abs(d) < tiny) d = tiny;
            c = 1 + aa / c;
            if (Math.abs(c) < tiny) c = tiny;
            d = 1 / d;
            h *= d * c;
            aa = -(a + m) * (a + b + m) * x / ((a + m2) * (a + m2 + 1));
            d = 1 + aa * d;
            if (Math.abs(d) < tiny) d = tiny;
            c = 1 + aa / c;
            if (Math.abs(c) < tiny) c = tiny;
            d = 1 / d;
            double delta = d * c;
            h *= delta;
            if (Math.abs(delta - 1) < 1e-16) break;
        }
        return h;
    }

    static double logBeta(double a, double b) {
        return logGamma(a) + logGamma(b) - logGamma(a + b);
    }

    private static final double[] LANCZOS = {0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313,
            -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7};

    /** Lanczos 근사(g = 7). 양수 입력만 쓴다. */
    static double logGamma(double x) {
        if (x < 0.5) return Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - logGamma(1 - x);
        double z = x - 1;
        double sum = LANCZOS[0];
        for (int i = 1; i < LANCZOS.length; i++) sum += LANCZOS[i] / (z + i);
        double t = z + 7.5;
        return 0.5 * Math.log(2 * Math.PI) + (z + 0.5) * Math.log(t) - t + Math.log(sum);
    }
}
