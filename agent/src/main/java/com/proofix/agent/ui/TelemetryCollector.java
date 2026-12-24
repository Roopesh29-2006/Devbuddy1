package com.proofix.agent.ui;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Continuous 1-second live telemetry collector using JDK MXBeans ({@link OperatingSystemMXBean},
 * {@link Runtime}, {@link ThreadMXBean}) combined with live load-test metrics and transparent
 * "What DevBuddy Calculates" formulas (latency percentiles, RPS, error rate, resource headroom,
 * Universal Scalability Law breaking-point prediction, bottleneck triggers, and verdict rules).
 */
public final class TelemetryCollector implements AutoCloseable {

    static final int HISTORY_LIMIT = 60;
    static final long DEFAULT_INTERVAL_MS = 1000;

    private final OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
    private final ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
    private final Runtime runtime = Runtime.getRuntime();
    private final ScheduledExecutorService scheduler;
    private final CopyOnWriteArrayList<Consumer<Map<String, Object>>> listeners = new CopyOnWriteArrayList<>();
    private final Deque<Map<String, Object>> history = new ArrayDeque<>(HISTORY_LIMIT);

    // Live load-test state (updated by StepUp events or PolyglotRepoService QuickCheck)
    private volatile boolean loadRunning;
    private volatile String activeEndpoint = "";
    private volatile int activeUsers;
    private volatile double liveRps;
    private volatile double liveAvgMs;
    private volatile double liveP50Ms;
    private volatile double liveP95Ms;
    private volatile double liveP99Ms;
    private volatile double liveErrorRatePct;
    private volatile long totalRequests;
    private volatile long totalErrors;
    private volatile double targetP95Ms = 1000.0;
    private volatile String loadPhase = "idle";

    // Step-up level samples for USL (Universal Scalability Law) breaking-point calculation
    private final List<LevelPoint> levelPoints = new ArrayList<>();
    private volatile Map<String, Object> latestSnapshot;
    private volatile boolean closed;

    public record LevelPoint(int users, double rps, double p50Ms, double p95Ms, double p99Ms, double errorRatePct) {}

    public TelemetryCollector() {
        this(DEFAULT_INTERVAL_MS);
    }

    public TelemetryCollector(long intervalMs) {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "devbuddy-telemetry");
            t.setDaemon(true);
            return t;
        });
        // Prime initial snapshot synchronously so /telemetry/snapshot is never empty
        sampleAndBroadcast();
        if (intervalMs > 0) {
            this.scheduler.scheduleAtFixedRate(this::safeSample, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Attaches to chat {@link Events} so step-up progress, level, and target events feed telemetry automatically. */
    public void attachEvents(Events events) {
        if (events == null) return;
        events.watch((type, ev) -> {
            if ("config".equals(type) || "target".equals(type)) {
                Object tp = ev.get("targetP95Ms");
                if (tp instanceof Number n && n.doubleValue() > 0) {
                    setTargetP95Ms(n.doubleValue());
                }
            } else if ("progress".equals(type) && "stepup".equals(ev.get("tag"))) {
                String state = String.valueOf(ev.get("state"));
                String page = ev.get("page") instanceof String s ? s : activeEndpoint;
                if ("warmup".equals(state)) {
                    resetLoadTest(page);
                    loadRunning = true;
                    loadPhase = "warmup";
                    activeUsers = numInt(ev.get("users"), 0);
                } else if ("running".equals(state) || "live".equals(state)) {
                    loadRunning = true;
                    loadPhase = "running";
                    activeEndpoint = page;
                    int users = numInt(ev.get("users"), activeUsers);
                    long reqs = numLong(ev.get("requests"), totalRequests);
                    long errs = numLong(ev.get("errors"), totalErrors);
                    double elapsed = numDouble(ev.get("elapsedSeconds"), 0);
                    double rps = elapsed > 0 ? reqs / elapsed : liveRps;
                    double avg = numDouble(ev.get("avgMs"), liveAvgMs);
                    double p95 = numDouble(ev.get("p95Ms"), liveP95Ms);
                    double p50 = numDouble(ev.get("p50Ms"), 0); // measured, or 0: never worked out from the average
                    double p99 = numDouble(ev.get("p99Ms"), 0);
                    double errPct = reqs > 0 ? (errs * 100.0) / reqs : 0.0;
                    updateLiveLoad(page, users, rps, avg, p50, p95, p99, errPct, reqs, errs, "running");
                }
            } else if ("level".equals(type) && "stepup".equals(ev.get("tag"))) {
                String page = ev.get("page") instanceof String s ? s : activeEndpoint;
                int users = numInt(ev.get("users"), 0);
                long reqs = numLong(ev.get("requests"), 0);
                long errs = numLong(ev.get("errors"), 0);
                double secs = numDouble(ev.get("seconds"), 10);
                double rps = secs > 0 ? reqs / secs : 0;
                double avg = numDouble(ev.get("avgMs"), 0);
                double p95 = numDouble(ev.get("p95Ms"), 0);
                double p50 = numDouble(ev.get("p50Ms"), 0);
                double p99 = numDouble(ev.get("p99Ms"), 0);
                double errPct = reqs > 0 ? (errs * 100.0) / reqs : 0.0;
                updateLiveLoad(page, users, rps, avg, p50, p95, p99, errPct, reqs, errs, "level-complete");
                recordLevelPoint(new LevelPoint(users, rps, p50, p95, p99, errPct));
            } else if ("steps".equals(type) && Boolean.TRUE.equals(ev.get("done"))) {
                markLoadFinished();
            }
        });
    }

    public void setTargetP95Ms(double targetMs) {
        if (targetMs > 0) this.targetP95Ms = targetMs;
    }

    public synchronized void resetLoadTest(String endpoint) {
        this.activeEndpoint = endpoint == null ? "" : endpoint;
        this.loadRunning = true;
        this.loadPhase = "starting";
        this.activeUsers = 0;
        this.liveRps = 0;
        this.liveAvgMs = 0;
        this.liveP50Ms = 0;
        this.liveP95Ms = 0;
        this.liveP99Ms = 0;
        this.liveErrorRatePct = 0;
        this.totalRequests = 0;
        this.totalErrors = 0;
        this.levelPoints.clear();
    }

    public void updateLiveLoad(String endpoint, int users, double rps, double avgMs, double p50Ms,
                               double p95Ms, double p99Ms, double errorRatePct,
                               long requests, long errors, String phase) {
        this.loadRunning = !"idle".equals(phase) && !"done".equals(phase);
        if (endpoint != null && !endpoint.isBlank()) this.activeEndpoint = endpoint;
        this.activeUsers = Math.max(0, users);
        this.liveRps = Math.max(0, rps);
        this.liveAvgMs = Math.max(0, avgMs);
        this.liveP50Ms = Math.max(0, p50Ms);
        this.liveP95Ms = Math.max(0, p95Ms);
        this.liveP99Ms = Math.max(0, p99Ms);
        this.liveErrorRatePct = Math.max(0, Math.min(100.0, errorRatePct));
        this.totalRequests = Math.max(0, requests);
        this.totalErrors = Math.max(0, errors);
        this.loadPhase = phase == null ? "running" : phase;
    }

    public synchronized void recordLevelPoint(LevelPoint point) {
        if (point != null && point.users() > 0) {
            levelPoints.removeIf(p -> p.users() == point.users());
            levelPoints.add(point);
            levelPoints.sort((a, b) -> Integer.compare(a.users(), b.users()));
        }
    }

    public void markLoadFinished() {
        this.loadRunning = false;
        this.loadPhase = totalRequests > 0 ? "done" : "idle";
    }

    public void subscribe(Consumer<Map<String, Object>> listener) {
        if (listener != null) listeners.add(listener);
    }

    public void unsubscribe(Consumer<Map<String, Object>> listener) {
        listeners.remove(listener);
    }

    public Map<String, Object> latest() {
        return latestSnapshot == null ? sampleNow() : latestSnapshot;
    }

    public synchronized List<Map<String, Object>> history() {
        return List.copyOf(history);
    }

    private void safeSample() {
        if (closed) return;
        try {
            sampleAndBroadcast();
        } catch (RuntimeException ignored) {
            // Keep telemetry loop resilient
        }
    }

    private void sampleAndBroadcast() {
        Map<String, Object> snap = sampleNow();
        synchronized (this) {
            latestSnapshot = snap;
            if (history.size() >= HISTORY_LIMIT) history.removeFirst();
            history.addLast(snap);
        }
        for (Consumer<Map<String, Object>> l : listeners) {
            try {
                l.accept(snap);
            } catch (RuntimeException ignored) {
                // listener closed or failed
            }
        }
    }

    /** Captures a fresh live telemetry sample + transparent calculations map. */
    public Map<String, Object> sampleNow() {
        long ts = System.currentTimeMillis();
        int cores = runtime.availableProcessors();

        double systemCpuPct = -1.0;
        double processCpuPct = -1.0;
        long sysTotalMb = 0;
        long sysFreeMb = 0;
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            double sc = sunOs.getCpuLoad();
            double pc = sunOs.getProcessCpuLoad();
            if (sc >= 0) systemCpuPct = round1(sc * 100.0);
            if (pc >= 0) processCpuPct = round1(pc * 100.0);
            sysTotalMb = sunOs.getTotalMemorySize() / (1024L * 1024L);
            sysFreeMb = sunOs.getFreeMemorySize() / (1024L * 1024L);
        }
        double loadAvg = osBean.getSystemLoadAverage();
        if (systemCpuPct < 0) {
            systemCpuPct = loadAvg >= 0 && cores > 0 ? round1(Math.min(100.0, (loadAvg / cores) * 100.0)) : 0.0;
        }
        if (processCpuPct < 0) processCpuPct = 0.0;

        long sysUsedMb = Math.max(0, sysTotalMb - sysFreeMb);
        double sysMemPct = sysTotalMb > 0 ? round1((sysUsedMb * 100.0) / sysTotalMb) : 0.0;

        long jvmTotalBytes = runtime.totalMemory();
        long jvmFreeBytes = runtime.freeMemory();
        long jvmUsedMb = (jvmTotalBytes - jvmFreeBytes) / (1024L * 1024L);
        long jvmMaxMb = runtime.maxMemory() / (1024L * 1024L);
        double jvmMemPct = jvmMaxMb > 0 ? round1((jvmUsedMb * 100.0) / jvmMaxMb) : 0.0;
        int threads = threadBean.getThreadCount();

        Map<String, Object> system = new LinkedHashMap<>();
        system.put("systemCpuPct", systemCpuPct);
        system.put("processCpuPct", processCpuPct);
        system.put("cpuCores", cores);
        system.put("sysUsedMb", sysUsedMb);
        system.put("sysTotalMb", sysTotalMb);
        system.put("sysMemPct", sysMemPct);
        system.put("jvmUsedMb", jvmUsedMb);
        system.put("jvmMaxMb", jvmMaxMb);
        system.put("jvmMemPct", jvmMemPct);
        system.put("threads", threads);

        Map<String, Object> load = new LinkedHashMap<>();
        load.put("running", loadRunning);
        load.put("phase", loadPhase);
        load.put("endpoint", activeEndpoint);
        load.put("users", activeUsers);
        load.put("rps", round1(liveRps));
        load.put("avgMs", round1(liveAvgMs));
        load.put("p50Ms", round1(liveP50Ms));
        load.put("p95Ms", round1(liveP95Ms));
        load.put("p99Ms", round1(liveP99Ms));
        load.put("errorRatePct", round2(liveErrorRatePct));
        load.put("requests", totalRequests);
        load.put("errors", totalErrors);
        load.put("targetP95Ms", round1(targetP95Ms));

        Map<String, Object> calculations = buildCalculations(systemCpuPct, sysMemPct, jvmMemPct);

        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("ts", ts);
        snap.put("system", system);
        snap.put("load", load);
        snap.put("calculations", calculations);
        return java.util.Collections.unmodifiableMap(snap);
    }

    private Map<String, Object> buildCalculations(double systemCpuPct, double sysMemPct, double jvmMemPct) {
        Map<String, Object> calc = new LinkedHashMap<>();

        // 1. Latency Percentiles
        boolean hasLoad = totalRequests > 0 || liveP95Ms > 0;
        double tailRatio = (liveP50Ms > 0.5 && liveP99Ms > 0) ? round2(liveP99Ms / liveP50Ms) : 0.0;
        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("label", "Latency Percentiles");
        latency.put("formula", "Sorted response times -> p50 (median), p95 (95th pct vs target " + Math.round(targetP95Ms) + " ms), p99 (tail)");
        latency.put("value", hasLoad
                ? "p50 " + round1(liveP50Ms) + " ms | p95 " + round1(liveP95Ms) + " ms | p99 " + round1(liveP99Ms) + " ms"
                : "Awaiting load test");
        latency.put("tailRatio", tailRatio);
        latency.put("status", !hasLoad ? "idle" : liveP95Ms <= targetP95Ms ? "good" : "bad");
        calc.put("latencyPercentiles", latency);

        // 2. Throughput RPS
        Map<String, Object> throughput = new LinkedHashMap<>();
        throughput.put("label", "Throughput (RPS)");
        throughput.put("formula", "RPS = completed_requests / elapsed_seconds");
        throughput.put("value", hasLoad ? round1(liveRps) + " req/s (" + totalRequests + " total)" : "0.0 req/s");
        throughput.put("status", !hasLoad ? "idle" : liveRps > 0 ? "good" : "warn");
        calc.put("throughputRps", throughput);

        // 3. Error Rate %
        Map<String, Object> errorRate = new LinkedHashMap<>();
        errorRate.put("label", "Error Rate");
        errorRate.put("formula", "Error % = (HTTP 5xx + timeouts + connect errors) / total_requests * 100");
        errorRate.put("value", hasLoad ? round2(liveErrorRatePct) + "% (" + totalErrors + " / " + totalRequests + ")" : "0.00%");
        errorRate.put("status", !hasLoad ? "idle" : liveErrorRatePct < 1.0 ? "good" : liveErrorRatePct < 5.0 ? "warn" : "bad");
        calc.put("errorRate", errorRate);

        // 4. CPU & RAM Headroom
        double cpuHeadroom = round1(Math.max(0, 100.0 - systemCpuPct));
        double ramHeadroom = round1(Math.max(0, 100.0 - sysMemPct));
        double jvmHeadroom = round1(Math.max(0, 100.0 - jvmMemPct));
        Map<String, Object> headroom = new LinkedHashMap<>();
        headroom.put("label", "CPU / RAM Headroom");
        headroom.put("formula", "Headroom = 100% - current_utilization%");
        headroom.put("value", "CPU " + cpuHeadroom + "% free | RAM " + ramHeadroom + "% free | JVM " + jvmHeadroom + "% free");
        headroom.put("cpuHeadroomPct", cpuHeadroom);
        headroom.put("ramHeadroomPct", ramHeadroom);
        headroom.put("status", (cpuHeadroom < 15.0 || ramHeadroom < 10.0) ? "bad" : (cpuHeadroom < 30.0 || ramHeadroom < 20.0) ? "warn" : "good");
        calc.put("resourceHeadroom", headroom);

        // 5. Universal Scalability Law (USL) / Breaking-Point Prediction
        calc.put("uslPrediction", computeUsl());

        // 6. Bottleneck Rule Triggers
        List<Map<String, Object>> triggers = new ArrayList<>();
        triggers.add(rule("CPU Saturation (>85%)", systemCpuPct > 85.0,
                systemCpuPct + "% OS CPU", systemCpuPct > 85.0 ? "bad" : systemCpuPct > 70.0 ? "warn" : "good"));
        triggers.add(rule("Target p95 Breach (>" + Math.round(targetP95Ms) + " ms)", hasLoad && liveP95Ms > targetP95Ms,
                hasLoad ? round1(liveP95Ms) + " ms vs " + Math.round(targetP95Ms) + " ms" : "no samples",
                !hasLoad ? "idle" : liveP95Ms > targetP95Ms ? "bad" : liveP95Ms > targetP95Ms * 0.85 ? "warn" : "good"));
        triggers.add(rule("Queueing / Lock Contention (p99/p50 > 3x)", hasLoad && tailRatio > 3.0,
                hasLoad ? tailRatio + "x tail ratio" : "no samples",
                !hasLoad ? "idle" : tailRatio > 3.0 ? "warn" : "good"));
        triggers.add(rule("Error Spike (>=1%)", hasLoad && liveErrorRatePct >= 1.0,
                hasLoad ? round2(liveErrorRatePct) + "% errors" : "0.00%",
                !hasLoad ? "idle" : liveErrorRatePct >= 1.0 ? "bad" : "good"));
        triggers.add(rule("Memory Pressure (>85% RAM)", sysMemPct > 85.0,
                sysMemPct + "% RAM used", sysMemPct > 85.0 ? "bad" : sysMemPct > 75.0 ? "warn" : "good"));
        calc.put("bottleneckTriggers", triggers);

        // 7. Verdict Computation
        String verdictCode;
        String verdictSummary;
        String verdictStatus;
        if (!hasLoad) {
            verdictCode = "IDLE";
            verdictSummary = "System telemetry live. Run a Quick Check or Chat test to compute load verdict.";
            verdictStatus = "idle";
        } else if (liveP95Ms > targetP95Ms || liveErrorRatePct >= 1.0) {
            verdictCode = "FAILING / SATURATED";
            verdictSummary = "p95 (" + round1(liveP95Ms) + " ms) exceeds target (" + Math.round(targetP95Ms)
                    + " ms) or errors (" + round2(liveErrorRatePct) + "%) >= 1%.";
            verdictStatus = "bad";
        } else if (liveP95Ms > targetP95Ms * 0.85 || systemCpuPct > 80.0) {
            verdictCode = "AT RISK";
            verdictSummary = "Within target now, but approaching p95 limit or CPU saturation (" + systemCpuPct + "%).";
            verdictStatus = "warn";
        } else {
            verdictCode = "HEALTHY";
            verdictSummary = "p95 (" + round1(liveP95Ms) + " ms) <= target (" + Math.round(targetP95Ms)
                    + " ms) with " + round2(liveErrorRatePct) + "% errors.";
            verdictStatus = "good";
        }
        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("label", "Verdict Computation");
        verdict.put("formula", "HEALTHY if p95 <= target & errors < 1%; AT RISK if p95 > 85% target or CPU > 80%; else FAILING");
        verdict.put("code", verdictCode);
        verdict.put("value", verdictCode + " - " + verdictSummary);
        verdict.put("status", verdictStatus);
        calc.put("verdictComputation", verdict);

        return calc;
    }

    private synchronized Map<String, Object> computeUsl() {
        Map<String, Object> usl = new LinkedHashMap<>();
        usl.put("label", "USL Breaking-Point Prediction");
        usl.put("formula", "C(N) = N / (1 + alpha*(N-1) + beta*N*(N-1)), N_peak = sqrt((1 - alpha) / beta)");
        if (levelPoints.size() < 2) {
            usl.put("value", levelPoints.isEmpty()
                    ? "Run a multi-level check (>= 2 concurrency steps) to fit USL"
                    : "1 level measured (" + levelPoints.get(0).users() + " users @ " + round1(levelPoints.get(0).rps()) + " req/s); waiting for 2nd level");
            usl.put("status", "idle");
            return usl;
        }
        // Estimate contention (alpha) and coherency (beta) from step-up efficiency curve
        LevelPoint base = levelPoints.get(0);
        double basePerUserRps = base.users() > 0 && base.rps() > 0 ? base.rps() / base.users() : 1.0;
        double sumAlpha = 0;
        int alphaCount = 0;
        double maxBeta = 0.0005;
        LevelPoint peakPoint = base;
        for (int i = 1; i < levelPoints.size(); i++) {
            LevelPoint cur = levelPoints.get(i);
            if (cur.rps() > peakPoint.rps()) peakPoint = cur;
            double expectedLinear = basePerUserRps * cur.users();
            if (expectedLinear > 0 && cur.rps() > 0) {
                double efficiency = cur.rps() / expectedLinear;
                if (efficiency < 1.0 && cur.users() > 1) {
                    double overhead = (1.0 / Math.max(0.05, efficiency)) - 1.0;
                    double estAlpha = Math.min(0.95, Math.max(0.01, overhead / (cur.users() - 1.0)));
                    sumAlpha += estAlpha;
                    alphaCount++;
                    // If throughput dropped from previous level, coherency beta is significant
                    LevelPoint prev = levelPoints.get(i - 1);
                    if (cur.rps() < prev.rps() && cur.users() > prev.users()) {
                        double dropRatio = (prev.rps() - cur.rps()) / Math.max(1.0, prev.rps());
                        maxBeta = Math.max(maxBeta, dropRatio / (cur.users() * (double) cur.users()));
                    } else {
                        maxBeta = Math.max(maxBeta, estAlpha / (cur.users() * 8.0));
                    }
                }
            }
        }
        double alpha = alphaCount > 0 ? round3(sumAlpha / alphaCount) : 0.05;
        double beta = round4(Math.max(0.0002, maxBeta));
        int predictedPeakUsers = (int) Math.max(peakPoint.users(), Math.min(10_000, Math.round(Math.sqrt(Math.max(0.05, 1.0 - alpha) / beta))));
        double predictedPeakRps = round1(basePerUserRps * predictedPeakUsers
                / (1.0 + alpha * (predictedPeakUsers - 1.0) + beta * predictedPeakUsers * (predictedPeakUsers - 1.0)));
        usl.put("alpha", alpha);
        usl.put("beta", beta);
        usl.put("predictedPeakUsers", predictedPeakUsers);
        usl.put("predictedPeakRps", predictedPeakRps);
        usl.put("value", "Peak ~" + predictedPeakUsers + " users (~" + predictedPeakRps + " req/s) | alpha=" + alpha + ", beta=" + beta);
        usl.put("status", activeUsers >= predictedPeakUsers ? "bad" : activeUsers >= predictedPeakUsers * 0.75 ? "warn" : "good");
        return usl;
    }

    private static Map<String, Object> rule(String name, boolean triggered, String detail, String status) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("name", name);
        r.put("triggered", triggered);
        r.put("detail", detail);
        r.put("status", status);
        return r;
    }

    private static int numInt(Object o, int fallback) {
        return o instanceof Number n ? n.intValue() : fallback;
    }

    private static long numLong(Object o, long fallback) {
        return o instanceof Number n ? n.longValue() : fallback;
    }

    private static double numDouble(Object o, double fallback) {
        return o instanceof Number n ? n.doubleValue() : fallback;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    @Override
    public void close() {
        closed = true;
        listeners.clear();
        scheduler.shutdownNow();
    }
}
