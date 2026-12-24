package com.proofix.agent.polyglot;

import com.proofix.agent.Thresholds;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.approval.Approver;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Tests another connection pool size of a Flask or Django app: the app is started four times (old, new, new, old) with
 * the size only in the environment of that start, and gets the same load each time. The size that counts is the one the
 * app's pool really has, read by the tracing: a setting that doesn't reach the pool is never called tested.
 */
public final class PoolTest {

    static final int MAX_SIZE = 80;
    static final int SECONDS = 10;
    static final double MAX_ERROR_SHARE = 0.01;

    public static final String HELPED = "HELPED";
    public static final String NO_CHANGE = "NO REAL CHANGE";
    public static final String WORSE = "MADE IT WORSE";
    public static final String NOT_RUN = "NOT RUN";

    public record Request(String variable, int value, String method, String page, List<Integer> levels, int secondsPerLevel, int targetP95Ms,
                          String startCommand, String baseUrl, String healthPath) {}

    public record Proposal(PoolSetting setting, int value, String page, List<Integer> levels, int seconds, Duration estimate) implements Approver.Ask {
        @Override
        public String question() {
            return "Test " + setting.variable() + " = " + value + " (now " + setting.current() + ") on " + page + "? DevBuddy will start your app four times, "
                    + "with the old and the new value in turn, and run the same load test each time ("
                    + String.join(", ", levels.stream().map(String::valueOf).toList()) + (levels.equals(List.of(1)) ? " user, " : " users, ") + seconds
                    + " s each): about " + Approver.roughly(estimate) + " plus app starts. The value is set only for these starts: no file is changed, and "
                    + "your app gets its old value back. Your database must allow at least " + (value + (setting.mayOverflow() ? 10 : 0))
                    + " connections for this app. [y/n] ";
        }
    }

    /** One start of the app at the compared level. */
    record Run(double p95Ms, double avgMs, double errorShare, double waitMs, CallSites sites) {}

    private static final class Refused extends Exception {
        Refused(String why) {
            super(why);
        }
    }

    private final PolyglotRepoService service;
    private final Approver approver;
    private final Consumer<String> say;
    private final Map<String, String> env;

    public PoolTest(PolyglotRepoService service, Approver approver, Consumer<String> say, Map<String, String> env) {
        this.service = service;
        this.approver = approver;
        this.say = say;
        this.env = env;
    }

    /** The pool sizes DevBuddy can see in the app's code; empty for an app it can't test. */
    public static List<PoolSetting> settings(RepoAnalysis app, Map<String, String> env) {
        if (!Set.of("flask", "django").contains(app.primaryFramework())) return List.of();
        try {
            return PoolSetting.find(app.repoPath(), app.repoPath().resolve(app.appPath()).normalize(), env);
        } catch (IOException e) {
            return List.of();
        }
    }

    /** "result": one of the four words above; {@code stopApp} is called right before the first start, the caller restarts the person's app. */
    public Map<String, Object> run(RepoAnalysis app, Request q, Runnable stopApp) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("page", q.method() + " " + q.page());
        out.put("setting", q.variable());
        out.put("value", q.value());
        out.put("targetP95Ms", q.targetP95Ms());
        boolean[] started = {false};
        try {
            test(app, q, () -> {
                stopApp.run();
                started[0] = true;
            }, out);
        } catch (Refused | RepoProof.Refused e) {
            notRun(out, e.getMessage());
        } catch (AngioException | RuntimeException e) {
            notRun(out, "the test stopped: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } finally {
            if (started[0]) { // a test that never began leaves the person's app alone
                service.stopApp();
                RepoProof.portFree(q.baseUrl()); // the person's own app is started next
            }
        }
        return out;
    }

    private static void notRun(Map<String, Object> out, String why) {
        out.put("result", NOT_RUN);
        out.put("why", why);
    }

    private void test(RepoAnalysis app, Request q, Runnable stopApp, Map<String, Object> out) throws Refused, RepoProof.Refused, AngioException {
        if (!Set.of("flask", "django").contains(app.primaryFramework())) throw new Refused("testing a setting covers Flask and Django for now");
        if (!q.method().equals("GET")) throw new Refused("a setting is tested with GET pages only, so your data never changes");
        LoopbackGuard.check(q.baseUrl());
        String address = RepoProof.addresses(app, new RepoProof.Request("", q.method(), q.page(), List.of(), q.levels(), q.secondsPerLevel(),
                q.targetP95Ms(), "", q.baseUrl(), q.healthPath(), "")).get(0);
        PoolSetting s = settings(app, env).stream().filter(x -> q.variable().equals(x.variable())).findFirst()
                .orElseThrow(() -> new Refused(q.variable() + " isn't a pool size that your app reads from its environment"));
        if (s.current() == null) throw new Refused("DevBuddy can't see the current value of " + s.variable() + ". Set it before you start DevBuddy");
        if (q.value() < 1 || q.value() > MAX_SIZE) {
            throw new Refused("choose a pool size from 1 to " + MAX_SIZE + ": PostgreSQL allows 100 connections in all, unless it is set up differently");
        }
        if (q.value() == s.current()) throw new Refused(s.variable() + " is " + s.current() + " already");
        out.put("current", s.current());
        Duration estimate = Duration.ofSeconds(4L * (RepoProof.WARM_UP_SECONDS + (long) q.levels().size() * q.secondsPerLevel()));
        if (approver == null || !approver.approve(new Proposal(s, q.value(), q.method() + " " + address, q.levels(), q.secondsPerLevel(), estimate))) {
            throw new Refused("you said no to the test");
        }
        stopApp.run();
        if (!RepoProof.portFree(q.baseUrl()) || ReadyCheck.portBusy(q.baseUrl())) {
            throw new Refused("another program is using " + q.baseUrl() + ". Stop it first, so DevBuddy can start your app there");
        }

        List<Map<Integer, Run>> old = new ArrayList<>();
        List<Map<Integer, Run>> with = new ArrayList<>();
        for (boolean changed : new boolean[] {false, true, true, false}) {
            int size = changed ? q.value() : s.current();
            say.accept("Setting test: starting your app with " + s.variable() + " = " + size + " (run " + ((changed ? with : old).size() + 1) + " of 2)...");
            (changed ? with : old).add(one(app, q, address, s, size));
        }
        int users = q.levels().stream().filter(u -> old.stream().allMatch(r -> r.containsKey(u)) && with.stream().allMatch(r -> r.containsKey(u)))
                .max(Integer::compare).orElseThrow(() -> new Refused("the four runs have no common number of users"));
        decide(out, s, q, users, old.stream().map(r -> r.get(users)).toList(), with.stream().map(r -> r.get(users)).toList());
    }

    private Map<Integer, Run> one(RepoAnalysis app, Request q, String address, PoolSetting s, int size) throws Refused, AngioException {
        AppStarter.Started a = AppStarter.start(service, app, q.startCommand(), q.baseUrl(), q.healthPath(), false, x -> { }, approver,
                Map.of(s.variable(), String.valueOf(size)));
        if (a.failure() != null) {
            say.accept("Setting test: the app did not start: " + a.failure());
            throw new Refused("your app did not start with " + s.variable() + " = " + size + " (" + a.failure().lines().findFirst().orElse("").strip().replaceAll("[.:]+$", "") + ")");
        }
        if (a.notTraced() != null) throw new Refused("DevBuddy couldn't look inside the app, so it can't see its pool: " + a.notTraced());
        service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(q.baseUrl(), "GET", address, null, List.of(q.levels().get(0)), RepoProof.WARM_UP_SECONDS), null);
        InsideLook look = InsideLook.on(service.paths(), a.analysis(), a.checkBegins());
        PolyglotRepoService.QuickCheckResult r = service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(q.baseUrl(), "GET", address, null,
                q.levels(), q.secondsPerLevel()), null, look.open("GET", address));
        service.stopApp();
        RepoProof.portFree(q.baseUrl());
        Map<Integer, Run> out = new LinkedHashMap<>();
        for (PolyglotRepoService.LevelSummary l : r.levels()) {
            CallSites c = look.sites(l.users());
            double errors = l.requests() == 0 ? 1 : (double) l.errors() / l.requests();
            if (errors > 0.5) throw new Refused(Math.round(errors * 100) + "% of the requests failed with " + l.users() + (l.users() == 1 ? " user" : " users")
                    + " and " + s.variable() + " = " + size + ", so the times can't be compared. " + (l.successes() > 0
                    ? "The app may be overloaded (a development server turns requests away early): try fewer users" : "Check the address, the login and the data"));
            if (c == null || c.traced() == 0) continue;
            if (c.poolSize() == null) {
                throw new Refused("the app used no connection pool that DevBuddy knows in this run, so its size changes nothing. Is it running on SQLite?");
            }
            if (c.poolSize() != size) {
                throw new Refused("DevBuddy set " + s.variable() + " = " + size + ", but the app's pool has " + c.poolSize() + " connections. "
                        + "The app takes the size from somewhere else");
            }
            out.put(l.users(), new Run(l.p95Ms(), l.avgMs(), errors, c.waitMs(), c));
        }
        if (out.isEmpty()) throw new Refused("no request left a trace, so DevBuddy can't see the pool");
        say.accept("Setting test: at " + users(out) + ".");
        return out;
    }

    private static String users(Map<Integer, Run> runs) {
        return String.join(", ", runs.entrySet().stream().map(e -> e.getKey() + (e.getKey() == 1 ? " user " : " users ") + ms(e.getValue().p95Ms())
                + " (slowest 5%), waiting " + ms(e.getValue().waitMs())).toList());
    }

    /** The answer, in our code: both runs with the new size must be clearly different from both with the old one. */
    static void decide(Map<String, Object> out, PoolSetting s, Request q, int users, List<Run> old, List<Run> with) {
        double before = mean(old, Run::p95Ms);
        double after = mean(with, Run::p95Ms);
        double errorsBefore = mean(old, Run::errorShare);
        double errorsAfter = mean(with, Run::errorShare);
        double waitBefore = mean(old, Run::waitMs);
        double waitAfter = mean(with, Run::waitMs);
        double step = Thresholds.FIX_MIN_IMPROVEMENT;
        boolean faster = max(with) <= min(old) * (1 - step);
        boolean slower = min(with) >= max(old) * (1 + step);
        String result;
        if (errorsAfter > errorsBefore + MAX_ERROR_SHARE) result = WORSE;
        else if (errorsBefore > errorsAfter + MAX_ERROR_SHARE) result = HELPED; // failed requests are often fast: the times say little
        else result = faster ? HELPED : slower ? WORSE : NO_CHANGE;

        List<String> lines = new ArrayList<>();
        long pct = before <= 0 ? 0 : Math.round((after - before) / before * 100);
        lines.add("Slowest 5% at " + users + (users == 1 ? " user: " : " users: ") + Math.round(before) + " -> " + ms(after) + " (" + (pct > 0 ? "+" : "") + pct + "%).");
        lines.add("Waiting for a free connection: " + Math.round(waitBefore) + " -> " + ms(waitAfter) + " per request.");
        if (errorsBefore > 0 || errorsAfter > 0) lines.add("Failed requests: " + percent(errorsBefore) + " -> " + percent(errorsAfter) + ".");
        boolean waited = waitBefore >= CallSites.MIN_WAIT_MS && waitBefore > mean(old, r -> r.sites().serverMs()) * Thresholds.POOL_WAIT_SHARE;
        if (result.equals(NO_CHANGE)) {
            if (Math.abs(after - before) > before * step) {
                lines.add("The runs differ too much to call this a change: before " + both(old) + ", after " + both(with) + ".");
            }
            if (!waited) lines.add("Requests hardly waited for a connection before, so the pool size isn't what limits this page.");
            else if (waitAfter <= waitBefore * (1 - step)) lines.add("Requests wait less for a connection, but they don't get faster: the time is now spent elsewhere, so the pool isn't the real limit.");
            else lines.add("Requests still wait about as long for a connection.");
        }
        CallSites last = with.get(with.size() - 1).sites();
        String repeated = last.repeatedCause();
        if (repeated != null) lines.add("The page still repeats its database calls, and no pool size changes that. " + repeated);
        if (result.equals(HELPED)) {
            lines.add("To keep it, set " + s.variable() + "=" + q.value() + " where your app runs. Every running copy of the app opens up to "
                    + (q.value() + (s.mayOverflow() ? 10 : 0)) + " connections, and PostgreSQL allows 100 in all unless it is set up differently.");
        }
        if (s.mayOverflow()) lines.add("SQLAlchemy may open 10 more connections than the pool size (max_overflow), unless your code says otherwise.");
        lines.add("Measured on this computer: compare the two values with each other, not with production.");
        out.put("result", result);
        out.put("comparedAtUsers", users);
        out.put("beforeP95Ms", Math.round(before * 100) / 100.0);
        out.put("afterP95Ms", Math.round(after * 100) / 100.0);
        out.put("waitBeforeMs", Math.round(waitBefore * 10) / 10.0);
        out.put("waitAfterMs", Math.round(waitAfter * 10) / 10.0);
        out.put("lines", lines);
    }

    private static double mean(List<Run> runs, ToDoubleFunction<Run> f) {
        return runs.stream().mapToDouble(f).average().orElse(0);
    }

    private static double min(List<Run> runs) {
        return runs.stream().mapToDouble(Run::p95Ms).min().orElse(0);
    }

    private static double max(List<Run> runs) {
        return runs.stream().mapToDouble(Run::p95Ms).max().orElse(0);
    }

    private static String both(List<Run> runs) {
        return String.join(" and ", runs.stream().map(r -> ms(r.p95Ms())).toList());
    }

    private static String ms(double v) {
        return Math.round(v) + " ms";
    }

    private static String percent(double share) {
        return String.format(java.util.Locale.ROOT, "%.1f%%", share * 100);
    }
}
