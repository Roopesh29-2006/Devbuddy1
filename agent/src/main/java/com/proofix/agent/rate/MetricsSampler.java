package com.proofix.agent.rate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Reads the app's Actuator metrics ({@link Signals#METRICS}) once a second while the rate test runs, each sample
 * tagged with the level running at the time. Only GETs to the verified management address; a metric the app does
 * not expose (any answer but 200) is dropped after the first try. If none answers, the reason says so.
 */
public final class MetricsSampler implements RateStepUp.Listener {

    private final VerifiedTarget management;
    private final String base;
    private final RequestAuth auth;
    private final HttpClient client;
    private final Duration every;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, List<Signals.Sample>> samples = new ConcurrentHashMap<>();
    private final List<String> active = new CopyOnWriteArrayList<>(Signals.METRICS);
    private volatile int level = -1;
    private volatile boolean running;
    private volatile String firstFailure;
    private Thread thread;
    private final long t0 = System.nanoTime();

    /** {@code actuatorBase}: e.g. "/actuator" (see {@link #actuatorBase}). */
    public MetricsSampler(VerifiedTarget management, String actuatorBase, RequestAuth auth, Duration every) {
        this.management = management;
        this.base = actuatorBase;
        this.auth = auth;
        this.every = every;
        this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    /** Actuator's base path from the health page: "/actuator/health" gives "/actuator"; anything else "/actuator". */
    public static String actuatorBase(String healthUrl) {
        String h = healthUrl == null ? "" : healthUrl.replaceAll("[?#].*", "");
        int i = h.lastIndexOf("/health");
        return i > 0 ? h.substring(0, i) : i == 0 ? "" : "/actuator";
    }

    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("devbuddy-metrics").start(() -> {
            while (running) {
                long next = System.nanoTime() + every.toNanos();
                sampleOnce();
                long wait = next - System.nanoTime();
                if (wait > 0) {
                    try {
                        Thread.sleep(Duration.ofNanos(wait));
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
    }

    /** One round over the metrics still active. */
    void sampleOnce() {
        int lv = level;
        long at = (System.nanoTime() - t0) / 1_000_000;
        for (String name : active) {
            Double v = read(name);
            if (v == null) {
                if (!samples.containsKey(name)) active.remove(name);
                continue;
            }
            samples.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).add(new Signals.Sample(at, lv, v));
        }
    }

    Double read(String name) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(management.resolve(base + "/metrics/" + name)).timeout(Duration.ofSeconds(2)).GET();
            auth.apply(b);
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                if (firstFailure == null) firstFailure = "the app's metrics page answered " + r.statusCode();
                return null;
            }
            return value(json.readTree(r.body()), name);
        } catch (AngioException | java.io.IOException e) {
            if (firstFailure == null) firstFailure = "the app's metrics page could not be read";
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** VALUE, or for a timer (jvm.gc.pause) its MAX in milliseconds. */
    static Double value(JsonNode n, String name) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (JsonNode x : n.path("measurements")) m.put(x.path("statistic").asText(), x.path("value").asDouble());
        if (name.equals("jvm.gc.pause")) return m.containsKey("MAX") ? m.get("MAX") * 1000 : null;
        Double v = m.get("VALUE");
        if (v == null) v = m.get("COUNT");
        return v == null || v.isNaN() ? null : v;
    }

    @Override
    public void levelStarts(int index, double rate, Duration duration) {
        level = index;
    }

    @Override
    public void levelDone(int index, RateLoadGenerator.LevelResult r) {
        level = -1;
    }

    /** Stops sampling; the metrics read, or the reason none were. */
    public Signals.Metrics finish() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Map<String, Signals.Series> out = new LinkedHashMap<>();
        for (String n : Signals.METRICS) {
            List<Signals.Sample> s = samples.get(n);
            if (s != null && !s.isEmpty()) out.put(n, new Signals.Series(n, new ArrayList<>(s)));
        }
        String why = out.isEmpty() ? (firstFailure == null ? "no metric was read" : firstFailure
                + " (expose Actuator metrics: start.exposeMetrics, or management.endpoints.web.exposure.include=health,metrics)") : null;
        return new Signals.Metrics(out, why);
    }
}
