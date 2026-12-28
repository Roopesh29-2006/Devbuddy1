package com.proofix.agent.security;

import com.proofix.agent.app.AppEnv;
import com.proofix.runner.angio.AngioPaths;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * [SEC] The pinned Gitleaks, which finds secrets in an app's files and git history.
 * <p>It always uses Gitleaks' own rules: a {@code .gitleaks.toml} in the scanned app could switch every rule off.
 * A single finding the team marked ({@code .gitleaksignore}, {@code gitleaks:allow}) stays ignored.
 */
public final class Gitleaks {

    static final PinnedTool TOOL = new PinnedTool("gitleaks", "8.30.1", "17157e2ee8b76fc8b1d8bee607a250e34b8a8023c8bc81822d4b5ee4d78fcb7c");

    static final Duration LIMIT = Duration.ofMinutes(5);
    /** Larger files (videos, database dumps) are not read: one could use up the whole time limit. The report says so. */
    static final int MAX_FILE_MB = 20;
    /** Its exit code when it found something; its own default (1) also means "failed". */
    static final int FOUND = 10;

    private final Path exe;
    private final ScannerRunner runner;
    private final Map<String, String> env;

    Gitleaks(Path exe, ScannerRunner runner, Map<String, String> inheritedEnv) {
        this.exe = exe;
        this.runner = runner;
        this.env = AppEnv.forApp(inheritedEnv, Map.of("GITLEAKS_CONFIG_TOML", "[extend]\nuseDefault = true\n",
                "GIT_TERMINAL_PROMPT", "0", "GIT_OPTIONAL_LOCKS", "0"));
        this.env.remove("GITLEAKS_CONFIG"); // would win over GITLEAKS_CONFIG_TOML
    }

    /** The installed program, verified. */
    public static Gitleaks installed(AngioPaths paths, Map<String, String> inheritedEnv) throws ScanException {
        return new Gitleaks(TOOL.installed(paths), ScannerRunner.REAL, inheritedEnv);
    }

    /**
     * Scans the files under {@code app} and, when {@code prefix} is not null, the git history of that folder on every
     * branch. {@code prefix}: the folder's path inside its repository ("" at the top, else ending in "/").
     */
    public List<SecretFinding> scan(Path app, String prefix) throws ScanException {
        List<Sarif.Hit> hits = new ArrayList<>(run(app, "dir", List.of("--max-target-megabytes=" + MAX_FILE_MB)));
        if (prefix != null) {
            for (Sarif.Hit h : run(app, "git", List.of("--log-opts=--full-history --all -- ."))) {
                // git names files from the top of the repository, the file scan from the app's folder
                String file = h.file().startsWith(prefix) ? h.file().substring(prefix.length()) : h.file();
                hits.add(new Sarif.Hit(h.rule(), h.description(), file, h.line(), h.commit()));
            }
        }
        return group(hits);
    }

    private List<Sarif.Hit> run(Path app, String what, List<String> options) throws ScanException {
        List<String> words = new ArrayList<>(List.of(exe.toString(), what, ".", "--redact", "--exit-code", Integer.toString(FOUND),
                "--report-format", "sarif", "--report-path", "-", "--no-banner", "--no-color", "--log-level", "error"));
        words.addAll(options);
        ScannerRunner.Output o = runner.run(words, env, app, LIMIT);
        // Gitleaks can fail (for example when git does) and still exit 0 with an empty report: an error line is a failure too.
        if ((o.code() != 0 && o.code() != FOUND) || !o.errors().isBlank()) {
            throw new ScanException("Gitleaks reported an error while reading the " + (what.equals("git") ? "git history" : "files")
                    + ", so the scan is incomplete");
        }
        List<Sarif.Hit> hits = Sarif.read(o.out());
        if ((o.code() == FOUND) == hits.isEmpty()) throw new ScanException("Gitleaks' exit code and report disagree");
        return hits;
    }

    /** One finding per rule and file; the worst first, then by file. */
    static List<SecretFinding> group(List<Sarif.Hit> hits) {
        Map<List<String>, List<Sarif.Hit>> byPlace = new LinkedHashMap<>();
        for (Sarif.Hit h : hits) byPlace.computeIfAbsent(List.of(h.file(), h.rule()), k -> new ArrayList<>()).add(h);
        List<SecretFinding> out = new ArrayList<>();
        for (List<Sarif.Hit> same : byPlace.values()) {
            TreeSet<Integer> lines = new TreeSet<>();
            TreeSet<String> commits = new TreeSet<>();
            for (Sarif.Hit h : same) {
                if (h.commit() == null) lines.add(h.line());
                else commits.add(h.commit());
            }
            Sarif.Hit first = same.get(0);
            out.add(SecretFinding.of(first.rule(), first.description(), first.file(), List.copyOf(lines), List.copyOf(commits)));
        }
        out.sort(Comparator.comparing(SecretFinding::severity).thenComparing(SecretFinding::file).thenComparing(SecretFinding::rule));
        return out;
    }
}
