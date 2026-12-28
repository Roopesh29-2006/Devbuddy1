package com.proofix.agent.polyglot;

import com.proofix.agent.findings.Finding;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Whether Quick Checks of the running Python, Node or Go app can look inside its requests. When they can't, the
 * check still times the page and says why there is no more.
 */
public final class InsideLook {

    /** What one check saw; {@code text} is never empty for an app this class knows. */
    public record Seen(String text, List<Finding> findings) {
        /** False when the findings only say what DevBuddy can't see. */
        public boolean problem() {
            return findings.stream().anyMatch(f -> f.role().equals(Finding.POSSIBLE_CAUSE) || f.role().equals(Finding.SYMPTOM));
        }
    }

    /** The same, said to come from a start of its own with tracing, whose times are longer than the page's. */
    public static Seen measuredWithTracing(Seen s) {
        return new Seen(s.text().replaceFirst("^Inside the requests ", "Inside the requests, measured with tracing "), s.findings().stream()
                .map(f -> new Finding(f.kind(), f.role(), f.text() + " (Measured with tracing.)", f.evidence(), f.numbers())).toList());
    }

    public static final Seen NOTHING = new Seen("", List.of());

    private final AngioPaths paths;
    private final RepoAnalysis analysis;
    private final String off;
    private final Path checkBegins;
    private Path map;
    private TracedCheck check;
    private String why;

    private InsideLook(AngioPaths paths, RepoAnalysis analysis, String off, Path checkBegins) {
        this.paths = paths;
        this.analysis = analysis;
        this.off = off;
        this.checkBegins = checkBegins;
    }

    /** {@code checkBegins}: the file that tells the app a check begins (see {@link Tracers.Setup#round}). */
    public static InsideLook on(AngioPaths paths, RepoAnalysis analysis, Path checkBegins) {
        return new InsideLook(paths, analysis, null, checkBegins);
    }

    public static InsideLook off(String why) {
        return new InsideLook(null, null, why, null);
    }

    /** Why no check can look inside this app, known before the first one; null: checks can. */
    public String off() {
        return off;
    }

    /** How the next check sends its load. */
    public synchronized PolyglotRepoService.LevelRun open(String method, String path) {
        return open(method, path, null);
    }

    /** {@code baseUrl}: where the app runs, to ask it which of several pages an address belongs to; null: don't ask. */
    public synchronized PolyglotRepoService.LevelRun open(String method, String path, String baseUrl) {
        return open(method, path, baseUrl, null);
    }

    /** {@code login}: the test account that opens the page; null: nobody. */
    public synchronized PolyglotRepoService.LevelRun open(String method, String path, String baseUrl, TestLogin login) {
        check = null;
        why = off;
        if (off == null) {
            List<PolyglotEndpoint> fit = TracedCheck.fitting(analysis.endpoints(), method, path);
            PolyglotEndpoint page = fit.size() == 1 ? fit.get(0) : fit.isEmpty() || baseUrl == null || checkBegins == null || !method.equals("GET") ? null
                    : TracedCheck.answering(paths, fit, baseUrl, path, checkBegins, login);
            if (page == null || page.path().contains(" ")) {
                why = "this address doesn't match exactly one page of the page list";
            } else {
                try {
                    if (map == null) map = TracedCheck.map(paths, analysis);
                    check = TracedCheck.open(paths, map, page, checkBegins,
                            TracedCheck.unseen(analysis.primaryLanguage(), analysis.database().driver()));
                } catch (IOException | AngioException | RuntimeException e) {
                    why = "the app's code map couldn't be made";
                }
            }
        }
        return check == null ? new LoadGenerator()::run : check;
    }

    /** Database calls per traced request of the last check; null when none was traced. */
    public synchronized Double dbCalls() {
        return check == null ? null : check.dbCalls();
    }

    /** Calls of the same query in one request, at one place of the app's own code; {@code function}: null when not found. */
    public record Repeat(String function, String place, double calls) {}

    /**
     * What the traced requests of one level say, on average per request. Null fields were not measured. {@code timed}: the
     * requests {@code cpuMs} comes from; {@code serverMs}: without DevBuddy's own part; {@code processes}: that answered, 0
     * when unknown. No moment is in two of the times.
     */
    public record Inside(long traced, Double dbCalls, List<Repeat> repeated, Double waitMs, Double cpuMs, long timed, Double dbMs, double serverMs, int processes) {}

    /** Null when no request of the last check with this many users was traced. */
    public synchronized Inside inside(int users) {
        CallSites s = sites(users);
        if (s == null || s.traced() == 0) return null;
        boolean seen = check.dbCalls() != null;
        CallSites.Work w = s.work();
        return new Inside(s.traced(), seen ? s.calls() : null, !seen || !s.known() && s.calls() > 0 ? null : s.repeated().stream().map(r -> r.site() == null ? new Repeat(null, null, r.calls())
                : new Repeat(r.site().at().function(), r.site().at().file() + " line " + r.site().at().line(), r.calls())).toList(),
                s.waitMeasured() ? (Double) s.waitMs() : null, w == null ? null : w.cpuMs(), w == null ? 0 : w.requests(),
                seen && w != null ? (Double) w.dbMs() : null, Math.max(0, s.serverMs() - (w == null ? 0 : w.ownMs())), w == null ? 0 : w.processes());
    }

    synchronized CallSites sites(int users) {
        return check == null ? null : check.sites(users);
    }

    public synchronized Seen seen() {
        if (check == null) return new Seen(TracedCheck.timingOnly(why), List.of());
        List<Finding> findings = check.findings();
        return new Seen(check.text(findings), findings);
    }
}
