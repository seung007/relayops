package com.relayops.crm.flow;

/** 두 비율 차이의 Newcombe 방법 10(Wilson 점수 구간 결합) 95% 구간. 흐름 결과와 회복 결과가 함께 쓴다. */
public final class NewcombeInterval {
    static final double Z = 1.959964;

    private NewcombeInterval() {
    }

    static double[] wilson(int successes, int n) {
        if (n == 0) return new double[]{0, 1};
        double p = (double) successes / n;
        double z2 = Z * Z;
        double center = (p + z2 / (2 * n)) / (1 + z2 / n);
        double half = Z * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / (1 + z2 / n);
        return new double[]{Math.max(0, center - half), Math.min(1, center + half)};
    }

    /** {p1 − p2, 하한, 상한}. */
    public static double[] difference(int x1, int n1, int x2, int n2) {
        double p1 = (double) x1 / n1;
        double p2 = (double) x2 / n2;
        double[] w1 = wilson(x1, n1);
        double[] w2 = wilson(x2, n2);
        double diff = p1 - p2;
        return new double[]{diff, diff - Math.sqrt(Math.pow(p1 - w1[0], 2) + Math.pow(w2[1] - p2, 2)),
                diff + Math.sqrt(Math.pow(w1[1] - p1, 2) + Math.pow(p2 - w2[0], 2))};
    }
}
