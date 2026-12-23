package com.proofix.agent.polyglot;

import com.proofix.agent.app.CommandWords;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

    /** {@code analysis}: with the new page list when there is one. {@code failure}: null when the app is up. */
    public record Started(PolyglotRepoService.RunningApp app, RepoAnalysis analysis, List<String> notes, String failure) {}

    public static Started start(PolyglotRepoService service, RepoAnalysis analysis, String command, String baseUrl,
                                String healthPath, boolean countRows, Consumer<String> output) {
        PolyglotRepoService.StartAppRequest asked = PolyglotRepoService.StartAppRequest.custom(
                analysis.repoPath(), command == null || command.isBlank() ? analysis.startCommandDisplay() : command, baseUrl, healthPath);
        List<String> notes = new ArrayList<>();
        List<String> words = asked.startCommand();
        Path dir = analysis.repoPath().resolve(analysis.appPath()).normalize();
        boolean python = analysis.primaryLanguage().equals("python");
        if (!words.isEmpty()) {
            if (python) {
                SafeStart.Command safe = SafeStart.withoutReloader(words);
                words = safe.words();
                if (safe.note() != null) notes.add(safe.note());
            }
            words = CommandWords.resolveIn(words, dir);
        }
        PolyglotRepoService.StartAppRequest req = new PolyglotRepoService.StartAppRequest(dir, words, asked.baseUrl(),
                asked.healthPath(), asked.readyTimeoutSeconds(),
                python ? SafeStart.env(analysis.primaryFramework()) : Map.of());

        Deque<String> printed = new ArrayDeque<>();
        PolyglotRepoService.RunningApp app = service.startApp(req, line -> {
            synchronized (printed) {
                if (printed.size() == KEPT_LINES) printed.removeFirst();
                printed.addLast(line);
            }
            if (output != null) output.accept(line);
        });
        List<String> lines;
        synchronized (printed) {
            lines = List.copyOf(printed);
        }
        if (!app.ready()) {
            // without a log file the app never ran (no command, port busy, program not found): the message says it all
            return new Started(app, analysis, notes, app.logFile() == null ? app.message() : StartFailure.text(app.message(), lines));
        }
        if (lines.stream().anyMatch(l -> l.contains("unapplied migration"))) {
            notes.add("Migrations not run: Django says some are not applied. Pages that need those tables will fail.");
        }
        String framework = analysis.primaryFramework();
        if (!framework.equals("flask") && !framework.equals("django")) return new Started(app, analysis, notes, null);

        PageLister.Listing listing = service.listPages(req, analysis, countRows);
        if (listing.pages() == null) {
            notes.add("Page list: " + analysis.pagesText() + ". The app couldn't be asked: " + listing.why());
            return new Started(app, analysis, notes, null);
        }
        List<PolyglotEndpoint> pages = listing.pages();
        RepoAnalysis known = analysis.withPages(pages, RepoAnalysis.FROM_RUNNING_APP);
        notes.add("Page list: " + known.pagesText() + "."
                + (listing.leftOut() > 0 ? (framework.equals("django") ? " Left out: the admin site." : " Left out: static files.") : ""));
        String rows = rowsNote(listing.rows());
        if (rows != null) notes.add(rows);
        return new Started(app, known, notes, null);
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
