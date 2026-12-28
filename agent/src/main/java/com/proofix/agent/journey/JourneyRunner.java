package com.proofix.agent.journey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.settings.ExperimentKnobs;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes a multi-step HTTP user journey concurrently against any HTTP service (Java, Python,
 * Node.js, Go, etc.). Each virtual user executes the configured sequence of steps in order,
 * carrying extracted JSON variables and session cookies between steps, and records per-step and
 * end-to-end journey latencies and error rates.
 *
 * <p>[SEC] Only against this machine ({@link LoopbackGuard}); redirects are never followed and no proxy is
 * used, so a response cannot send the traffic anywhere else. A step that expects a redirect must allow 3xx.
 */
public final class JourneyRunner {
    private JourneyRunner() {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TEMPLATE_VAR = Pattern.compile("\\{([A-Za-z0-9_.-]+)}");

    /** Runs the journey to completion without a progress listener. */
    public static JourneyResult run(JourneyConfig config) {
        return run(config, null);
    }

    /**
     * Runs the journey to completion, optionally emitting 1-second {@link JourneyProgress} snapshots
     * to {@code onProgress}.
     *
     * @throws IllegalArgumentException when the base URL is not on this machine (nothing is sent)
     */
    public static JourneyResult run(JourneyConfig config, Consumer<JourneyProgress> onProgress) {
        if (config == null) throw new IllegalArgumentException("config must not be null");
        try {
            LoopbackGuard.check(config.baseUrl());
        } catch (AngioException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(config.requestTimeoutMs(), 5000)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();

        int stepCount = config.steps().size();
        StepAccumulator[] stepAccs = new StepAccumulator[stepCount];
        for (int i = 0; i < stepCount; i++) {
            stepAccs[i] = new StepAccumulator(config.steps().get(i));
        }
        ConcurrentLinkedQueue<Long> journeyLatenciesNs = new ConcurrentLinkedQueue<>();
        AtomicLong completedJourneys = new AtomicLong();
        AtomicLong failedJourneys = new AtomicLong();
        AtomicLong totalRequests = new AtomicLong();
        AtomicBoolean stop = new AtomicBoolean(false);

        long startNs = System.nanoTime();
        long endNs = startNs + Duration.ofSeconds(config.durationSeconds()).toNanos();

        ExecutorService pool = Executors.newFixedThreadPool(config.virtualUsers());
        List<Future<?>> futures = new ArrayList<>(config.virtualUsers());
        for (int vu = 0; vu < config.virtualUsers(); vu++) {
            futures.add(pool.submit(() -> runVirtualUser(
                    client, config, stepAccs, journeyLatenciesNs,
                    completedJourneys, failedJourneys, totalRequests, stop, endNs)));
        }

        // Emit 1-second progress snapshots while the journey runs.
        int totalSec = config.durationSeconds();
        try {
            for (int sec = 1; sec <= totalSec; sec++) {
                long targetNs = startNs + Duration.ofSeconds(sec).toNanos();
                long remainMs = (targetNs - System.nanoTime()) / 1_000_000L;
                if (remainMs > 0) Thread.sleep(remainMs);
                if (onProgress != null) {
                    long elapsedNs = Math.max(1L, System.nanoTime() - startNs);
                    double rps = totalRequests.get() / (elapsedNs / 1e9);
                    double p95 = percentileMs(snapshotArray(journeyLatenciesNs), 0.95);
                    onProgress.accept(new JourneyProgress(
                            sec, totalSec, completedJourneys.get(), failedJourneys.get(), rps, p95));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stop.set(true);
        }

        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception ignored) {
                // Virtual user interruptions at shutdown are expected.
            }
        }
        pool.shutdownNow();

        long durationMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        double durationSec = durationMs / 1000.0;

        long[] journeyNanos = snapshotArray(journeyLatenciesNs);
        Arrays.sort(journeyNanos);
        long completed = completedJourneys.get();
        long failed = failedJourneys.get();
        long totalJourneys = completed + failed;
        double journeyErrShare = totalJourneys == 0 ? 0.0 : (double) failed / totalJourneys;

        List<JourneyResult.StepMetrics> stepMetrics = new ArrayList<>(stepCount);
        for (StepAccumulator acc : stepAccs) {
            stepMetrics.add(acc.summarize(durationSec));
        }

        long totalReqs = totalRequests.get();
        return new JourneyResult(
                config.name(),
                config.baseUrl(),
                config.virtualUsers(),
                durationMs,
                completed,
                failed,
                journeyErrShare,
                avgMs(journeyNanos),
                percentileMs(journeyNanos, 0.50),
                percentileMs(journeyNanos, 0.95),
                percentileMs(journeyNanos, 0.99),
                completed / durationSec,
                totalReqs,
                totalReqs / durationSec,
                stepMetrics);
    }

    private static void runVirtualUser(
            HttpClient client,
            JourneyConfig config,
            StepAccumulator[] stepAccs,
            ConcurrentLinkedQueue<Long> journeyLatenciesNs,
            AtomicLong completedJourneys,
            AtomicLong failedJourneys,
            AtomicLong totalRequests,
            AtomicBoolean stop,
            long endNs) {

        Random rng = ThreadLocalRandom.current();
        ExperimentKnobs.OutboundFaultConfig fault = config.outboundFault();
        Duration reqTimeout = Duration.ofMillis(config.requestTimeoutMs());

        while (!stop.get() && System.nanoTime() < endNs) {
            Map<String, String> vars = new HashMap<>();
            List<String> cookies = new ArrayList<>();
            long journeyStart = System.nanoTime();
            boolean ok = true;
            boolean aborted = false;

            for (int i = 0; i < config.steps().size(); i++) {
                if (stop.get() || System.nanoTime() >= endNs) {
                    ok = false;
                    aborted = true;
                    break;
                }
                JourneyStep step = config.steps().get(i);
                StepAccumulator acc = stepAccs[i];
                long stepStart = System.nanoTime();
                boolean stepOk = false;
                boolean stepAborted = false;

                try {
                    if (fault.enabled()) {
                        int delay = fault.sampleDelayMs(rng);
                        if (delay > 0) Thread.sleep(delay);
                        if (fault.shouldFail(rng)) {
                            throw new IllegalStateException("simulated outbound fault");
                        }
                    }

                    String resolvedPath = interpolate(step.path(), vars);
                    String resolvedBody = step.body() == null ? null : interpolate(step.body(), vars);
                    URI uri = URI.create(config.baseUrl() + resolvedPath);

                    HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(reqTimeout);
                    if (!cookies.isEmpty()) {
                        rb.header("Cookie", String.join("; ", cookies));
                    }
                    if (fault.enabled() && fault.delayMs() > 0) {
                        rb.header(ExperimentKnobs.HEADER_OUTBOUND_DELAY_MS, Integer.toString(fault.delayMs()));
                    }
                    boolean hasContentType = false;
                    for (Map.Entry<String, String> h : step.headers().entrySet()) {
                        if (h.getKey().equalsIgnoreCase("Content-Type")) hasContentType = true;
                        rb.header(h.getKey(), interpolate(h.getValue(), vars));
                    }
                    if (resolvedBody != null && !hasContentType) {
                        rb.header("Content-Type", "application/json");
                    }

                    HttpRequest.BodyPublisher pub = resolvedBody == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(resolvedBody, StandardCharsets.UTF_8);
                    rb.method(step.method(), pub);

                    HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int status = resp.statusCode();
                    stepOk = status >= step.expectedStatusMin() && status <= step.expectedStatusMax();

                    // Carry Set-Cookie values forward within this virtual user's journey iteration.
                    for (String sc : resp.headers().allValues("set-cookie")) {
                        int semi = sc.indexOf(';');
                        cookies.add(semi > 0 ? sc.substring(0, semi).strip() : sc.strip());
                    }

                    if (stepOk && step.extractField() != null && resp.body() != null && !resp.body().isBlank()) {
                        String extracted = extractJsonField(resp.body(), step.extractField());
                        if (extracted != null) {
                            vars.put(step.extractAs(), extracted);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ok = false;
                    aborted = true;
                    stepAborted = true;
                    break;
                } catch (Exception e) {
                    if (stop.get() || System.nanoTime() >= endNs) {
                        aborted = true;
                        stepAborted = true;
                    }
                    stepOk = false;
                } finally {
                    if (!stepAborted) {
                        long stepDur = System.nanoTime() - stepStart;
                        totalRequests.incrementAndGet();
                        acc.record(stepDur, stepOk);
                    }
                }

                if (!stepOk) {
                    ok = false;
                    break;
                }
                if (step.thinkTimeMs() > 0 && !stop.get()) {
                    try {
                        Thread.sleep(step.thinkTimeMs());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        ok = false;
                        aborted = true;
                        break;
                    }
                }
            }

            if (aborted || ((stop.get() || System.nanoTime() >= endNs) && !ok)) {
                // Do not count a partially aborted iteration at window close as a failed journey.
                break;
            }
            long journeyDur = System.nanoTime() - journeyStart;
            journeyLatenciesNs.add(journeyDur);
            if (ok) completedJourneys.incrementAndGet();
            else failedJourneys.incrementAndGet();
        }
    }

    /** Substitutes {@code {varName}} tokens from {@code vars}; leaves unknown tokens intact. */
    static String interpolate(String template, Map<String, String> vars) {
        if (template == null || vars.isEmpty() || !template.contains("{")) return template;
        Matcher m = TEMPLATE_VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String val = vars.get(key);
            m.appendReplacement(sb, Matcher.quoteReplacement(val != null ? val : m.group(0)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Extracts a scalar field from a JSON object (or the first element of a JSON array), supporting
     * dot-separated nested paths like {@code "data.token"}.
     */
    static String extractJsonField(String json, String fieldPath) {
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || node.isNull()) return null;
            if (node.isArray() && !node.isEmpty()) node = node.get(0);
            for (String part : fieldPath.split("\\.")) {
                if (node == null || node.isMissingNode() || node.isNull()) return null;
                if (node.isArray() && !node.isEmpty()) node = node.get(0);
                node = node.path(part);
            }
            if (node == null || node.isMissingNode() || node.isNull()) return null;
            return node.isValueNode() ? node.asText() : node.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static long[] snapshotArray(ConcurrentLinkedQueue<Long> q) {
        Object[] objs = q.toArray();
        long[] arr = new long[objs.length];
        for (int i = 0; i < objs.length; i++) arr[i] = (Long) objs[i];
        return arr;
    }

    private static double avgMs(long[] sortedNanos) {
        if (sortedNanos.length == 0) return 0.0;
        double sum = 0.0;
        for (long v : sortedNanos) sum += v;
        return (sum / sortedNanos.length) / 1e6;
    }

    private static double percentileMs(long[] sortedNanos, double p) {
        if (sortedNanos.length == 0) return 0.0;
        long[] copy = sortedNanos;
        int idx = (int) Math.ceil(p * copy.length) - 1;
        idx = Math.max(0, Math.min(idx, copy.length - 1));
        return copy[idx] / 1e6;
    }

    private static final class StepAccumulator {
        private final JourneyStep step;
        private final AtomicLong requests = new AtomicLong();
        private final AtomicLong errors = new AtomicLong();
        private final ConcurrentLinkedQueue<Long> latenciesNs = new ConcurrentLinkedQueue<>();

        StepAccumulator(JourneyStep step) {
            this.step = step;
        }

        void record(long durationNs, boolean ok) {
            requests.incrementAndGet();
            if (!ok) errors.incrementAndGet();
            latenciesNs.add(durationNs);
        }

        JourneyResult.StepMetrics summarize(double durationSec) {
            long reqs = requests.get();
            long errs = errors.get();
            long[] arr = snapshotArray(latenciesNs);
            Arrays.sort(arr);
            return new JourneyResult.StepMetrics(
                    step.name(),
                    step.method(),
                    step.path(),
                    reqs,
                    errs,
                    reqs == 0 ? 0.0 : (double) errs / reqs,
                    avgMs(arr),
                    percentileMs(arr, 0.50),
                    percentileMs(arr, 0.95),
                    percentileMs(arr, 0.99),
                    reqs / durationSec);
        }
    }
}
