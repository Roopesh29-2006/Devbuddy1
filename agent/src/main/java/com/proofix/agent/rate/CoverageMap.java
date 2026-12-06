package com.proofix.agent.rate;

import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * For each area (database pool, database time and queries, web threads, CPU, memory and GC, locks, outside services,
 * errors): fine (with evidence), a problem (with evidence), or not checked (with the reason). An area with no data is
 * always "not checked", never "fine". Then the bottleneck, if the evidence names one, and whether a bigger server would
 * move the limit. All rules are here, in code; thresholds are named constants.
 */
public final class CoverageMap {
    private CoverageMap() {}

    /** NEAR_LIMIT: fine at this rate, but the most likely limit above it. */
    public enum Status { FINE, NEAR_LIMIT, PROBLEM, NOT_CHECKED }

    public record Area(String name, Status status, String evidence) {}

    /** {@code kind}: SETTING (pool, threads), LOCK, CPU, or NONE; {@code advice}: fix versus a bigger server, in plain words. */
    public record Bottleneck(String kind, String area, String advice) {}

    public record Result(List<Area> areas, Bottleneck bottleneck, int levelIndex, String levelText) {}

    /** CPU is near the limit from these shares: the app's own, or the whole machine's. */
    public static final double CPU_NEAR_APP = 0.70;
    public static final double CPU_NEAR_MACHINE = 0.85;
    public static final double THREADS_FULL = 0.95;
    public static final double GC_SHARE_HIGH = 0.05;
    public static final double GC_MAX_PAUSE_MS = 500;
    /** Lock waits per second of recording above this many ms mean threads spent real time blocked. */
    public static final double LOCK_MS_PER_SECOND = 100;
    public static final double SLOW_OUTSIDE_MS = 1000;

    public static final String POOL = "Database pool";
    public static final String DB_TIME = "Database time and queries";
    public static final String THREADS = "Web threads";
    public static final String CPU = "CPU";
    public static final String MEMORY = "Memory and GC";
    public static final String LOCKS = "Locks";
    public static final String OUTSIDE = "Outside services";
    public static final String ERRORS = "Errors";

    /** The level the map judges: the knee when there is one, else the highest level the app (not the test machine) ran. */
    public static int judgedLevel(RateStepUp.Outcome o) {
        if (o.knee() != null) return o.knee().index();
        if (o.headroom() != null && o.headroom().kind() != RateStepUp.HeadroomKind.NOT_RUN) return o.headroom().fromIndex() - 1; // the target level
        for (int i = o.levels().size() - 1; i >= 0; i--) if (!o.levels().get(i).health().limited()) return i;
        return o.levels().size() - 1;
    }

    public static Result build(RateStepUp.Outcome o, Signals s, boolean tracing) {
        return build(o, s, tracing, false);
    }

    /** {@code targetMet}: the verdict is a measured yes; the advice then says nothing needs fixing at this load. */
    public static Result build(RateStepUp.Outcome o, Signals s, boolean tracing, boolean targetMet) {
        int li = judgedLevel(o);
        String at = li < 0 ? "no level" : "at " + Fmt.rate(o.levels().get(li).offeredRate()) + " requests per second (level " + (li + 1) + ")";
        List<Area> areas = new ArrayList<>();
        Area pool = pool(s, li, at);
        Area threads = threads(s, li, at);
        Area cpu = cpu(s, li, at);
        Area locks = locks(s);
        areas.add(pool);
        Area dbArea = db(s);
        areas.add(dbArea);
        areas.add(threads);
        areas.add(cpu);
        areas.add(memory(s, li, at));
        areas.add(locks);
        areas.add(outside(s));
        areas.add(errors(o, li, at));

        Bottleneck b;
        Area closest = Stream.of(pool, dbArea, threads, locks, cpu).filter(a -> a.status() == Status.PROBLEM || a.status() == Status.NEAR_LIMIT).findFirst().orElse(null);
        if (o.inconclusive()) {
            b = new Bottleneck("NONE", null, "The test was inconclusive, so DevBuddy names no bottleneck and cannot say whether a bigger "
                    + "server would help. " + RateTest.WHAT_TO_DO);
        } else if (targetMet) {
            b = new Bottleneck("NONE", closest == null ? null : closest.name(), "Nothing needs fixing at this load: the app met the goal at "
                    + "the target rate." + (closest == null ? "" : " Closest to its limit there: " + closest.name() + " (" + closest.evidence()
                    + "); watch it if the load grows."));
        } else if (pool.status() == Status.PROBLEM) {
            b = new Bottleneck("SETTING", POOL, "A bigger server will not move this limit much: requests wait for one of a fixed number of "
                    + "database connections, and more CPU or memory does not add connections. Raise the pool size (if the database can "
                    + "take more connections) or make each request hold a connection for less time (fewer or faster queries).");
        } else if (dbArea.status() == Status.PROBLEM) {
            b = new Bottleneck("DB", DB_TIME, "A bigger server will not move this limit much: the time goes to the database calls each "
                    + "request makes. Fewer calls per request (fetch together what is now fetched one by one) or faster queries help most.");
        } else if (threads.status() == Status.PROBLEM) {
            b = new Bottleneck("SETTING", THREADS, "A bigger server will not move this limit much: every web thread was busy, and the "
                    + "number of threads is a setting (server.tomcat.threads.max), not the size of the machine. Find what the threads "
                    + "wait for (database, outside calls, locks) first; raising the thread count only helps if they wait on something "
                    + "that has room.");
        } else if (locks.status() == Status.PROBLEM) {
            b = new Bottleneck("LOCK", LOCKS, "A bigger server will not move this limit much: threads wait for each other on a lock, "
                    + "so more cores mostly add waiting threads. Shorten or remove the locked section (the most waited-for lock is named in the Locks row of the report's coverage map).");
        } else if (cpu.status() == Status.PROBLEM || cpu.status() == Status.NEAR_LIMIT) {
            b = new Bottleneck("CPU", CPU, "CPU is the most likely limit: more CPU (a bigger server, or more instances behind a load "
                    + "balancer) raises it, and so does making the hottest methods cheaper. In local mode DevBuddy's load shares the "
                    + "machine, so remote mode shows the app's own share.");
        } else {
            boolean anyChecked = areas.stream().anyMatch(a -> a.status() != Status.NOT_CHECKED && !a.name().equals(ERRORS));
            b = new Bottleneck("NONE", null, anyChecked
                    ? "No checked area shows a clear limit, so DevBuddy cannot say whether a bigger server would help. See the areas "
                    + "marked not checked: the cause may be there."
                    : "Too few areas could be checked to name a cause or say whether a bigger server would help. Expose Actuator "
                    + "metrics and use local mode (flight recording) for a fuller picture.");
        }
        return new Result(List.copyOf(areas), b, li, at);
    }

    static Signals.Series series(Signals s, String name) {
        return s.metrics().get(name);
    }

    static String missing(Signals s, String what) {
        String why = s.metricsWhyMissing();
        return what + " not available" + (why == null ? " (the app does not report them)" : " (" + why + ")");
    }

    static Area pool(Signals s, int li, String at) {
        Signals.Series pending = series(s, "hikaricp.connections.pending");
        Signals.Series active = series(s, "hikaricp.connections.active");
        Signals.Series max = series(s, "hikaricp.connections.max");
        if (pending == null || active == null || pending.maxIn(li) == null) {
            return new Area(POOL, Status.NOT_CHECKED, missing(s, "HikariCP pool metrics"));
        }
        double p = pending.maxIn(li);
        double a = active.maxIn(li) == null ? 0 : active.maxIn(li);
        Double m = max == null ? null : max.max();
        String of = m == null ? "" : " of " + Math.round(m);
        if (p > 0) {
            return new Area(POOL, Status.PROBLEM, String.format(Locale.ROOT,
                    "%s up to %d requests waited for a database connection; up to %d%s connections were in use.", at, Math.round(p),
                    Math.round(a), of));
        }
        return new Area(POOL, Status.FINE, String.format(Locale.ROOT,
                "%s no request waited for a connection (pending 0); at most %d%s connections were in use.", at, Math.round(a), of));
    }

    static Area threads(Signals s, int li, String at) {
        Signals.Series busy = series(s, "tomcat.threads.busy");
        Signals.Series max = series(s, "tomcat.threads.config.max");
        if (busy == null || max == null || busy.maxIn(li) == null || max.max() == null) {
            return new Area(THREADS, Status.NOT_CHECKED, missing(s, "Tomcat thread metrics"));
        }
        double b = busy.maxIn(li);
        double m = max.max();
        String text = String.format(Locale.ROOT, "%s up to %d of %d web threads were busy.", at, Math.round(b), Math.round(m));
        return new Area(THREADS, m > 0 && b >= THREADS_FULL * m ? Status.PROBLEM : Status.FINE, text);
    }

    static Area cpu(Signals s, int li, String at) {
        Signals.Series proc = series(s, "process.cpu.usage");
        Double v = proc == null ? null : proc.maxIn(li);
        String source = "Actuator process.cpu.usage";
        if (v == null && s.jfr() != null) {
            v = s.jfr().cpuAppMax();
            source = "the flight recording (whole test)";
            at = "during the test";
        }
        if (v == null) return new Area(CPU, Status.NOT_CHECKED, missing(s, "CPU metrics") + "; no flight recording either");
        String text = String.format(Locale.ROOT, "%s the app used up to %.0f%% of the machine's CPU (%s).", at, 100 * v, source);
        if (s.jfr() != null && !s.jfr().hotMethods().isEmpty()) {
            Signals.Named hot = s.jfr().hotMethods().get(0);
            text += String.format(Locale.ROOT, " Busiest code: %s (%.0f%% of CPU samples).", hot.name(), 100 * hot.value());
        }
        Signals.Series sys = series(s, "system.cpu.usage");
        Double machine = sys == null ? null : sys.maxIn(li);
        if (machine != null) text += String.format(Locale.ROOT, " The whole machine was at up to %.0f%%.", 100 * machine);
        boolean near = v >= CPU_NEAR_APP || machine != null && machine >= CPU_NEAR_MACHINE;
        if (near) {
            text += " Near the limit: CPU is the most likely limit above this rate. In local mode DevBuddy's load shares this machine, "
                    + "so part of the machine's CPU was DevBuddy's.";
            return new Area(CPU, Status.NEAR_LIMIT, text);
        }
        text += String.format(Locale.ROOT, " Below the marks of %.0f%% for the app and %.0f%% for the whole machine.", 100 * CPU_NEAR_APP,
                100 * CPU_NEAR_MACHINE);
        return new Area(CPU, Status.FINE, text);
    }

    /** A page with this many database calls per request or more: likely one query per row (the "N+1" pattern). */
    public static final double DB_CALLS_HIGH = 10;
    /** The database's share of the server time per request above which it is where the time goes. */
    public static final double DB_SHARE_HIGH = 0.5;

    static Area db(Signals s) {
        Signals.Db d = s.db();
        if (d == null) {
            return new Area(DB_TIME, Status.NOT_CHECKED, "needs the OpenTelemetry tracing agent: it ships in the DevBuddy package "
                    + "(lib folder) and runs in local mode with start.tracing on; without it database calls are not counted");
        }
        if (d.pages().isEmpty()) {
            return new Area(DB_TIME, Status.NOT_CHECKED, d.whyMissing() == null ? "the tracing agent ran, but no traced request arrived" : d.whyMissing());
        }
        long traced = 0;
        double calls = 0, dbMs = 0, serverMs = 0;
        for (var p : d.pages()) {
            traced += p.traced();
            calls += p.dbCallsAvg() * p.traced();
            dbMs += p.dbMsAvg() * p.traced();
            serverMs += p.serverMsAvg() * p.traced();
        }
        var top = d.pages().get(0);
        String text = String.format(Locale.ROOT, "During the test (%,d traced requests, %.0f%% of all) a request made %.1f database calls and "
                        + "spent %.1f ms in the database on average. Most calls per request: %s, %.1f calls (%.1f ms).",
                traced, 100 * d.sampleRatio(), calls / traced, dbMs / traced, top.page(), top.dbCallsAvg(), top.dbMsAvg());
        if (top.dbCallsAvg() >= DB_CALLS_HIGH) {
            return new Area(DB_TIME, Status.PROBLEM, text + " That many calls per request usually means one query per row "
                    + "(the \"N+1\" pattern); fetching them together usually helps more than a bigger server.");
        }
        if (serverMs > 0 && dbMs / serverMs >= DB_SHARE_HIGH) {
            return new Area(DB_TIME, Status.PROBLEM, text + String.format(Locale.ROOT, " The database took %.0f%% of the server time.",
                    100 * dbMs / serverMs));
        }
        return new Area(DB_TIME, Status.FINE, text);
    }

    static Area memory(Signals s, int li, String at) {
        if (s.jfr() != null && s.jfr().recordedSeconds() > 0) {
            Signals.Jfr j = s.jfr();
            double share = j.gcPauseTotalMs() / (j.recordedSeconds() * 1000);
            String text = String.format(Locale.ROOT, "%d GC pauses, %.0f ms in all (%.1f%% of the test), the longest %.0f ms (flight recording).",
                    j.gcPauses(), j.gcPauseTotalMs(), 100 * share, j.gcPauseMaxMs());
            return new Area(MEMORY, share > GC_SHARE_HIGH || j.gcPauseMaxMs() > GC_MAX_PAUSE_MS ? Status.PROBLEM : Status.FINE, text);
        }
        Signals.Series used = series(s, "jvm.memory.used");
        Signals.Series pause = series(s, "jvm.gc.pause");
        if (used == null && pause == null) return new Area(MEMORY, Status.NOT_CHECKED, missing(s, "JVM memory and GC metrics") + "; no flight recording");
        if (pause != null && pause.maxIn(li) != null) {
            double ms = pause.maxIn(li);
            return new Area(MEMORY, ms > GC_MAX_PAUSE_MS ? Status.PROBLEM : Status.FINE,
                    String.format(Locale.ROOT, "%s the longest GC pause was %.0f ms (Actuator jvm.gc.pause).", at, ms));
        }
        return new Area(MEMORY, Status.NOT_CHECKED, "only memory use was reported, not GC pauses; memory use alone does not show a problem");
    }

    static Area locks(Signals s) {
        if (s.jfr() == null) return new Area(LOCKS, Status.NOT_CHECKED, jfrMissing(s));
        Signals.Jfr j = s.jfr();
        // real contention only: threads blocked entering a synchronized lock. Thread parks are idle threads waiting for
        // work (pools, queues): normal, so left out.
        double perSecond = j.recordedSeconds() <= 0 ? 0 : j.lockWaitTotalMs() / j.recordedSeconds();
        String parks = " Thread parks (normal idle waiting, not a problem) are left out.";
        if (j.lockWaits() == 0) return new Area(LOCKS, Status.FINE, "No thread waited for a lock held by another." + parks);
        if (perSecond > LOCK_MS_PER_SECOND) {
            String top = j.topLocks().isEmpty() ? "" : " Most waited-for: " + j.topLocks().get(0).name() + ".";
            return new Area(LOCKS, Status.PROBLEM, String.format(Locale.ROOT, "Threads often waited for each other's locks: %d waits, "
                    + "blocking requests for about %.0f ms in every second of the test.%s%s", j.lockWaits(), perSecond, top, parks));
        }
        return new Area(LOCKS, Status.FINE, String.format(Locale.ROOT,
                "Threads rarely waited for each other's locks (%d short waits, well within normal).%s", j.lockWaits(), parks));
    }

    static Area outside(Signals s) {
        if (s.jfr() == null) return new Area(OUTSIDE, Status.NOT_CHECKED, jfrMissing(s));
        List<Signals.Named> reads = s.jfr().slowSocketReads();
        if (reads.isEmpty()) {
            return new Area(OUTSIDE, Status.FINE, "no socket read over the flight recorder's threshold (20 ms) was recorded: no slow outside call.");
        }
        Signals.Named worst = reads.get(0);
        String text = String.format(Locale.ROOT, "The slowest reads from outside services: %s up to %.0f ms (%d reads over 20 ms).",
                worst.name(), worst.value(), worst.count());
        return new Area(OUTSIDE, worst.value() > SLOW_OUTSIDE_MS ? Status.PROBLEM : Status.FINE, text);
    }

    static String jfrMissing(Signals s) {
        return s.jfrWhyMissing() == null ? "no flight recording (it runs in local mode only)" : s.jfrWhyMissing();
    }

    static Area errors(RateStepUp.Outcome o, int li, String at) {
        if (li < 0) return new Area(ERRORS, Status.NOT_CHECKED, "no level was measured");
        RateLoadGenerator.LevelResult l = o.levels().get(li);
        StringBuilder kinds = new StringBuilder();
        l.errors().forEach((k, v) -> {
            if (v > 0) kinds.append(kinds.length() == 0 ? "" : ", ").append(v).append(' ').append(k);
        });
        String text = String.format(Locale.ROOT, "%s %s of answers were errors%s.", at, Fmt.pct(l.errorShare()),
                kinds.length() == 0 ? "" : " (" + kinds + ")");
        return new Area(ERRORS, l.errorShare() > RateStepUp.ERROR_SHARE ? Status.PROBLEM : Status.FINE, text);
    }
}
