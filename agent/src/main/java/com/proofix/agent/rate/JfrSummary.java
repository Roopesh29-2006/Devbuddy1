package com.proofix.agent.rate;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The Java Flight Recording of a local-mode test: written by the app's JVM (DevBuddy added
 * {@code -XX:StartFlightRecording}), saved with {@code jcmd <pid> JFR.dump} before the app is stopped (a hard stop
 * would lose it), then summed up here. Outside calls are named by port only, never by host.
 */
public final class JfrSummary {
    private JfrSummary() {}

    static final int TOP = 5;

    /** Saves the app's recording to {@code file}: null when saved, else why not (plain words). */
    public static String dump(long pid, Path file, Duration timeout) {
        if (pid < 0) return "the app's process is not known";
        Path jcmd = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().startsWith("windows") ? "jcmd.exe" : "jcmd");
        if (!Files.isRegularFile(jcmd)) return "jcmd was not found next to DevBuddy's Java";
        List<Long> pids = new ArrayList<>();
        pids.add(pid);
        ProcessHandle.of(pid).ifPresent(h -> h.descendants().forEach(d -> pids.add(d.pid())));
        for (long p : pids) {
            try {
                Files.createDirectories(file.toAbsolutePath().getParent());
                Process proc = new ProcessBuilder(jcmd.toString(), Long.toString(p), "JFR.dump", "filename=" + file.toAbsolutePath())
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!proc.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                    continue;
                }
                if (proc.exitValue() == 0 && Files.isRegularFile(file) && Files.size(file) > 0) return null;
            } catch (IOException e) {
                // try the next process
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
        return "the flight recording could not be saved from the app (jcmd JFR.dump failed)";
    }

    /** Sums up a recording; events outside [from, to] are left out (null: no limit). */
    public static Signals.Jfr read(Path file, Instant from, Instant to) throws IOException {
        double cpuAppSum = 0, cpuAppMax = 0, cpuMachineSum = 0;
        int cpuN = 0;
        long gcN = 0;
        double gcTotal = 0, gcMax = 0;
        long lockN = 0;
        double lockTotal = 0;
        Map<String, double[]> locks = new HashMap<>();
        long parkN = 0;
        double parkTotal = 0;
        Map<String, double[]> reads = new HashMap<>();
        Map<String, Long> methods = new HashMap<>();
        long samples = 0;
        Instant first = null, last = null;
        try (RecordingFile rf = new RecordingFile(file)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                Instant t = e.getStartTime();
                if ((from != null && t.isBefore(from)) || (to != null && t.isAfter(to))) continue;
                if (first == null || t.isBefore(first)) first = t;
                if (last == null || t.isAfter(last)) last = t;
                switch (e.getEventType().getName()) {
                    case "jdk.CPULoad" -> {
                        double app = e.getFloat("jvmUser") + e.getFloat("jvmSystem");
                        cpuAppSum += app;
                        cpuAppMax = Math.max(cpuAppMax, app);
                        cpuMachineSum += e.getFloat("machineTotal");
                        cpuN++;
                    }
                    case "jdk.GarbageCollection" -> {
                        double ms = e.getDuration("sumOfPauses").toNanos() / 1e6;
                        gcN++;
                        gcTotal += ms;
                        gcMax = Math.max(gcMax, e.getDuration("longestPause").toNanos() / 1e6);
                    }
                    case "jdk.JavaMonitorEnter" -> {
                        double ms = e.getDuration().toNanos() / 1e6;
                        lockN++;
                        lockTotal += ms;
                        String cls = e.getClass("monitorClass") == null ? "unknown" : e.getClass("monitorClass").getName();
                        double[] a = locks.computeIfAbsent(cls, k -> new double[2]);
                        a[0] += ms;
                        a[1]++;
                    }
                    case "jdk.ThreadPark" -> {
                        parkN++;
                        parkTotal += e.getDuration().toNanos() / 1e6;
                    }
                    case "jdk.SocketRead" -> {
                        String key = "port " + e.getInt("port");
                        double ms = e.getDuration().toNanos() / 1e6;
                        double[] a = reads.computeIfAbsent(key, k -> new double[2]);
                        a[0] = Math.max(a[0], ms);
                        a[1]++;
                    }
                    case "jdk.ExecutionSample" -> {
                        RecordedStackTrace st = e.getStackTrace();
                        if (st == null || st.getFrames().isEmpty()) break;
                        samples++;
                        String m = method(st);
                        methods.merge(m, 1L, Long::sum);
                    }
                    default -> {
                    }
                }
            }
        }
        double secs = first == null ? 0 : Duration.between(first, last).toMillis() / 1000.0;
        final long total = samples;
        List<Signals.Named> topLocks = top(locks, false);
        List<Signals.Named> slow = top(reads, false);
        List<Signals.Named> hot = methods.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(TOP)
                .map(x -> new Signals.Named(x.getKey(), total == 0 ? 0 : (double) x.getValue() / total, x.getValue())).toList();
        return new Signals.Jfr(cpuN == 0 ? 0 : cpuAppSum / cpuN, cpuAppMax, cpuN == 0 ? 0 : cpuMachineSum / cpuN, gcN, gcTotal, gcMax,
                lockN, lockTotal, topLocks, parkN, parkTotal, slow, hot, secs);
    }

    /** The top frame in the app's own code if there is one in the first frames, else the top frame. */
    static String method(RecordedStackTrace st) {
        List<RecordedFrame> fs = st.getFrames();
        for (int i = 0; i < Math.min(fs.size(), 12); i++) {
            String t = fs.get(i).getMethod().getType().getName();
            if (!t.startsWith("java.") && !t.startsWith("jdk.") && !t.startsWith("sun.") && !t.startsWith("org.springframework.")
                    && !t.startsWith("org.apache.") && !t.startsWith("com.zaxxer.") && !t.startsWith("org.hibernate.")) {
                return shortName(t) + "." + fs.get(i).getMethod().getName();
            }
        }
        return shortName(fs.get(0).getMethod().getType().getName()) + "." + fs.get(0).getMethod().getName();
    }

    static String shortName(String cls) {
        int i = cls.lastIndexOf('.');
        return i < 0 ? cls : cls.substring(i + 1);
    }

    private static List<Signals.Named> top(Map<String, double[]> m, boolean byCount) {
        return m.entrySet().stream().sorted(Comparator.comparingDouble((Map.Entry<String, double[]> x) -> x.getValue()[byCount ? 1 : 0]).reversed())
                .limit(TOP).map(x -> new Signals.Named(x.getKey(), x.getValue()[0], (long) x.getValue()[1])).toList();
    }
}
