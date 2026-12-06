package com.proofix.runner.angio;

import java.util.ArrayList;
import java.util.List;

/**
 * From measured levels to a prediction at the target rate, with the Universal Scalability Law (USL):
 * {@code X(N) = lambda*N / (1 + sigma*(N-1) + kappa*N*(N-1))}, where X is throughput (successful answers per
 * second) and N the concurrency, N = X * mean latency (Little's law, measured per level). Levels limited by the
 * test machine are left out. The fit is least squares on X: for each lambda on a grid around the first level's
 * X/N, sigma and kappa (both >= 0) come from the linearised form {@code lambda*N/X - 1 = sigma*(N-1) + kappa*N*(N-1)}.
 *
 * <p><b>Range:</b> the fit is repeated leaving out each level in turn (jackknife); the predicted capacity and the
 * predicted numbers at the target are reported as the lowest..highest of the full and the leave-one-out fits.
 *
 * <p><b>Labels:</b> when the target rate was measured, the answer is MEASURED and nothing is predicted. Otherwise
 * every number here is PREDICTED, with a confidence: LOW when the target is more than {@value #LOW_CONFIDENCE_FACTOR}x
 * the highest measured rate, when fewer than {@value #MIN_POINTS} levels can be used, or when the range is wide;
 * else MEDIUM, or HIGH when the range is narrow and the target close to the measured rates.
 */
public final class Capacity {
    private Capacity() {}

    public static final double LOW_CONFIDENCE_FACTOR = 3.0;
    public static final int MIN_POINTS = 3;
    static final double WIDE_RANGE = 0.5;
    static final double NARROW_RANGE = 0.2;

    public enum Label { MEASURED, PREDICTED }

    public enum Confidence { HIGH, MEDIUM, LOW }

    /** One point: concurrency N and throughput X, from a level. */
    public record Point(double n, double x, double rate) {}

    public record Fit(double lambda, double sigma, double kappa, double sse) {
        public double x(double n) {
            return lambda * n / (1 + sigma * (n - 1) + kappa * n * (n - 1));
        }

        /** The concurrency at peak throughput (infinite when kappa is 0). */
        public double peakN() {
            return kappa <= 0 ? Double.POSITIVE_INFINITY : Math.sqrt(Math.max(0, 1 - sigma) / kappa);
        }

        /** The highest throughput the curve reaches; infinite when it keeps rising (sigma = kappa = 0). */
        public double capacity() {
            if (kappa > 0) return x(Math.max(1e-9, peakN()));
            if (sigma > 0) return lambda / sigma; // the asymptote
            return Double.POSITIVE_INFINITY;
        }

        /** The smallest N on the rising part with X(N) = rate, or NaN when the curve never gets there. */
        public double nAt(double rate) {
            double cap = capacity();
            if (!(rate < cap)) return Double.NaN;
            double hi = Double.isInfinite(peakN()) ? 1 : peakN();
            while (Double.isInfinite(peakN()) && x(hi) < rate && hi < 1e12) hi *= 2;
            double lo = 0;
            for (int i = 0; i < 200; i++) {
                double mid = (lo + hi) / 2;
                if (x(mid) < rate) lo = mid;
                else hi = mid;
            }
            return hi;
        }
    }

    /** A predicted number with its range (lowest..highest over the fits); {@code value} from the full fit. */
    public record Range(double value, double low, double high) {
        boolean finite() {
            return Double.isFinite(value) && Double.isFinite(low) && Double.isFinite(high);
        }
    }

    /**
     * {@code label} MEASURED: the target rate was measured ({@code measuredLevel} is its index), and the prediction
     * fields are null. PREDICTED: {@code capacity} is the predicted highest throughput (null when the data shows no
     * limit), {@code p95AtTargetMs} and {@code errorShareAtTarget} the predicted numbers at the target rate (null
     * when the target is above the predicted capacity: then requests queue up without bound, see {@code overCapacity}).
     */
    public record Prediction(Label label, Integer measuredLevel, double targetRate, double highestMeasuredRate,
                             Fit fit, Range capacity, Range p95AtTargetMs, Double errorShareAtTarget, boolean overCapacity,
                             Confidence confidence, List<String> why, int pointsUsed) {}

    public static List<Point> points(List<RateLoadGenerator.LevelResult> levels) {
        List<Point> out = new ArrayList<>();
        for (RateLoadGenerator.LevelResult l : levels) {
            if (l.health().limited() || l.okThroughput() <= 0 || l.meanNanos() <= 0) continue;
            double x = l.okThroughput();
            out.add(new Point(x * l.meanNanos() / 1e9, x, l.offeredRate()));
        }
        return out;
    }

    /** Least-squares USL fit; null for fewer than two points. */
    public static Fit fit(List<Point> pts) {
        if (pts.size() < 2) return null;
        Point first = pts.get(0);
        for (Point p : pts) if (p.n() < first.n()) first = p;
        double l0 = first.x() / Math.max(1e-9, first.n());
        Fit best = null;
        for (int g = 0; g <= 400; g++) {
            double lambda = l0 * (0.5 + g * (2.5 / 400)); // 0.5x .. 3x the first level's X/N
            Fit f = linear(pts, lambda);
            if (best == null || f.sse() < best.sse()) best = f;
        }
        return best;
    }

    /** sigma, kappa >= 0 for a fixed lambda (least squares on the linear form, then the SSE on X). */
    static Fit linear(List<Point> pts, double lambda) {
        double saa = 0, sab = 0, sbb = 0, say = 0, sby = 0;
        for (Point p : pts) {
            double a = p.n() - 1;
            double b = p.n() * (p.n() - 1);
            double y = lambda * p.n() / p.x() - 1;
            saa += a * a;
            sab += a * b;
            sbb += b * b;
            say += a * y;
            sby += b * y;
        }
        double det = saa * sbb - sab * sab;
        double sigma;
        double kappa;
        if (Math.abs(det) > 1e-12) {
            sigma = (say * sbb - sby * sab) / det;
            kappa = (sby * saa - say * sab) / det;
        } else {
            sigma = saa > 0 ? say / saa : 0;
            kappa = 0;
        }
        if (sigma < 0 || kappa < 0) { // constrained: try each with the other at zero, keep the better
            Fit s = sse(pts, lambda, Math.max(0, saa > 0 ? say / saa : 0), 0);
            Fit k = sse(pts, lambda, 0, Math.max(0, sbb > 0 ? sby / sbb : 0));
            return s.sse() <= k.sse() ? s : k;
        }
        return sse(pts, lambda, sigma, kappa);
    }

    static Fit sse(List<Point> pts, double lambda, double sigma, double kappa) {
        Fit f = new Fit(lambda, sigma, kappa, 0);
        double e = 0;
        for (Point p : pts) {
            double d = f.x(p.n()) - p.x();
            e += d * d;
        }
        return new Fit(lambda, sigma, kappa, e);
    }

    /**
     * The answer at {@code targetRate}. {@code targetMeasured}: the step-up ran the target rate (not limited by the
     * test machine). The p95 at the target is the fitted mean latency (N/X) times the p95/mean ratio of the
     * highest usable level; the error share there is that level's (when the target is below the predicted capacity).
     */
    public static Prediction predict(List<RateLoadGenerator.LevelResult> levels, double targetRate, boolean targetMeasured) {
        List<String> why = new ArrayList<>();
        double highest = 0;
        RateLoadGenerator.LevelResult top = null;
        for (RateLoadGenerator.LevelResult l : levels) {
            if (l.health().limited()) continue;
            if (l.sentRate() > highest) {
                highest = l.sentRate();
                top = l;
            }
        }
        if (targetMeasured) {
            int idx = -1;
            for (int i = 0; i < levels.size() && idx < 0; i++) if (levels.get(i).offeredRate() >= targetRate) idx = i; // the target level, not headroom past it
            return new Prediction(Label.MEASURED, idx < 0 ? null : idx, targetRate, highest, null, null, null, null, false,
                    Confidence.HIGH, List.of("the target rate was measured; nothing is predicted"), 0);
        }
        List<Point> pts = points(levels);
        Fit full = fit(pts);
        if (full == null || top == null) {
            why.add("fewer than two usable levels: no curve can be fitted");
            return new Prediction(Label.PREDICTED, null, targetRate, highest, null, null, null, null, false, Confidence.LOW, why, pts.size());
        }
        List<Fit> fits = new ArrayList<>();
        fits.add(full);
        if (pts.size() >= 3) {
            for (int i = 0; i < pts.size(); i++) {
                List<Point> less = new ArrayList<>(pts);
                less.remove(i);
                Fit f = fit(less);
                if (f != null) fits.add(f);
            }
        }
        Range cap = range(fits.stream().mapToDouble(Fit::capacity).toArray(), full.capacity());
        double p95PerMean = top.meanNanos() > 0 ? (double) top.p95Nanos() / top.meanNanos() : 1;
        double[] p95s = new double[fits.size()];
        boolean anyOver = false;
        for (int i = 0; i < fits.size(); i++) {
            double n = fits.get(i).nAt(targetRate);
            if (Double.isNaN(n)) {
                p95s[i] = Double.POSITIVE_INFINITY;
                anyOver = true;
            } else {
                p95s[i] = n / targetRate * 1000 * p95PerMean;
            }
        }
        double fullN = full.nAt(targetRate);
        boolean over = Double.isNaN(fullN);
        Range p95 = over ? null : range(p95s, fullN / targetRate * 1000 * p95PerMean);
        Double errors = over ? null : top.errorShare();

        double factor = highest <= 0 ? Double.POSITIVE_INFINITY : targetRate / highest;
        Confidence c = Confidence.MEDIUM;
        if (pts.size() < MIN_POINTS) {
            c = Confidence.LOW;
            why.add("only " + pts.size() + " usable levels (at least " + MIN_POINTS + " are needed for a steady fit)");
        }
        if (factor > LOW_CONFIDENCE_FACTOR) {
            c = Confidence.LOW;
            why.add(String.format(java.util.Locale.ROOT, "the target is %.1fx the highest measured rate (more than %.0fx is a long extrapolation)",
                    factor, LOW_CONFIDENCE_FACTOR));
        }
        double width = cap.finite() && cap.value() > 0 ? (cap.high() - cap.low()) / cap.value() : Double.POSITIVE_INFINITY;
        if (width > WIDE_RANGE) {
            c = Confidence.LOW;
            why.add(Double.isFinite(width) ? "the leave-one-out fits disagree widely" : "some fits show no limit within the data");
        }
        if (anyOver && !over) why.add("some fits put the target above capacity");
        if (c == Confidence.MEDIUM && width <= NARROW_RANGE && factor <= 1.5) c = Confidence.HIGH;
        if (Double.isInfinite(full.capacity())) why.add("the measured levels show no limit yet");
        return new Prediction(Label.PREDICTED, null, targetRate, highest, full, Double.isInfinite(full.capacity()) ? null : cap,
                p95, errors, over, c, List.copyOf(why), pts.size());
    }

    static Range range(double[] values, double value) {
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        for (double v : values) {
            lo = Math.min(lo, v);
            hi = Math.max(hi, v);
        }
        return new Range(value, lo, hi);
    }
}
