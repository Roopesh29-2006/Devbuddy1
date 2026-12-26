package com.proofix.agent.ui;

import com.proofix.agent.polyglot.TestLogin;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.VerifiedTarget;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** The real traffic of {@link Sustain}: GET requests to one page of an app on this computer. */
final class SustainLoad implements Sustain.Load {

    /** Once a second: the rate, the seconds so far and the numbers so far. */
    interface Watch {
        void second(double rate, long seconds, long answered, long errors, double p95Ms);
    }

    private static final int WARM_USERS = 20;
    private static final Duration WARM = Duration.ofSeconds(3);
    private static final Map<String, String> KINDS = Map.of("timeout", "no answer in time", "4xx", "the page answered with an error of kind 4xx",
            "5xx", "the app answered with an error of kind 5xx", "connection", "no connection to the app");

    private final String baseUrl;
    private final String path;
    private final List<RateLoadGenerator.Page> pages;
    private final Watch watch;
    private final TestLogin login;

    /** {@code login}: the test account all users share; null: nobody is logged in. */
    SustainLoad(String baseUrl, String path, TestLogin login, Watch watch) throws AngioException {
        this.login = login;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.path = path;
        this.watch = watch;
        this.pages = List.of(RateLoadGenerator.Page.of(VerifiedTarget.loopback(this.baseUrl), "GET " + path, "GET", path, null, null));
    }

    @Override
    public Sustain.Warm warm() throws AngioException {
        LoadGenerator.Result r = new LoadGenerator().run(new LoadGenerator.Spec(baseUrl, "GET", path, null, WARM_USERS, WARM, Duration.ZERO, login == null ? null : login.visitor(path)));
        if (login != null) login.check();
        return new Sustain.Warm(r.requestsPerSecond(), r.answered() == 0 ? 1 : (double) r.errors() / r.answered());
    }

    @Override
    public Sustain.Step at(double rate, Duration time) throws AngioException {
        RateLoadGenerator.LevelResult r = RateLoadGenerator.as(login == null ? null : login.visitor(path)).run(pages, new RateLoadGenerator.LevelSpec(rate, time),
                new RateLoadGenerator.Caps((int) Math.ceil(Sustain.MAX_RATE), Duration.ofSeconds(30), 0.5, 3),
                watch == null ? null : (rps, ms, answered, errors, p95) -> watch.second(rps, ms / 1000, answered, errors, p95));
        if (login != null) login.check();
        String worst = r.errors().entrySet().stream().filter(e -> e.getValue() > 0).max(Map.Entry.comparingByValue()).map(e -> KINDS.getOrDefault(e.getKey(), e.getKey())).orElse(null);
        double limited = r.sent() == 0 ? 0 : (double) r.rateLimited() / r.sent(); // the app turned them away: not sustained either
        return new Sustain.Step(rate, r.throughput(), r.p95Nanos() / 1e6, Math.max(r.errorShare(), limited), limited > r.errorShare() ? "the app limits how many requests it takes" : worst,
                r.health().limited() && !r.collapsed(), r.health().systemCpu());
    }

    @Override
    public void rest() {
        try {
            Thread.sleep(3000); // what is still waiting in the app gets done
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
