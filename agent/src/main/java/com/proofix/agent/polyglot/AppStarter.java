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
    /** These are built before they start, the first time with every library they use. */
    private static final java.util.Set<String> COMPILED = java.util.Set.of("java", "go", "rust", "dotnet");
    static final int COMPILED_READY_TIMEOUT_S = 600;
    /** Gin prints every page with its whole address while it starts, unless the app turned that off. */
    private static final java.util.regex.Pattern GIN_PAGE = java.util.regex.Pattern.compile("^\\[GIN-debug] ([A-Z]+)\\s+(/\\S*)\\s+--> (\\S+) \\(\\d+ handlers\\)$");
    private static final int MAX_GIN_PAGES = 5_000;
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
    public static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl, String healthPath,
                         boolean countRows, Consumer<String> output, Approver approver, Map<String, String> more) {
        return start(service, analysis, command, baseUrl, healthPath, countRows, output, approver, more, true);
    }

    /** {@code trace} false: exactly the app itself, for times that DevBuddy's own tracing would make longer. */
    public static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl, String healthPath,
                         boolean countRows, Consumer<String> output, Approver approver, Map<String, String> more, boolean trace) {
        PolyglotRepoService.StartAppRequest asked = PolyglotRepoService.StartAppRequest.custom(
                analysis.repoPath(), command == null || command.isBlank() ? analysis.startCommandDisplay() : command, baseUrl, healthPath);
        List<String> notes = new ArrayList<>();
        List<String> words = asked.startCommand();
        Path dir = analysis.repoPath().resolve(analysis.appPath()).normalize();
        boolean python = analysis.primaryLanguage().equals("python");
        Map<String, String> flaskApp = Map.of();
        CommandWords.WithSettings given = CommandWords.settings(words);
        words = given.words();
        String url = asked.baseUrl();
        if (!words.isEmpty()) {
            if (python) {
                int wanted = port(url);
                int own = SafeStart.port(words);
                if (own > 0 && wanted > 0 && own != wanted) {
                    if (words.equals(analysis.startCommand())) { // DevBuddy's own suggestion: the person's address counts
                        words = SafeStart.withPort(words, wanted);
                    } else if (wanted == port(analysis.suggestedBaseUrl())) { // only the command was edited
                        url = url.replaceFirst(":" + wanted + "(?=/|$)", ":" + own);
                    } else {
                        String why = "The start command uses port " + own + ", but the address says " + wanted + ". Make them the same.";
                        return new Started(new PolyglotRepoService.RunningApp("", url, healthPath, true, -1, null, String.join(" ", words), false, why, 0),
                                analysis, notes, why, "the app wasn't started", null);
                    }
                }
                SafeStart.Command safe = SafeStart.withoutReloader(words);
                SafeStart.FlaskApp named = SafeStart.flaskApp(safe.words());
                words = named.words();
                flaskApp = named.env();
                if (safe.note() != null) notes.add(safe.note());
            }
            words = CommandWords.resolveIn(CommandWords.resolveIn(words, dir), analysis.repoPath()); // a wrapper may be at the top only
        }
        if (SafeStart.program(words.isEmpty() ? List.of("") : words).startsWith("gradle")) { // Gradle's background program would keep the app running
            String own = System.getenv("GRADLE_OPTS");
            more = with(more, Map.of("GRADLE_OPTS", (own == null || own.isBlank() ? "" : own + " ") + "-Dorg.gradle.daemon=false"));
        }
        PolyglotRepoService.StartAppRequest req = withEnv(new PolyglotRepoService.StartAppRequest(dir, words, url,
                asked.healthPath(), COMPILED.contains(analysis.primaryLanguage()) ? COMPILED_READY_TIMEOUT_S : asked.readyTimeoutSeconds(),
                python ? with(with(given.settings(), SafeStart.env(SafeStart.framework(words, analysis.primaryFramework()))), flaskApp) : given.settings()),
                pathFirst(more, given.settings().getOrDefault("PYTHONPATH", System.getenv("PYTHONPATH"))));

        Deque<String> printed = new ArrayDeque<>();
        Map<String, String> gin = new java.util.LinkedHashMap<>(); // "GET /users/:id" -> its function
        Consumer<String> keep = line -> {
            java.util.regex.Matcher page = GIN_PAGE.matcher(line.strip());
            if (!line.startsWith("DevBuddy: ")) synchronized (printed) {
                if (page.matches() && gin.size() < MAX_GIN_PAGES) gin.put(page.group(1) + " " + page.group(2), page.group(3));
                if (printed.size() == KEPT_LINES) printed.removeFirst();
                printed.addLast(line);
            }
            if (output != null) output.accept(line);
        };
        Tracers.Setup tracing = trace ? tracing(service, analysis, req, approver, keep) : Tracers.Setup.off(CLEAN);
        PolyglotRepoService.RunningApp app = service.startApp(tracing.on() ? withWords(withEnv(req, pathAfterBoot(tracing.env(), req.env())), tracing.words()) : req, keep);
        String notTraced = Tracers.notTraced(tracing);
        RepoAnalysis said = analysis;
        if (python && !app.ready() && !req.env().containsKey(UTF8) && printed(printed).stream().anyMatch(StartFailure::notUtf8)) {
            printed(printed, true);
            req = withEnv(req, Map.of(UTF8, "1"));
            app = service.startApp(tracing.on() ? withWords(withEnv(req, pathAfterBoot(tracing.env(), req.env())), tracing.words()) : req, keep);
            if (app.ready()) {
                List<String> again = new ArrayList<>(List.of(UTF8 + "=1"));
                again.addAll(asked.startCommand());
                said = analysis.withStart(line(again));
                notes.add("Added " + UTF8 + "=1 to the start command: this app reads files with special characters, which Python on Windows "
                        + "doesn't expect by default.");
            }
        }
        if (tracing.on() && !app.ready() && app.message().startsWith("App exited") && !endedAtOnce(app)) { // is it the tracing? then without it
            printed(printed, true);
            app = service.startApp(req, keep);
            notTraced = "the app didn't start with tracing on, so DevBuddy started it without";
        }
        List<String> lines = printed(printed);
        analysis = said;
        if (!app.ready()) {
            if (endedAtOnce(app) && StartFailure.likelyCause(lines) == null) {
                return new Started(app, analysis, notes, ENDED_AT_ONCE + "\n" + app.message(), notTraced, null);
            }
            // without a log file the app never ran (no command, port busy, program not found): the message says it all
            return new Started(app, analysis, notes, app.logFile() == null ? app.message()
                    : StartFailure.text(app.message(), lines, StartFailure.settingsProblem(lines) ? otherSettings(dir, given) : null), notTraced, null);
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
            Map<String, String> told;
            synchronized (printed) {
                told = new java.util.LinkedHashMap<>(gin);
            }
            if (!told.isEmpty()) {
                known = analysis.withPages(ginPages(told, analysis.endpoints()), RepoAnalysis.FROM_RUNNING_APP);
                notes.add("Page list: " + known.pagesText() + ".");
            }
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

    static final String CLEAN = "this start is for the times only";

    static final String ENDED_AT_ONCE = "The start command ended by itself without an error. Either it only prepares something, or it puts the app in the background, where "
            + "DevBuddy can't look after it. Use a start command that keeps running until you stop it (many programs have an option such as --no-daemon). "
            + "If a copy of the app is still running in the background, stop it first.";

    private static boolean endedAtOnce(PolyglotRepoService.RunningApp app) {
        return app.message().startsWith("App exited with code 0 ");
    }

    private static final String UTF8 = "PYTHONUTF8";

    private static List<String> printed(Deque<String> lines) {
        return printed(lines, false);
    }

    private static List<String> printed(Deque<String> lines, boolean clear) {
        synchronized (lines) {
            List<String> all = List.copyOf(lines);
            if (clear) lines.clear();
            return all;
        }
    }

    private static int port(String url) {
        try {
            return java.net.URI.create(url).getPort();
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    /** The words as one line that {@link CommandWords#split} reads back. */
    public static String line(List<String> words) {
        return String.join(" ", words.stream().map(w -> w.isEmpty() || w.chars().anyMatch(Character::isWhitespace) ? "\"" + w + "\"" : w).toList());
    }

    /** What to try when a Django app's default settings don't work here; null when the project has no development settings. */
    static String otherSettings(Path dir, CommandWords.WithSettings given) {
        List<String> words = given.words();
        if (!SafeStart.framework(words, "").equals("django") || given.settings().containsKey(DjangoSettings.NAME)) return null;
        String manage = words.stream().filter(w -> w.endsWith("manage.py")).findFirst().orElse("manage.py");
        List<String> found = DjangoSettings.forDevelopment(dir.resolve(manage).normalize());
        if (found.isEmpty()) return null;
        List<String> next = new ArrayList<>(List.of(DjangoSettings.NAME + "=" + found.get(0)));
        next.addAll(given.prefix());
        next.addAll(words);
        return "This project also has " + String.join(", ", found) + ", which " + (found.size() == 1 ? "looks" : "look")
                + " made for development. To use " + (found.size() == 1 ? "it" : "the first") + ", start with: " + line(next);
    }

    /** The pages Gin named; the file and line come from the only page of the code with the same method and function. */
    static List<PolyglotEndpoint> ginPages(Map<String, String> told, List<PolyglotEndpoint> fromCode) {
        List<PolyglotEndpoint> out = new ArrayList<>();
        told.forEach((page, function) -> {
            String method = page.substring(0, page.indexOf(' '));
            String name = function.substring(function.lastIndexOf('.') + 1);
            if (page.endsWith("/") && function.equals(told.get(page.substring(0, page.length() - 1)))) return; // "/a" and "/a/": the same page
            List<PolyglotEndpoint> same = fromCode.stream().filter(c -> c.method().equals(method)
                    && c.handler().substring(c.handler().lastIndexOf('.') + 1).equals(name)).toList();
            boolean one = same.stream().map(c -> c.file()).distinct().count() == 1;
            out.add(new PolyglotEndpoint(method, page.substring(page.indexOf(' ') + 1), one ? same.get(0).file() : "", one ? same.get(0).line() : 0,
                    "gin", name));
        });
        out.sort(PolyglotEndpoint.ORDER);
        return out;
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

    /** Flask, Django, Node and Java apps are traced; the rest is timed. */
    private static Tracers.Setup tracing(PolyglotRepoService service, RepoAnalysis analysis, PolyglotRepoService.StartAppRequest req,
                                         Approver approver, Consumer<String> say) {
        String language = analysis.primaryLanguage();
        String framework = SafeStart.framework(req.startCommand(), analysis.primaryFramework());
        boolean python = language.equals("python");
        if (language.equals("java")) {
            if (req.startCommand().isEmpty() || ReadyCheck.portBusy(req.baseUrl())) return Tracers.Setup.off("the app wasn't started");
            return new Tracers(service.paths()).prepare(Tracers.JAVA, req.startCommand(), "", System.getenv(), approver, say);
        }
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

    private static PolyglotRepoService.StartAppRequest withWords(PolyglotRepoService.StartAppRequest r, List<String> more) {
        if (more.isEmpty()) return r;
        List<String> words = new ArrayList<>(r.startCommand());
        words.addAll(1, more); // before the tasks: what follows them may belong to the app
        return new PolyglotRepoService.StartAppRequest(r.repoPath(), words, r.baseUrl(), r.healthPath(), r.readyTimeoutSeconds(), r.env());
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

    /** The tracing's own folder stays first, then what this start or its command asked for ("PYTHONPATH=src python ..."). */
    static Map<String, String> pathAfterBoot(Map<String, String> tracing, Map<String, String> start) {
        String boot = tracing.get("PYTHONPATH");
        if (boot == null || !start.containsKey("PYTHONPATH")) return tracing;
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
