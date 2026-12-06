package com.proofix.agent.rate;

import java.util.List;
import java.util.Map;

/**
 * What DevBuddy read from inside the app during a rate test, besides the load numbers: Actuator metrics sampled
 * every second (when exposed) and the Java Flight Recording summary (local mode). Anything not read is absent
 * here, with the reason; it is never guessed.
 */
public record Signals(Map<String, Series> metrics, String metricsWhyMissing, Jfr jfr, String jfrWhyMissing, Db db) {

    public Signals(Map<String, Series> metrics, String metricsWhyMissing, Jfr jfr, String jfrWhyMissing) {
        this(metrics, metricsWhyMissing, jfr, jfrWhyMissing, null);
    }

    public static Signals none(String metricsWhy, String jfrWhy) {
        return new Signals(Map.of(), metricsWhy, null, jfrWhy);
    }

    public Signals withDb(Db d) {
        return new Signals(metrics, metricsWhyMissing, jfr, jfrWhyMissing, d);
    }

    /**
     * Database use per page from the tracing agent's traces (a sample of requests over the whole test), most calls per
     * request first; {@code whyMissing} when there are none.
     */
    public record Db(List<com.proofix.runner.angio.TraceFile.PageDb> pages, double sampleRatio, String whyMissing) {}

    /** One metric over the test: one sample per second, {@code level} = the level index it fell in (-1: between). */
    public record Series(String name, List<Sample> samples) {
        public Double maxIn(int level) {
            Double m = null;
            for (Sample s : samples) if (s.level() == level && (m == null || s.value() > m)) m = s.value();
            return m;
        }

        public Double avgIn(int level) {
            double sum = 0;
            int n = 0;
            for (Sample s : samples) {
                if (s.level() == level) {
                    sum += s.value();
                    n++;
                }
            }
            return n == 0 ? null : sum / n;
        }

        public Double max() {
            Double m = null;
            for (Sample s : samples) if (m == null || s.value() > m) m = s.value();
            return m;
        }
    }

    public record Sample(long atMillis, int level, double value) {}

    /** The metrics read, or why none were. */
    public record Metrics(Map<String, Series> series, String whyMissing) {}

    /**
     * The flight recording's summary. {@code cpuMachineAvg} / {@code cpuAppAvg}: shares 0..1 (jdk.CPULoad);
     * GC pauses in ms; lock waits (jdk.JavaMonitorEnter) and parking (jdk.ThreadPark) counts and total ms;
     * {@code slowSocketReads}: the slowest outside calls (jdk.SocketRead), host:port only;
     * {@code hotMethods}: the top sampled methods (jdk.ExecutionSample) with their share of samples.
     */
    public record Jfr(double cpuAppAvg, double cpuAppMax, double cpuMachineAvg, long gcPauses, double gcPauseTotalMs,
                      double gcPauseMaxMs, long lockWaits, double lockWaitTotalMs, List<Named> topLocks, long parks,
                      double parkTotalMs, List<Named> slowSocketReads, List<Named> hotMethods, double recordedSeconds) {}

    /** A name with a number: a lock class with its wait ms, an endpoint with its slowest read ms, a method with its share. */
    public record Named(String name, double value, long count) {}

    /** The Actuator metric names DevBuddy reads (each one, when the app exposes it). */
    public static final List<String> METRICS = List.of(
            "hikaricp.connections.pending", "hikaricp.connections.active", "hikaricp.connections.max",
            "tomcat.threads.busy", "tomcat.threads.config.max", "executor.active",
            "process.cpu.usage", "system.cpu.usage", "jvm.gc.pause", "jvm.memory.used", "jvm.memory.max");
}
