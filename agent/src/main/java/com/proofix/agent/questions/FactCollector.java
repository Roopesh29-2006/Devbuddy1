package com.proofix.agent.questions;

import com.proofix.agent.budget.Budget;
import com.proofix.agent.polyglot.AppAgain;
import com.proofix.agent.polyglot.InsideLook;
import com.proofix.agent.polyglot.LoginGate;
import com.proofix.agent.polyglot.PageLook;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.RealAddresses;
import com.proofix.agent.polyglot.TestLogin;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.LoginLostException;
import com.proofix.runner.polyglot.PolyglotEndpoint;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Opens the app's reading pages and writes down what was measured. Every page is opened once to warm it up, which counts
 * for nothing, and once more to see whether it works and how long it takes; only then the order is known, and the slowest
 * page is measured first. Pages whose name says they do something are never opened.
 */
public final class FactCollector {

    public static final List<Integer> USERS = List.of(1, 10);
    public static final int SECONDS = 5;
    /** What is left of the 15 minutes is for the AI. */
    public static final Duration MOST = Duration.ofMinutes(11);
    /** Stopping the app, starting it again, logging in and opening its pages once. */
    static final Duration START = Duration.ofSeconds(45);
    /** One page in one start of the app: both levels, and waiting for their traces. */
    public static final Duration ONE_PAGE = Duration.ofSeconds(16);

    public record NotLooked(String page, String why) {}

    /** {@code working}: pages that opened, also those there was no time for. */
    public record Facts(List<FactSheet> sheets, List<NotLooked> notLooked, int working) {}

    public static final class StoppedException extends Exception {
        StoppedException() {
            super("The app was stopped.");
        }
    }

    static final String NOT_RELIABLE = "not reliable: the app refused most requests (\"too many requests\"), so there are no questions about this page";

    private record Open(PolyglotEndpoint page, String address, PageLook look) {}

    private final PolyglotRepoService service;
    private final AppAgain app;
    private final String baseUrl;
    private final Budget budget;
    private final BooleanSupplier stopped;
    private final Consumer<String> progress;
    /** The app as it runs before {@link AppAgain#other}. */
    private AppAgain.Running running;

    public FactCollector(PolyglotRepoService service, AppAgain app, String baseUrl, Budget budget, BooleanSupplier stopped, Consumer<String> progress) {
        this.service = service;
        this.app = app;
        this.baseUrl = baseUrl;
        this.budget = budget;
        this.stopped = stopped;
        this.progress = progress;
    }

    /** The reading pages that may be opened, each once. */
    public static List<PolyglotEndpoint> openable(List<PolyglotEndpoint> all) {
        return reading(all).stream().filter(p -> !RealAddresses.pageActs(p.path())).toList();
    }

    static List<PolyglotEndpoint> reading(List<PolyglotEndpoint> all) {
        Map<String, PolyglotEndpoint> by = new LinkedHashMap<>();
        for (PolyglotEndpoint p : all) if (p.method().equalsIgnoreCase("GET")) by.putIfAbsent(p.path(), p);
        return List.copyOf(by.values());
    }

    /** {@code namesOnly}: only looks which pages work, and measures nothing. */
    public Facts collect(List<PolyglotEndpoint> all, boolean namesOnly) throws AngioException, InterruptedException, StoppedException {
        List<NotLooked> not = new ArrayList<>();
        for (PolyglotEndpoint p : reading(all)) if (RealAddresses.pageActs(p.path())) not.add(new NotLooked(name(p), "never opened: it may change something"));
        budget.start();
        try {
            running = app.first();
            List<Open> open = look(openable(all), all, not);
            open.sort(Comparator.comparingDouble((Open o) -> -o.look().ms()));
            List<FactSheet> sheets = new ArrayList<>();
            if (namesOnly) {
                for (Open o : open) {
                    int n = sheets.size() + 1;
                    sheets.add(new FactSheet("P" + n, name(o.page()), "GET " + SafeNames.page(o.page().path(), n), List.of()));
                }
                return new Facts(List.copyOf(sheets), List.copyOf(not), sheets.size());
            }
            boolean twice = app.starts() > 0;
            List<Open> now = new ArrayList<>();
            for (Open o : open) {
                Duration needed = ONE_PAGE.multipliedBy((now.size() + 1) * (twice ? 2L : 1L)).plus(twice ? START : Duration.ZERO);
                if (budget.fits(needed)) now.add(o);
                else not.add(new NotLooked(name(o.page()), "no time left"));
            }
            int tooLate = open.size() - now.size();
            Map<Open, Pass> first = measure(now, running, twice, not);
            if (!twice) {
                for (Map.Entry<Open, Pass> e : first.entrySet()) sheets.add(sheet(sheets.size() + 1, e.getKey(), e.getValue(), e.getValue()));
            } else if (!first.isEmpty()) {
                progress.accept(running.traced() ? "Starting your app again without tracing, for the times of the pages..." : "Starting your app again with tracing, to look inside the requests...");
                AppAgain.Running other = app.other();
                Map<Open, Pass> second = measure(List.copyOf(first.keySet()), other, true, not);
                for (Open o : first.keySet()) {
                    if (!second.containsKey(o)) continue;
                    Pass timed = running.traced() ? second.get(o) : first.get(o);
                    sheets.add(sheet(sheets.size() + 1, o, timed, running.traced() ? first.get(o) : second.get(o)));
                }
            }
            return new Facts(List.copyOf(sheets), List.copyOf(not), sheets.size() + tooLate);
        } finally {
            budget.finish();
        }
    }

    /** What one page answered in one start of the app; {@code one}, {@code many}: see {@link #sheet}. */
    private record Pass(List<PolyglotRepoService.LevelSummary> levels, InsideLook.Inside one, InsideLook.Inside many) {}

    /** The pages under load, in this order; one that can't be used is said in {@code not} and left out. */
    private Map<Open, Pass> measure(List<Open> pages, AppAgain.Running at, boolean oneOfTwo, List<NotLooked> not) throws AngioException, InterruptedException, StoppedException {
        Map<Open, Pass> out = new LinkedHashMap<>();
        InsideLook inside = oneOfTwo && !at.traced() ? null : at.inside();
        if (at != running && !pages.isEmpty()) {
            try (HttpClient http = PageLook.client()) { // a fresh start: its first answers take long and count for nothing
                for (Open o : pages) {
                    if (stopped.getAsBoolean()) throw new StoppedException();
                    PageLook.at(http, baseUrl, o.address(), at.login());
                }
            }
        }
        Thread.sleep(1000); // the traces of the looks are written, so they don't count for the first page
        int n = 0;
        for (Open o : pages) {
            n++;
            if (stopped.getAsBoolean()) throw new StoppedException();
            if (!budget.fits(ONE_PAGE)) {
                not.add(new NotLooked(name(o.page()), "no time left"));
                continue;
            }
            progress.accept((!oneOfTwo ? "Measuring page " : at.traced() ? "Looking inside page " : "Timing page ") + n + " of " + pages.size() + ": " + name(o.page()));
            String no = at.login() == null ? null : at.login().open(o.address());
            if (TestLogin.LOST.equals(no)) throw new LoginLostException();
            if (no != null) {
                not.add(new NotLooked(name(o.page()), no));
                continue;
            }
            PolyglotRepoService.LevelRun run = inside == null ? new LoadGenerator()::run : inside.open("GET", o.address(), baseUrl, at.login());
            PolyglotRepoService.QuickCheckResult r = service.runQuickCheck(
                    new PolyglotRepoService.QuickCheckRequest(baseUrl, "GET", o.address(), null, USERS, SECONDS, at.login()), p -> { }, run);
            if (stopped.getAsBoolean()) throw new StoppedException();
            if (mostRefused(r.levels())) {
                not.add(new NotLooked(name(o.page()), NOT_RELIABLE));
                continue;
            }
            out.put(o, new Pass(r.levels(), inside == null ? null : inside.inside(USERS.get(0)), inside == null ? null : inside.inside(USERS.get(1))));
        }
        return out;
    }

    private FactSheet sheet(int n, Open o, Pass timed, Pass traced) {
        return sheet(n, o.page(), o.look(), timed.levels(), traced.levels(), traced.one(), traced.many(), running.login() != null);
    }

    /** With 1 user or with 10: what is left says nothing about the page, only about the app's limit. */
    static boolean mostRefused(List<PolyglotRepoService.LevelSummary> levels) {
        return levels.stream().anyMatch(l -> l.rateLimited() * 2 > l.requests());
    }

    static String name(PolyglotEndpoint p) {
        return "GET " + p.path();
    }

    private List<Open> look(List<PolyglotEndpoint> pages, List<PolyglotEndpoint> all, List<NotLooked> not) throws AngioException, InterruptedException, StoppedException {
        TestLogin login = running.login();
        progress.accept("Looking which of " + pages.size() + " pages open...");
        List<Open> open = new ArrayList<>();
        try (HttpClient http = PageLook.client()) { // built first: the first one of a program takes long, and must not count for a page
            RealAddresses real = RealAddresses.find(baseUrl, all, login);
            for (PolyglotEndpoint p : pages) {
                if (stopped.getAsBoolean()) throw new StoppedException();
                if (!budget.fits(ONE_PAGE)) {
                    not.add(new NotLooked(name(p), "no time left"));
                    continue;
                }
                String known = real.of(p.path());
                String address = known != null ? known : PolyglotRepoService.sanitizePathParams(p.path());
                if (RealAddresses.acts(address)) {
                    not.add(new NotLooked(name(p), "never opened: it may change something"));
                    continue;
                }
                PageLook look = PageLook.at(http, baseUrl, address, login); // warms the page up
                if (look.works()) look = PageLook.at(http, baseUrl, address, login);
                if (look.asksForLogin() && login != null && login.lost()) throw new LoginLostException();
                if (look.works()) open.add(new Open(p, address, look));
                else not.add(new NotLooked(name(p), why(look, known == null && RealAddresses.needsOne(p.path()))));
            }
        }
        return open;
    }

    private String why(PageLook look, boolean madeUp) {
        if (look.asksForLogin()) return running.login() == null ? "not looked at, needs login" : LoginGate.NOT_ALLOWED;
        if (look.sentOn()) return "it only sends visitors to another page";
        if (look.status() == 0) return "it gave no answer";
        return look.status() == 404 && madeUp ? "no real address found for it" : "it answered with an error (HTTP " + look.status() + ")";
    }

    static FactSheet sheet(int n, PolyglotEndpoint page, PageLook look, List<PolyglotRepoService.LevelSummary> levels, InsideLook.Inside one, InsideLook.Inside many, boolean login) {
        return sheet(n, page, look, levels, levels, one, many, login);
    }

    /**
     * {@code levels}: where the page's times come from; {@code traced}: the levels of the start with tracing, where everything
     * from inside the requests comes from. The two are never mixed in one number. {@code one}, {@code many}: what the traces of
     * the two levels say; null: nothing.
     */
    static FactSheet sheet(int n, PolyglotEndpoint page, PageLook look, List<PolyglotRepoService.LevelSummary> levels, List<PolyglotRepoService.LevelSummary> traced, InsideLook.Inside one, InsideLook.Inside many, boolean login) {
        List<Fact> f = new ArrayList<>();
        String id = "P" + n;
        for (int users : USERS) {
            PolyglotRepoService.LevelSummary l = levels.stream().filter(x -> x.users() == users).findFirst().orElse(null);
            boolean timed = l != null && l.requests() > l.rateLimited();
            add(f, id, Fact.Kind.TIME, "time" + with(users), timed ? values("ms", round(l.p50Ms()), "slowestMs", round(l.p95Ms()), "requests", l.requests() - l.rateLimited()) : Map.of(), null);
            if (l != null && l.errors() > 0) add(f, id, Fact.Kind.ERRORS, "failed requests" + with(users), values("failed", l.errors(), "requests", l.requests()), null);
        }
        add(f, id, Fact.Kind.SHARES, "where the time goes" + with(USERS.get(0)), shares(one), null);
        InsideLook.Inside any = one != null ? one : many;
        add(f, id, Fact.Kind.DB_CALLS, "database calls per request", any == null || any.dbCalls() == null ? Map.of() : values("count", Math.round(any.dbCalls())), null);
        InsideLook.Repeat most = any == null || any.repeated() == null || any.repeated().isEmpty() ? null : any.repeated().get(0);
        add(f, id, Fact.Kind.REPEATED, "calls of the same query again and again in one request", any == null || any.repeated() == null ? Map.of() : most == null ? values("count", 0)
                : values("count", Math.round(most.calls()), "function", SafeNames.function(most.function())), most == null ? null : most.place());
        add(f, id, Fact.Kind.WAITING, "waiting for a free database connection, per request" + with(USERS.get(1)), many == null || many.waitMs() == null ? Map.of() : values("ms", round(many.waitMs())), null);
        for (InsideLook.Inside i : java.util.Arrays.asList(one, many)) {
            add(f, id, Fact.Kind.CALCULATING, "calculating, per request" + with(USERS.get(i == one ? 0 : 1)),
                    i == null || i.cpuMs() == null ? Map.of() : values("ms", round(i.cpuMs()), "requests", i.timed()), null);
            if (one == many) break; // both null
        }
        add(f, id, Fact.Kind.DB_TIME, "in the database, with the wait for its turn after each call, per request" + with(USERS.get(1)), many == null || many.dbMs() == null ? Map.of() : values("ms", round(many.dbMs())), null);
        // the visitor's time, not the app's: a request that waits until the app begins with it leaves no trace of that wait
        PolyglotRepoService.LevelSummary crowd = traced.stream().filter(x -> x.users() == USERS.get(1) && x.requests() > x.rateLimited()).findFirst().orElse(null);
        add(f, id, Fact.Kind.OTHER_TIME, "waiting for anything else, such as its turn or another service, per request" + with(USERS.get(1)),
                crowd == null || many == null || many.cpuMs() == null || many.dbMs() == null ? Map.of()
                        : values("ms", round(Math.max(0, crowd.avgMs() - many.cpuMs() - many.dbMs() - (many.waitMs() == null ? 0 : many.waitMs())))), null);
        int processes = Math.max(one == null ? 0 : one.processes(), many == null ? 0 : many.processes());
        add(f, id, Fact.Kind.PROCESSES, "processes of the app that answered", processes == 0 ? Map.of() : values("processes", processes), null);
        add(f, id, Fact.Kind.SIZE, "answer size", values("bytes", look.bytes()), null);
        add(f, id, Fact.Kind.NAMES, "names of values in the address", values("names", SafeNames.values(page.path())), null);
        add(f, id, Fact.Kind.LOGIN, "opened with a login", values("value", login), null);
        return new FactSheet(id, name(page), "GET " + SafeNames.page(page.path(), n), f);
    }

    /**
     * The measured shares of the request's time, for every page alike; no judgement. Every moment is in one share only, and
     * together they are 100%: "other" is what is left. DevBuddy's own time is in none of them.
     */
    private static Map<String, Object> shares(InsideLook.Inside i) {
        if (i == null || i.serverMs() <= 0 || i.cpuMs() == null && i.dbMs() == null && i.waitMs() == null) return Map.of();
        Long database = percent(i.dbMs(), i.serverMs(), 100);
        Long waiting = percent(i.waitMs(), i.serverMs(), 100 - or0(database));
        // processor time and passed time come from two clocks, so it can be a little more than what is left
        Long calculating = percent(i.cpuMs(), i.serverMs(), 100 - or0(database) - or0(waiting));
        Long other = calculating == null || database == null ? null : (Long) (100 - calculating - database - or0(waiting));
        return values("calculating" + Fact.PERCENT, said(calculating), "database" + Fact.PERCENT, said(database), "waiting" + Fact.PERCENT, said(waiting), "other" + Fact.PERCENT, said(other), "requests", i.cpuMs() == null ? i.traced() : i.timed());
    }

    private static Long percent(Double ms, double all, long most) {
        return ms == null ? null : (Long) Math.min(most, Math.max(0, Math.round(ms / all * 100)));
    }

    private static long or0(Long share) {
        return share == null ? 0 : share;
    }

    private static Object said(Long share) {
        return share == null ? Fact.NOT_MEASURED : (Object) share;
    }

    private static String with(int users) {
        return " with " + users + (users == 1 ? " user" : " users");
    }

    private static void add(List<Fact> facts, String page, Fact.Kind kind, String what, Map<String, Object> values, String here) {
        boolean traced = switch (kind) {
            case SHARES, DB_CALLS, REPEATED, WAITING, CALCULATING, DB_TIME, OTHER_TIME, PROCESSES -> true;
            case TIME, ERRORS, SIZE, NAMES, LOGIN -> false;
        };
        facts.add(new Fact(page + ".F" + (facts.size() + 1), kind, what, values, here, traced));
    }

    private static Map<String, Object> values(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    /** 141 and 3.4: whole milliseconds from 10 on. */
    static Number round(double ms) {
        if (ms >= 10 || ms < 0.05) return Math.round(ms);
        return Math.round(ms * 10) / 10.0;
    }
}
