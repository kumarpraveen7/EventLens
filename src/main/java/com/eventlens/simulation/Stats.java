package com.eventlens.simulation;

/** Small statistics for the reports: shares and Wilson score intervals. */
public final class Stats {
    private Stats() {
    }

    /** z for a two-sided 95% interval. */
    public static final double Z95 = 1.959963984540054;

    /** The 95% Wilson score interval for {@code k} successes in {@code n} trials, as {lower, upper}. */
    public static double[] wilson(long k, long n) {
        if (n <= 0) {
            return new double[]{0, 1};
        }
        double p = (double) k / n, z2 = Z95 * Z95;
        double centre = (p + z2 / (2 * n)) / (1 + z2 / n);
        double half = Z95 * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / (1 + z2 / n);
        double lo = k == 0 ? 0 : Math.max(0, centre - half), hi = k == n ? 1 : Math.min(1, centre + half);
        return new double[]{lo, hi};
    }

    /** "k of n (p%, 95% CI lo–hi%)". */
    public static String withInterval(long k, long n) {
        double[] ci = wilson(k, n);
        return k + " of " + n + " (" + pct1(n == 0 ? 0 : (double) k / n) + ", 95% CI " + pct1(ci[0]) + "–" + pct1(ci[1]) + ")";
    }

    public static String pct(long k, long n) {
        return n == 0 ? "–" : Math.round(100.0 * k / n) + "%";
    }

    static String pct1(double share) {
        double v = share * 100;
        if (v == 0 || v == 100) {
            return Math.round(v) + "%";
        }
        // Keep two decimals near the ends, so 99.97% doesn't print as 100.0%.
        return v < 0.1 || v > 99.9 ? String.format("%.2f%%", v) : String.format("%.1f%%", v);
    }
}
