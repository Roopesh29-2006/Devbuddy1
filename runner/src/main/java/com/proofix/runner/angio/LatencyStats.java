package com.proofix.runner.angio;

import java.util.Arrays;

/**
 * Latency summary of a set of requests, in nanoseconds. Percentiles are nearest-rank: the
 * smallest value with at least p% of the values at or below it. All zero for no requests.
 */
public record LatencyStats(long count, long avgNanos, long p50Nanos, long p95Nanos, long p99Nanos, long maxNanos) {

    public static LatencyStats of(long[] nanos) {
        if (nanos.length == 0) return new LatencyStats(0, 0, 0, 0, 0, 0);
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        long sum = 0;
        for (long v : sorted) sum += v;
        return new LatencyStats(sorted.length, sum / sorted.length, rank(sorted, 50), rank(sorted, 95), rank(sorted, 99),
                sorted[sorted.length - 1]);
    }

    static long rank(long[] sorted, int percent) {
        int n = sorted.length;
        int idx = (int) Math.ceil(percent / 100.0 * n) - 1;
        return sorted[Math.max(0, Math.min(n - 1, idx))];
    }
}
