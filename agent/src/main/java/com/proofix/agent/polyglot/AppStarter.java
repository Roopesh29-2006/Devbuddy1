package com.proofix.agent.polyglot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.approval.Approver;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Starts a Python, Node or Go app after the person's yes: from its own folder, in one process, with a plain-words
 * reason when it does not come up, and with the page list of the running app for Flask and Django.
 */
public final class AppStarter {
    private AppStarter() {}

    private static final int KEPT_LINES = 400;
    /** A largest table below this is too small to show slowdowns that grow with the data. */
    static final int FEW_ROWS = 100;

    /** {@code analysis}: with the new page list when there is one. {@code failure}: null when the app is up.
     * {@code notTraced}: null when its requests are traced, else the plain reason. {@code checkBegins}: see
     * {@link Tracers.Setup#round}. */
    public record Started(PolyglotRepoService.RunningApp app, RepoAnalysis analysis, List<String> notes, String failure,
                          String notTraced, Path checkBegins) {}

    public static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl,
                                String healthPath, boolean countRows, Consumer<String> output) {
        return start(service, analysis, command, baseUrl, healthPath, countRows, output, null);
    }

    /** {@code approver}: asked before tracing packages are installed; null: nothing is installed. */
    public static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl,
                                String healthPath, boolean countRows, Consumer<String> output, Approver approver) {
        return start(service, analysis, command, baseUrl, healthPath, countRows, output, approver, Map.of());
    }

    /** {@code more}: environment variables for this one start; its PYTHONPATH goes before the app's own. */
    static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl, String healthPath,
                         boolean countRows, Consumer<String> output, Approver approver, Map<String, String> more) {
        PolyglotRepoService.StartAppRequest asked = PolyglotRepoService.StartAppRequest.custom(
                analysis.repoPath(), command == null || command.isBlank() ? analysis.startCommandDisplay() : command, baseUrl, healthPath);
        List<String> notes = new ArrayList<>();
        List<String> words = asked.startCommand();
        Path dir = analysis.repoPath().resolve(analysis.appPath()).normalize();
        boolean python = analysis.primaryLanguage().equals("python");
        Map<String, String> flaskApp = Map.of();
        if (!words.isEmpty()) {
            if (python) {
                SafeStart.Command safe = SafeStart.withoutReloader(words);
                SafeStart.FlaskApp named = SafeStart.flaskApp(safe.words());
                words = named.words();
                flaskApp = named.env();
                if (safe.note() != null) notes.add(safe.note());
            }
            words = CommandWords.resolveIn(words, dir);
        }
        PolyglotRepoService.StartAppRequest req = withEnv(new PolyglotRepoService.StartAppRequest(dir, words, asked.baseUrl(),
                asked.healthPath(), asked.readyTimeoutSeconds(),
                python ? with(SafeStart.env(SafeStart.framework(words, analysis.primaryFramework())), flaskApp) : Map.of()), pathFirst(more, System.getenv("PYTHONPATH")));

        Deque<String> printed = new ArrayDeque<>();
        Consumer<String> keep = line -> {
            synchronized (printed) {
                if (printed.size() == KEPT_LINES) printed.removeFirst();
                printed.addLast(line);
            }
            if (output != null) output.accept(line);
        };
        Tracers.Setup tracing = tracing(service, analysis, req, approver, keep);
        PolyglotRepoService.RunningApp app = service.startApp(tracing.on() ? withEnv(req, pathAfterBoot(tracing.env(), more, req.env())) : req, keep);
        String notTraced = Tracers.notTraced(tracing);
        if (tracing.on() && !app.ready() && app.message().startsWith("App exited")) { // is it the tracing? then without it
            synchronized (printed) {
                printed.clear();
            }
            app = service.startApp(req, keep);
            notTraced = "the app didn't start with tracing on, so DevBuddy started it without";
        }
        List<String> lines;
        synchronized (printed) {
            lines = List.copyOf(printed);
        }
        if (!app.ready()) {
            // without a log file the app never ran (no command, port busy, program not found): the message says it all
            return new Started(app, analysis, notes, app.logFile() == null ? app.message() : StartFailure.text(app.message(), lines), notTraced, null);
        }
        if (lines.stream().anyMatch(l -> l.contains("unapplied migration"))) {
            notes.add("Migrations not run: Django says some are not applied. Pages that need those tables will fail.");
        }
        if (notTraced != null) {
            notes.add(TracedCheck.timingOnly(notTraced));
        } else {
            List<String> missed = Tracers.untraced(tracing);
            notes.add("Tracing is on for this start: a Quick Check also looks inside the requests."
                    + (missed.isEmpty() ? "" : " Not traced, for example because of their version: " + String.join(", ", missed) + "."));
        }
        String framework = SafeStart.framework(req.startCommand(), analysis.primaryFramework());
        if (!framework.equals("flask") && !framework.equals("django")) {
            RepoAnalysis known = notTraced == null ? nodePages(tracing.pages(), analysis, notes) : analysis;
            return new Started(app, known, notes, null, notTraced, tracing.round());
        }

        PageLister.Listing listing = service.listPages(req, analysis, countRows);
        if (listing.pages() == null) {
            notes.add("Page list: " + analysis.pagesText() + ". The app couldn't be asked: " + listing.why());
            return new Started(app, analysis, notes, null, notTraced, tracing.round());
        }
        List<PolyglotEndpoint> pages = listing.pages();
        RepoAnalysis known = analysis.withPages(pages, RepoAnalysis.FROM_RUNNING_APP);
        notes.add("Page list: " + known.pagesText() + "."
                + (listing.leftOut() > 0 ? (framework.equals("django") ? " Left out: the admin site." : " Left out: static files.") : ""));
        String rows = rowsNote(listing.rows());
        if (rows != null) notes.add(rows);
        return new Started(app, known, notes, null, notTraced, tracing.round());
    }

    /** The page list an Express app wrote while it built its routers, with every mount prefix. */
    private static RepoAnalysis nodePages(Path file, RepoAnalysis analysis, List<String> notes) {
        if (file == null) return analysis;
        try {
            for (int i = 0; i < 10 && !Files.isRegularFile(file); i++) Thread.sleep(100);
            if (!Files.isRegularFile(file)) return analysis;
            Thread.sleep(200); // pages added right after the start
            PageLister.Listing l = PageLister.read(new ObjectMapper().readTree(file.toFile()), analysis.primaryFramework(), analysis.endpoints());
            if (l.pages().isEmpty()) return analysis;
            RepoAnalysis known = analysis.withPages(l.pages(), RepoAnalysis.FROM_RUNNING_APP);
            notes.add("Page list: " + known.pagesText() + "."
                    + (l.leftOut() > 0 ? " Left out: " + l.leftOut() + " whose address is a regular expression." : ""));
            return known;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return analysis;
        } catch (IOException e) {
            return analysis;
        }
    }

    /** Flask, Django and Node apps are traced; the rest is timed. */
    private static Tracers.Setup tracing(PolyglotRepoService service, RepoAnalysis analysis, PolyglotRepoService.StartAppRequest req,
                                         Approver approver, Consumer<String> say) {
        String language = analysis.primaryLanguage();
        String framework = SafeStart.framework(req.startCommand(), analysis.primaryFramework());
        boolean python = language.equals("python");
        if (!python && !language.equals("javascript") && !language.equals("typescript")) {
            return Tracers.Setup.off("DevBuddy has no tracing for " + language + " yet");
        }
        if (python && !framework.equals("flask") && !framework.equals("django")) {
            return Tracers.Setup.off("DevBuddy's Python tracing covers Flask and Django");
        }
        if (req.startCommand().isEmpty() || ReadyCheck.portBusy(req.baseUrl())) return Tracers.Setup.off("the app wasn't started");
        String own = python && !analysis.startCommand().isEmpty()
                ? CommandWords.resolveIn(analysis.startCommand(), req.repoPath()).get(0) : "python";
        return new Tracers(service.paths()).prepare(python ? Tracers.PYTHON : Tracers.NODE, req.startCommand(), own, System.getenv(),
                approver, say);
    }

    private static Map<String, String> with(Map<String, String> env, Map<String, String> more) {
        Map<String, String> out = new HashMap<>(env);
        out.putAll(more);
        return out;
    }

    private static Map<String, String> pathFirst(Map<String, String> more, String own) {
        String first = more.get("PYTHONPATH");
        if (first == null || own == null || own.isBlank()) return more;
        Map<String, String> out = new HashMap<>(more);
        out.put("PYTHONPATH", first + File.pathSeparator + own);
        return out;
    }

    /** The tracing's own folder stays first, then what this start asked for. */
    static Map<String, String> pathAfterBoot(Map<String, String> tracing, Map<String, String> more, Map<String, String> start) {
        String boot = tracing.get("PYTHONPATH");
        if (boot == null || !more.containsKey("PYTHONPATH")) return tracing;
        Map<String, String> out = new HashMap<>(tracing);
        out.put("PYTHONPATH", boot.split(java.util.regex.Pattern.quote(File.pathSeparator), 2)[0] + File.pathSeparator + start.get("PYTHONPATH"));
        return out;
    }

    private static PolyglotRepoService.StartAppRequest withEnv(PolyglotRepoService.StartAppRequest r, Map<String, String> more) {
        Map<String, String> env = new HashMap<>(r.env());
        env.putAll(more);
        return new PolyglotRepoService.StartAppRequest(r.repoPath(), r.startCommand(), r.baseUrl(), r.healthPath(), r.readyTimeoutSeconds(), env);
    }

    /** What the row counts mean; null when they were not asked for or are fine. */
    static String rowsNote(PageLister.Rows rows) {
        if (rows == null) return null;
        if (rows.largest() < 0) return "DevBuddy couldn't count the database's rows. With very few rows, slowdowns like N+1 may not show.";
        if (rows.tables() == 0) return "The database has no tables of the app's own, so slowdowns like N+1 can't show. Have the migrations been run?";
        if (rows.largest() < FEW_ROWS) {
            return "The database has very few rows (largest table: " + rows.largest() + "). Slowdowns like N+1 may not show; test with more data.";
        }
        return null;
    }
}
