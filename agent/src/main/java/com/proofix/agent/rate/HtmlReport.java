package com.proofix.agent.rate;

import com.proofix.agent.setup.PagePlan;
import com.proofix.runner.angio.Capacity;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The rate test report as one self-contained HTML page (inline CSS and SVG, no script, font or file from outside),
 * so it opens offline and prints. Plain-English summary first, then the coverage map, the levels (table and charts),
 * the target, the pages, fix versus bigger server, and the safety facts. Every number is tagged MEASURED or PREDICTED.
 * The page holds no host (except a verified remote host's name), path or credential; the caller redacts secrets.
 */
public final class HtmlReport {
    private HtmlReport() {}

    /** What the report says about safety, besides the config. */
    public record Safety(String mode, String verifiedHost, List<String> flagsAdded, String auth, List<String> writePages) {}

    static final String BLUE = "#257de0";
    static final String ORANGE = "#f47230";
    static final String GRID = "#e6e6e6";
    static final String REF = "#8a8a8a";

    public static String render(RateTest.Result r, CoverageMap.Result cov, Safety safety, ZoneId zone) {
        var cfg = r.inputs().config();
        var load = cfg.load();
        var o = r.outcome();
        StringBuilder h = new StringBuilder(32_000);
        h.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>DevBuddy load test report</title><style>")
                .append(CSS).append("</style></head><body><main>");
        h.append("<h1>DevBuddy load test report</h1><p class=\"sub\">")
                .append(esc(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z").format(r.startedAt().atZone(zone))))
                .append(" &middot; ").append(esc(load.explain())).append(' ').append(ASSUMPTION)
                .append(" (change load.targetUsers and load.secondsBetweenClicks in devbuddy.yml)</p>");

        // 1. summary
        h.append("<section class=\"summary\"><h2>Summary</h2>");
        int nTested = r.inputs().plan().pages().size();
        int nSkipped = r.inputs().plan().skipped().size();
        h.append("<p class=\"basis\">Based on ").append(nTested).append(nTested == 1 ? " page" : " pages").append(" tested (")
                .append(nSkipped).append(" skipped, see below).</p>");
        h.append("<p class=\"verdict ").append(r.verdict().answer().name().toLowerCase(Locale.ROOT)).append("\"><b>Can the app handle the target?</b> ")
                .append(esc(r.verdict().text())).append(' ').append(tag(r.verdict().label())).append("</p>");
        h.append("<p><b>Where does it break?</b> ");
        if (o.inconclusive()) {
            h.append("Not measured: at ").append(Fmt.rate(o.recheck().rate())).append(" requests per second ")
                    .append(esc(o.recheck().why())).append('.');
        } else if (o.knee() != null) {
            h.append("At about ").append(Fmt.rate(o.knee().rate())).append(" requests per second ").append(tag(Capacity.Label.MEASURED))
                    .append(": ").append(esc(o.knee().reason())).append('.');
            if (o.recheck() != null && o.recheck().confirmed()) h.append(' ').append(esc(cap(o.recheck().why()))).append('.');
        } else {
            h.append("No breaking point was found in the measured levels ").append(tag(Capacity.Label.MEASURED)).append('.');
            String slower = RateStepUp.gotSlower(o.levels());
            if (slower != null) h.append(' ').append(esc(slower));
        }
        if (o.headroom() != null) {
            h.append(" Headroom past the target: ").append(esc(o.headroom().text())).append('.');
            if (o.headroom().kind() != RateStepUp.HeadroomKind.NOT_RUN) h.append(' ').append(tag(Capacity.Label.MEASURED));
        }
        if (r.atTarget().label() == Capacity.Label.PREDICTED && r.atTarget().capacity() != null) {
            h.append(" Predicted capacity: ").append(esc(Fmt.range(r.atTarget().capacity()))).append(" requests per second ")
                    .append(tag(Capacity.Label.PREDICTED)).append(" (").append(conf(r.atTarget())).append(").");
        }
        h.append("</p><p><b>Why?</b> ");
        if (r.verdict().answer() == RateTest.Answer.YES && r.atTarget().measuredLevel() != null) {
            RateLoadGenerator.LevelResult t = o.levels().get(r.atTarget().measuredLevel());
            h.append("The app handled the target with room to spare: at ").append(Fmt.rate(t.offeredRate()))
                    .append(" requests per second the slowest 5% took ").append(Fmt.ms(t.p95Nanos() / 1e6)).append(" against a goal of ")
                    .append(Fmt.ms(load.targetP95Ms())).append(", with ").append(Fmt.pct(t.errorShare())).append(" errors. ")
                    .append(esc(cov.bottleneck().advice())).append("</p>");
            List<String> unchecked = new ArrayList<>();
            for (CoverageMap.Area a : cov.areas()) if (a.status() == CoverageMap.Status.NOT_CHECKED) unchecked.add(a.name());
            if (!unchecked.isEmpty()) {
                h.append("<p class=\"sub\">Not checked: ").append(esc(String.join(", ", unchecked))).append(" (see the coverage map).</p>");
            }
        } else {
            List<String> problems = new ArrayList<>();
            for (CoverageMap.Area a : cov.areas()) {
                if (a.status() == CoverageMap.Status.PROBLEM || a.status() == CoverageMap.Status.NEAR_LIMIT) problems.add(a.name() + ": " + a.evidence());
            }
            h.append(problems.isEmpty() ? "No checked area shows a problem. " : esc(String.join(" ", problems)) + " ");
            h.append(esc(cov.bottleneck().advice())).append("</p>");
        }
        if (o.inconclusive()) {
            h.append("<p class=\"note\"><b>Inconclusive, what to do:</b> ").append(esc(RateTest.WHAT_TO_DO)).append("</p>");
        }
        boolean limited = o.levels().stream().anyMatch(l -> l.health().limited());
        if (limited) {
            h.append("<p class=\"note\"><b>Limited by the test machine:</b> at some levels this computer could not send requests on time, so "
                    + "those levels' latencies are less exact and they were left out of the prediction; such a level is never counted as the "
                    + "app's breaking point. "
                    + "Remote mode (the app on a staging server, DevBuddy on another machine) gives higher, more reliable numbers.</p>");
        }
        h.append("</section>");

        // 2. coverage
        h.append("<section><h2>Coverage map</h2><p class=\"sub\">Judged ").append(esc(cov.levelText()))
                .append(". Areas without data are marked not checked, never fine.</p><table class=\"cov\"><tr><th>Area</th><th>Result</th><th>Evidence</th></tr>");
        for (CoverageMap.Area a : cov.areas()) {
            String icon = switch (a.status()) {
                case FINE -> "<span class=\"ok\">&#x2705; fine</span>";
                case PROBLEM -> "<span class=\"warn\">&#x26A0;&#xFE0F; problem</span>";
                case NEAR_LIMIT -> "<span class=\"warn\">&#x26A0;&#xFE0F; near the limit</span>";
                case NOT_CHECKED -> "<span class=\"nc\">&#x2796; not checked</span>";
            };
            h.append("<tr><td>").append(esc(a.name())).append("</td><td>").append(icon).append("</td><td>").append(esc(a.evidence())).append("</td></tr>");
        }
        h.append("</table></section>");

        // 3. levels
        h.append("<section><h2>Levels ").append(tag(Capacity.Label.MEASURED)).append("</h2>");
        h.append("<div class=\"charts\">").append(throughputChart(r)).append(latencyChart(r, load.targetP95Ms())).append("</div>");
        h.append("<table><tr><th>#</th><th>Target /s</th><th>Sent /s</th><th>Answered /s</th><th>p50</th><th>p95</th><th>p99</th>"
                + "<th>Errors</th><th>Timeouts</th><th>4xx</th><th>5xx</th><th>Connection</th><th>Note</th></tr>");
        for (int i = 0; i < o.levels().size(); i++) {
            RateLoadGenerator.LevelResult l = o.levels().get(i);
            boolean knee = o.knee() != null && o.knee().index() == i;
            List<String> notes = new ArrayList<>();
            if (knee) notes.add("breaking point");
            if (o.isHeadroom(i)) notes.add("headroom (past the target)");
            if (l.health().limited()) notes.add("limited by the test machine: " + l.health().why());
            if (l.stopReason() != null) notes.add("stopped: " + l.stopReason());
            if (l.rateLimited() > 0) notes.add(l.rateLimited() + " rate-limited (429)");
            h.append("<tr").append(knee ? " class=\"knee\"" : l.health().limited() ? " class=\"lim\"" : "").append("><td>").append(i + 1)
                    .append("</td><td>").append(Fmt.rate(l.offeredRate())).append("</td><td>").append(Fmt.rate(l.sentRate()))
                    .append("</td><td>").append(Fmt.rate(l.throughput())).append("</td><td>").append(Fmt.ms(l.p50Nanos() / 1e6))
                    .append("</td><td>").append(Fmt.ms(l.p95Nanos() / 1e6)).append("</td><td>").append(Fmt.ms(l.p99Nanos() / 1e6))
                    .append("</td><td>").append(Fmt.pct(l.errorShare())).append("</td><td>").append(l.errors().get("timeout"))
                    .append("</td><td>").append(l.errors().get("4xx")).append("</td><td>").append(l.errors().get("5xx"))
                    .append("</td><td>").append(l.errors().get("connection")).append("</td><td>").append(esc(String.join("; ", notes)))
                    .append("</td></tr>");
            if (o.recheck() != null && o.recheck().index() == i && o.recheck().again() != null) {
                RateLoadGenerator.LevelResult a = o.recheck().again();
                String note = o.recheck().confirmed() ? "re-run: agreed" : o.recheck().machine() ? "re-run: test machine overloaded" : "re-run: disagreed";
                if (a.health().limited()) note += "; limited by the test machine: " + a.health().why();
                h.append("<tr class=\"lim\"><td>").append(i + 1).append(" again</td><td>").append(Fmt.rate(a.offeredRate()))
                        .append("</td><td>").append(Fmt.rate(a.sentRate())).append("</td><td>").append(Fmt.rate(a.throughput()))
                        .append("</td><td>").append(Fmt.ms(a.p50Nanos() / 1e6)).append("</td><td>").append(Fmt.ms(a.p95Nanos() / 1e6))
                        .append("</td><td>").append(Fmt.ms(a.p99Nanos() / 1e6)).append("</td><td>").append(Fmt.pct(a.errorShare()))
                        .append("</td><td>").append(a.errors().get("timeout")).append("</td><td>").append(a.errors().get("4xx"))
                        .append("</td><td>").append(a.errors().get("5xx")).append("</td><td>").append(a.errors().get("connection"))
                        .append("</td><td>").append(esc(note)).append("</td></tr>");
            }
        }
        h.append("</table><p class=\"sub\">Latency counts from when each request was due to be sent, so a slow app is never under-reported. "
                + "Stopped because: ").append(esc(o.stoppedBecause() == null ? "all planned levels ran" : o.stoppedBecause())).append('.');
        if (!o.notRun().isEmpty()) h.append(" Not run: ").append(esc(o.notRun().toString())).append(" requests per second.");
        h.append("</p></section>");

        // 4. target
        Capacity.Prediction p = r.atTarget();
        h.append("<section><h2>At the target: ").append(Fmt.rate(load.targetRate())).append(" requests per second ").append(tag(p.label())).append("</h2>");
        if (p.label() == Capacity.Label.MEASURED) {
            h.append("<p>The target rate was measured; nothing is predicted.</p>");
        } else if (p.fit() == null) {
            h.append("<p>No prediction: ").append(esc(String.join("; ", p.why()))).append(".</p>");
        } else {
            h.append("<table class=\"kv\">");
            kv(h, "Confidence", conf(p) + (p.why().isEmpty() ? "" : " &mdash; " + esc(String.join("; ", p.why()))));
            kv(h, "Highest rate measured " + tag(Capacity.Label.MEASURED), Fmt.rate(p.highestMeasuredRate()) + " requests per second");
            kv(h, "Predicted capacity " + tag(Capacity.Label.PREDICTED), p.capacity() == null ? "no limit seen in the measured levels"
                    : Fmt.rate(p.capacity().value()) + " requests per second (range " + esc(Fmt.range(p.capacity())) + ")");
            kv(h, "Predicted slowest 5% at the target " + tag(Capacity.Label.PREDICTED), p.p95AtTargetMs() == null
                    ? "unbounded: the target is above capacity, so requests queue up until they time out"
                    : Fmt.ms(p.p95AtTargetMs().value()) + " (range " + esc(Fmt.msRange(p.p95AtTargetMs())) + "; goal " + Fmt.ms(load.targetP95Ms()) + ")");
            kv(h, "Predicted errors at the target " + tag(Capacity.Label.PREDICTED), p.errorShareAtTarget() == null
                    ? "high (timeouts as the queue grows)" : "about " + Fmt.pct(p.errorShareAtTarget()) + " (as at the highest usable level)");
            kv(h, "Method", "Universal Scalability Law fitted to " + p.pointsUsed() + " measured levels, on concurrency from Little's law "
                    + "(throughput x mean latency); the range comes from refitting without each level in turn.");
            h.append("</table>");
        }
        h.append("</section>");

        // 5. pages
        h.append("<section><h2>Pages</h2><p>Tested in turn (each click goes to the next page): ");
        List<String> tested = new ArrayList<>();
        for (PagePlan.Planned pp : r.inputs().plan().pages()) tested.add(pp.page() + ids(pp));
        h.append(esc(String.join(", ", tested))).append("</p>");
        if (cov.levelIndex() >= 0 && cov.levelIndex() < o.levels().size()) {
            h.append("<table><tr><th>Page</th><th>Requests</th><th>Errors</th><th>p95 ").append(esc(cov.levelText())).append("</th></tr>");
            for (RateLoadGenerator.PageResult pr : o.levels().get(cov.levelIndex()).pages()) {
                h.append("<tr><td>").append(esc(pr.page())).append("</td><td>").append(pr.sent()).append("</td><td>").append(pr.errors())
                        .append("</td><td>").append(Fmt.ms(pr.latency().p95Nanos() / 1e6)).append("</td></tr>");
            }
            h.append("</table>");
        }
        if (!r.inputs().plan().skipped().isEmpty()) {
            h.append("<p><b>Not tested:</b></p><ul>");
            for (PagePlan.Skipped s : r.inputs().plan().skipped()) h.append("<li>").append(esc(s.page())).append(": ").append(esc(s.reason())).append("</li>");
            h.append("</ul>");
        }
        h.append("</section>");

        // 6. fix vs bigger server
        h.append("<section><h2>Fix the setting or buy a bigger server?</h2><p>").append(esc(cov.bottleneck().advice())).append("</p></section>");

        // 7. safety
        var caps = r.caps();
        h.append("<section><h2>Safety facts</h2><table class=\"kv\">");
        kv(h, "Target mode", esc(safety.mode()));
        if (safety.verifiedHost() != null) kv(h, "Verified host", esc(safety.verifiedHost()) + " (token file + --i-own-this-host)");
        kv(h, "Caps", "at most " + caps.maxRate() + " requests per second; at most " + caps.maxLevel().toSeconds() + " s per level; at most "
                + r.plan().maxTotal().toMinutes() + " minutes in all; stop when more than " + Math.round(caps.stopErrorRate() * 100)
                + "% of requests fail for " + caps.stopErrorSeconds() + " s");
        kv(h, "Test duration", o.took().toSeconds() + " s (" + o.levels().size() + " levels of " + r.plan().perLevel().toSeconds()
                + " s, plus a " + r.plan().warmup().toSeconds() + " s warm-up not counted)");
        kv(h, "Added to the app's start", safety.flagsAdded().isEmpty() ? "nothing" : esc(String.join("; ", safety.flagsAdded())));
        kv(h, "Speed", esc(com.proofix.agent.app.FullSpeed.line()));
        kv(h, "Login", esc(safety.auth()) + " (values from environment variables; never written here)");
        kv(h, "Pages that change data", safety.writePages().isEmpty() ? "none (GET only)" : esc(String.join(", ", safety.writePages()))
                + " &mdash; run only against a test database");
        kv(h, "Database", "DevBuddy never creates, migrates or writes to the app's database itself");
        h.append("</table></section>");
        h.append("<footer>MEASURED: read from this test. PREDICTED: computed from the measured levels, with the confidence shown.</footer>");
        h.append("</main></body></html>\n");
        return h.toString();
    }

    private static void kv(StringBuilder h, String k, String v) {
        h.append("<tr><th>").append(k).append("</th><td>").append(v).append("</td></tr>");
    }

    static String conf(Capacity.Prediction p) {
        return p.confidence().name().toLowerCase(Locale.ROOT) + " confidence";
    }

    /** Where a page's ids came from, as a count (ids themselves are never shown). */
    static String ids(PagePlan.Planned p) {
        if (PagePlan.FROM_APP.equals(p.ids())) {
            return " (" + p.paths().size() + (p.paths().size() == 1 ? " real id" : " real ids") + " read from the app, in turn)";
        }
        return PagePlan.FROM_SAMPLES.equals(p.ids()) ? " (sample value from devbuddy.yml)" : "";
    }

    static String cap(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static final String ASSUMPTION = "<span class=\"tag assumption\">ASSUMPTION</span>";

    static String tag(Capacity.Label l) {
        return "<span class=\"tag " + l.name().toLowerCase(Locale.ROOT) + "\">" + l.name() + "</span>";
    }

    // --- charts: one measured series (blue), the prediction (orange, hollow, dashed range), gray references ----------

    static final int W = 440, H = 290, L = 60, R = 16, T = 22, B = 62;

    /** x: log2 of the rate, so doubling levels sit evenly. */
    static double xPos(double rate, double lo, double hi) {
        double a = Math.log(Math.max(lo, rate)), b = Math.log(lo), c = Math.log(hi);
        return L + (c == b ? 0 : (a - b) / (c - b)) * (W - L - R);
    }

    static double yPos(double v, double max) {
        return T + (1 - Math.min(1, v / max)) * (H - T - B);
    }

    static String throughputChart(RateTest.Result r) {
        var o = r.outcome();
        double target = r.inputs().config().load().targetRate();
        double lo = Double.MAX_VALUE, hi = target, max = target;
        for (var l : o.levels()) {
            lo = Math.min(lo, l.offeredRate());
            hi = Math.max(hi, l.offeredRate());
            max = Math.max(max, Math.max(l.throughput(), l.sentRate()));
        }
        if (o.levels().isEmpty()) return "";
        Capacity.Prediction p = r.atTarget();
        if (p.capacity() != null && Double.isFinite(p.capacity().high())) max = Math.max(max, p.capacity().high());
        max = nice(max);
        StringBuilder s = frame("Answered per second vs requests sent per second", "requests per second (log scale)", max, lo, hi, "/s");
        // ideal: answered = sent, through the same x positions as the levels (on a log x-axis y = x is a curve, not a straight line)
        s.append("<path class=\"ideal\" d=\"").append(idealPath(o.levels(), target, lo, hi, max)).append("\" fill=\"none\" stroke=\"")
                .append(REF).append("\" stroke-width=\"1.5\" stroke-dasharray=\"4 3\"/>")
                .append(label(xPos(hi, lo, hi) - 14, yPos(hi, max) + 4, "ideal", REF, "end"));
        s.append(series(o.levels(), lo, hi, max, l -> l.throughput(), "answered", "/s"));
        if (p.label() == Capacity.Label.PREDICTED && p.capacity() != null) {
            double y = yPos(p.capacity().value(), max);
            s.append(line(L, y, W - R, y, ORANGE, true)).append(label(L + 4, y - 5, "predicted capacity " + Fmt.rate(p.capacity().value()) + "/s", ORANGE, "start"));
        }
        return s.append(legend(p.label() == Capacity.Label.PREDICTED && p.capacity() != null)).append("</svg>").toString();
    }

    /** The ideal (answered = the rate sent at) as a path through every level's x position and the target's. */
    static String idealPath(List<RateLoadGenerator.LevelResult> levels, double target, double lo, double hi, double max) {
        java.util.TreeSet<Double> rates = new java.util.TreeSet<>();
        for (var l : levels) rates.add(l.offeredRate());
        rates.add(target);
        StringBuilder d = new StringBuilder();
        for (double x : rates) d.append(d.length() == 0 ? "M" : " L").append(f(xPos(x, lo, hi))).append(',').append(f(yPos(x, max)));
        return d.toString();
    }

    static String latencyChart(RateTest.Result r, int goalMs) {
        var o = r.outcome();
        double target = r.inputs().config().load().targetRate();
        double lo = Double.MAX_VALUE, hi = target, max = goalMs * 1.2;
        for (var l : o.levels()) {
            lo = Math.min(lo, l.offeredRate());
            hi = Math.max(hi, l.offeredRate());
            max = Math.max(max, l.p95Nanos() / 1e6);
        }
        if (o.levels().isEmpty()) return "";
        Capacity.Prediction p = r.atTarget();
        boolean pred = p.label() == Capacity.Label.PREDICTED && p.p95AtTargetMs() != null;
        if (pred && Double.isFinite(p.p95AtTargetMs().high())) max = Math.max(max, p.p95AtTargetMs().high());
        max = nice(max);
        StringBuilder s = frame("Slowest 5% (p95) vs requests sent per second", "requests per second (log scale)", max, lo, hi, " ms");
        double gy = yPos(goalMs, max);
        s.append(line(L, gy, W - R, gy, REF, true)).append(label(W - R - 4, gy - 5, "goal " + Fmt.ms(goalMs), REF, "end"));
        s.append(series(o.levels(), lo, hi, max, l -> l.p95Nanos() / 1e6, "p95", " ms"));
        if (pred) {
            double x = xPos(target, lo, hi);
            double yv = yPos(p.p95AtTargetMs().value(), max);
            double y1 = yPos(Double.isFinite(p.p95AtTargetMs().high()) ? p.p95AtTargetMs().high() : max, max);
            double y0 = yPos(p.p95AtTargetMs().low(), max);
            s.append(line(x, y0, x, y1, ORANGE, true))
                    .append("<circle cx=\"").append(f(x)).append("\" cy=\"").append(f(yv)).append("\" r=\"5\" fill=\"#fff\" stroke=\"")
                    .append(ORANGE).append("\" stroke-width=\"2\"><title>PREDICTED at ").append(Fmt.rate(target)).append("/s: p95 ")
                    .append(esc(Fmt.ms(p.p95AtTargetMs().value()))).append(" (range ").append(esc(Fmt.msRange(p.p95AtTargetMs())))
                    .append(")</title></circle>").append(label(x - 8, yv + 4, "predicted", ORANGE, "end"));
        }
        return s.append(legend(pred)).append("</svg>").toString();
    }

    interface Y {
        double of(RateLoadGenerator.LevelResult l);
    }

    static String series(List<RateLoadGenerator.LevelResult> levels, double lo, double hi, double max, Y y, String what, String unit) {
        StringBuilder s = new StringBuilder();
        StringBuilder path = new StringBuilder();
        for (var l : levels) {
            if (l.health().limited()) continue;
            path.append(path.length() == 0 ? "M" : " L").append(f(xPos(l.offeredRate(), lo, hi))).append(',').append(f(yPos(y.of(l), max)));
        }
        s.append("<path d=\"").append(path).append("\" fill=\"none\" stroke=\"").append(BLUE).append("\" stroke-width=\"2\"/>");
        for (var l : levels) {
            double x = xPos(l.offeredRate(), lo, hi), yy = yPos(y.of(l), max);
            String tip = "MEASURED at " + Fmt.rate(l.offeredRate()) + "/s: " + what + " " + (unit.equals(" ms") ? Fmt.ms(y.of(l)) : Fmt.rate(y.of(l)) + unit)
                    + (l.health().limited() ? " (limited by the test machine)" : "");
            s.append("<circle cx=\"").append(f(x)).append("\" cy=\"").append(f(yy)).append("\" r=\"4\" fill=\"")
                    .append(l.health().limited() ? "#fff" : BLUE).append("\" stroke=\"").append(l.health().limited() ? REF : "#fff")
                    .append("\" stroke-width=\"2\"><title>").append(esc(tip)).append("</title></circle>");
            s.append("<circle cx=\"").append(f(x)).append("\" cy=\"").append(f(yy)).append("\" r=\"10\" fill=\"transparent\"><title>")
                    .append(esc(tip)).append("</title></circle>");
        }
        return s.toString();
    }

    static StringBuilder frame(String title, String xTitle, double max, double lo, double hi, String unit) {
        StringBuilder s = new StringBuilder();
        s.append("<svg class=\"chart\" viewBox=\"0 0 ").append(W).append(' ').append(H).append("\" role=\"img\" aria-label=\"").append(esc(title)).append("\">");
        s.append("<text x=\"").append(L).append("\" y=\"13\" class=\"ct\">").append(esc(title)).append("</text>");
        for (int i = 0; i <= 4; i++) {
            double v = max * i / 4, y = yPos(v, max);
            s.append(line(L, y, W - R, y, GRID, false)).append(label(L - 6, y + 4, tick(v) + (unit.equals(" ms") ? " ms" : ""), "#666", "end"));
        }
        for (double r = lo; r <= hi * 1.0001; r *= 2) {
            s.append(label(xPos(r, lo, hi), H - B + 16, tick(r), "#666", "middle"));
        }
        s.append(label((L + W - R) / 2.0, H - B + 34, xTitle, "#666", "middle"));
        return s;
    }

    static String legend(boolean predicted) {
        StringBuilder s = new StringBuilder();
        int y = H - 8;
        s.append("<circle cx=\"").append(L).append("\" cy=\"").append(y - 4).append("\" r=\"4\" fill=\"").append(BLUE).append("\"/>")
                .append(label(L + 8, y, "measured", "#191919", "start"));
        if (predicted) {
            s.append("<circle cx=\"").append(L + 84).append("\" cy=\"").append(y - 4).append("\" r=\"4\" fill=\"#fff\" stroke=\"").append(ORANGE)
                    .append("\" stroke-width=\"2\"/>").append(label(L + 92, y, "predicted", "#191919", "start"));
        }
        return s.toString();
    }

    static String line(double x1, double y1, double x2, double y2, String color, boolean dashed) {
        return "<line x1=\"" + f(x1) + "\" y1=\"" + f(y1) + "\" x2=\"" + f(x2) + "\" y2=\"" + f(y2) + "\" stroke=\"" + color
                + "\" stroke-width=\"" + (dashed ? "1.5" : "1") + "\"" + (dashed ? " stroke-dasharray=\"5 4\"" : "") + "/>";
    }

    static String label(double x, double y, String text, String color, String anchor) {
        return "<text x=\"" + f(x) + "\" y=\"" + f(y) + "\" fill=\"" + color + "\" text-anchor=\"" + anchor + "\">" + esc(text) + "</text>";
    }

    /** An axis tick: whole numbers with thousands separators; one decimal only below 10. */
    static String tick(double v) {
        return v >= 10 || v == Math.rint(v) ? String.format(Locale.ROOT, "%,.0f", v) : String.format(Locale.ROOT, "%.1f", v);
    }

    static double nice(double v) {
        if (v <= 0) return 1;
        double p = Math.pow(10, Math.floor(Math.log10(v)));
        for (double m : new double[]{1, 2, 2.5, 5, 10}) if (m * p >= v) return m * p;
        return 10 * p;
    }

    static String f(double d) {
        return String.format(Locale.ROOT, "%.1f", d);
    }

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    static final String CSS = """
            body{margin:0;background:#f6f6f6;color:#191919;font:14px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,Arial,sans-serif}
            main{max-width:980px;margin:0 auto;padding:24px}
            h1{font-size:24px;margin:0 0 4px}h2{font-size:18px;margin:0 0 8px}
            section{background:#fff;border:1px solid #e6e6e6;border-radius:8px;padding:16px 20px;margin:16px 0}
            .sub{color:#666;font-size:13px;margin:4px 0}
            table{border-collapse:collapse;width:100%;font-size:13px;margin:8px 0}
            th,td{text-align:left;padding:6px 8px;border-bottom:1px solid #eee;vertical-align:top}
            th{color:#666;font-weight:600}
            table.kv th{width:32%}
            tr.knee td{background:#fff4e5}tr.lim td{color:#666;font-style:italic}
            .tag{display:inline-block;font-size:11px;font-weight:700;letter-spacing:.03em;padding:1px 6px;border-radius:4px;vertical-align:1px}
            .tag.measured{background:#e3effc;color:#1757ac}.tag.predicted{background:#fde7dc;color:#a8400c}.tag.assumption{background:#ececec;color:#444}
            .verdict{font-size:16px}
            .ok{color:#0a6b1a;white-space:nowrap}.warn{color:#a8400c;white-space:nowrap}.nc{color:#666;white-space:nowrap}
            .note{background:#fff8e6;border-left:3px solid #f2a600;padding:8px 12px}
            .charts{display:flex;flex-wrap:wrap;gap:16px}
            svg.chart{width:440px;max-width:100%;height:auto;font-size:11px}
            svg .ct{font-size:13px;font-weight:600;fill:#191919}
            footer{color:#666;font-size:12px;text-align:center;margin:16px 0}
            @media print{body{background:#fff}section{break-inside:avoid;border-color:#ccc}}
            """;

    /** For tests and the JSON next to the report. */
    static Map<String, Object> meta(RateTest.Result r) {
        return RateJson.of(r);
    }
}
