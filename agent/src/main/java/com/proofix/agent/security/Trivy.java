package com.proofix.agent.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.app.AppEnv;
import com.proofix.runner.angio.AngioPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * [SEC] The pinned Trivy, which finds libraries with known problems and risky configuration files (Dockerfile and the like).
 * Two separate steps: {@link #updateDatabase} downloads the public vulnerability database and gets no path of the app;
 * {@link #scan} reads the app with every network feature off, so nothing about the app leaves this machine.
 * <p>A {@code trivy.yaml} in the app is not used (it could switch the checks off); single problems the team listed in
 * {@code .trivyignore} stay ignored.
 */
public final class Trivy {

    static final PinnedTool TOOL = new PinnedTool("trivy", "0.76.2", "dd07adf881a72b54d1a922191d62fa939938df2155be85a727da93b67b24e617");

    static final Duration SCAN_LIMIT = Duration.ofMinutes(5);
    static final Duration DATABASE_LIMIT = Duration.ofMinutes(20);
    /** The database takes about 2 GB on disk and its download needs some room next to it. */
    static final long DATABASE_SPACE = 3L * 1024 * 1024 * 1024;
    static final int FOUND = 10;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A risky setting in a configuration file; {@code line} 0 when it is about the whole file. */
    public record ConfigFinding(Severity severity, String file, int line, String id, String title, String fix) {}

    /** {@code libraries}: how many libraries were looked up; {@code gaps}: what could not be checked. */
    record Result(List<LibraryFinding> findings, List<ConfigFinding> configs, int libraries, List<Coverage.Gap> gaps) {}

    private final Path exe;
    private final Path work;
    private final Path mavenCache;
    private final ScannerRunner runner;
    private final Map<String, String> env;
    private final Clock clock;
    /** Tests lower it, so that they do not depend on this machine's disk. */
    long neededSpace = DATABASE_SPACE;

    /** {@code work}: DevBuddy's own folder for the database and Trivy's temporary files. */
    Trivy(Path exe, Path work, Path mavenCache, ScannerRunner runner, Map<String, String> inheritedEnv, Clock clock) {
        this.exe = exe;
        this.work = work;
        this.mavenCache = mavenCache;
        this.runner = runner;
        this.clock = clock;
        String tmp = work.resolve("tmp").toString();
        this.env = AppEnv.forApp(inheritedEnv, Map.of());
        this.env.keySet().removeIf(k -> k.toUpperCase(Locale.ROOT).startsWith("TRIVY_")); // each would change a setting
        this.env.putAll(Map.of("TRIVY_CACHE_DIR", work.resolve("cache").toString(), "TEMP", tmp, "TMP", tmp, "TMPDIR", tmp));
    }

    /** The installed program, verified. */
    public static Trivy installed(AngioPaths paths, Map<String, String> inheritedEnv) throws ScanException {
        return new Trivy(TOOL.installed(paths), paths.root().resolve("trivy"),
                Path.of(System.getProperty("user.home")).resolve(".m2").resolve("repository"), ScannerRunner.REAL, inheritedEnv, Clock.systemUTC());
    }

    /** True when there is no vulnerability database yet, or a newer one is out. */
    public boolean databaseDue() {
        Instant next = databaseTime("NextUpdate");
        return next == null || !clock.instant().isBefore(next);
    }

    /**
     * Downloads the database when it is due. An older one is still used when that fails ({@code notes} is told its date);
     * without any there is no scan.
     */
    public void updateDatabase(Consumer<String> notes) throws ScanException {
        if (!databaseDue()) return;
        notes.accept("Downloading the public vulnerability database (about 150 MB; this can take a few minutes)...");
        String problem;
        try {
            Files.createDirectories(work.resolve("tmp"));
            if (Files.getFileStore(work).getUsableSpace() < neededSpace) {
                problem = "the drive with DevBuddy's data folder has less than 3 GB free, which the vulnerability database needs; free some space, "
                        + "or keep the data on another drive with java -Ddevbuddy.data.dir=<folder>";
            } else {
                ScannerRunner.Output o = runner.run(List.of(exe.toString(), "filesystem", "--download-db-only", "--no-progress", "--disable-telemetry",
                        "--skip-version-check", "--config="), env, work, DATABASE_LIMIT);
                if (o.code() == 0 && databaseTime("UpdatedAt") != null) return;
                problem = "the vulnerability database could not be downloaded; check the internet connection and try again";
            }
        } catch (IOException e) {
            problem = "DevBuddy's data folder cannot be written";
        } catch (ScanException e) {
            problem = "the vulnerability database could not be downloaded: " + e.getMessage();
        }
        Instant old = databaseTime("UpdatedAt");
        if (old == null) throw new ScanException(problem);
        notes.accept("Using the vulnerability database from " + old.toString().substring(0, 10) + ", so newer problems are missed: " + problem + ".");
    }

    private Instant databaseTime(String field) {
        try {
            Path meta = work.resolve("cache").resolve("db").resolve("metadata.json");
            return Instant.parse(JSON.readTree(Files.readAllBytes(meta)).path(field).asText(""));
        } catch (IOException | DateTimeParseException e) {
            return null;
        }
    }

    /** Scans the files under {@code app}, without any network use. */
    Result scan(Path app) throws ScanException {
        try {
            Files.createDirectories(work.resolve("tmp")); // Trivy fails without its temporary folder
        } catch (IOException e) {
            throw new ScanException("DevBuddy's data folder cannot be written");
        }
        Path ignore = app.resolve(".trivyignore");
        List<String> words = List.of(exe.toString(), "filesystem", "--scanners", "vuln,misconfig", "--format", "json", "--list-all-pkgs",
                "--offline-scan", "--skip-db-update", "--skip-java-db-update", "--skip-check-update", "--skip-vex-repo-update", "--disable-telemetry",
                "--skip-version-check", "--no-progress", "--exit-code", Integer.toString(FOUND), "--config=",
                "--ignorefile=" + (Files.isRegularFile(ignore) ? ignore : ""), app.toString());
        // Run from DevBuddy's folder, not the app's: Trivy also looks for its settings in the current folder.
        ScannerRunner.Output o = runner.run(words, env, work, SCAN_LIMIT);
        if ((o.code() != 0 && o.code() != FOUND) || o.errors().lines().anyMatch(Trivy::realError)) {
            throw new ScanException("Trivy reported an error, so the library and configuration check is incomplete");
        }
        return read(o, app);
    }

    /** An error line, other than the one saying that it uses its built-in configuration checks (which is what we want). */
    private static boolean realError(String line) {
        return line.matches(".*\\s(ERROR|FATAL)\\s.*") && !line.contains("Falling back to embedded checks");
    }

    private Result read(ScannerRunner.Output o, Path app) throws ScanException {
        JsonNode root;
        try {
            root = JSON.readTree(o.out());
        } catch (JsonProcessingException e) {
            throw new ScanException("Trivy's report is not valid JSON");
        }
        if (root == null || !root.path("SchemaVersion").isInt()) throw new ScanException("Trivy's report could not be read");

        Map<String, List<Coverage.Seen>> seen = new LinkedHashMap<>();
        Map<List<String>, List<LibraryFinding.Issue>> issues = new LinkedHashMap<>();
        List<ConfigFinding> configs = new ArrayList<>();
        for (JsonNode r : root.path("Results")) {
            String file = r.path("Target").asText("").replace('\\', '/');
            for (JsonNode p : r.path("Packages")) {
                String relation = p.path("Relationship").asText("");
                seen.computeIfAbsent(file, k -> new ArrayList<>()).add(new Coverage.Seen(p.path("Name").asText(""), p.path("Version").asText(""),
                        relation.equals("root") || relation.equals("workspace")));
            }
            for (JsonNode v : r.path("Vulnerabilities")) {
                String id = v.path("VulnerabilityID").asText("");
                issues.computeIfAbsent(List.of(file, v.path("PkgName").asText(""), v.path("InstalledVersion").asText("")), k -> new ArrayList<>())
                        .add(new LibraryFinding.Issue(id, Severity.of(v.path("Severity").asText("")), v.path("Title").asText(id),
                                v.path("PrimaryURL").asText(""), v.path("FixedVersion").asText("")));
            }
            for (JsonNode m : r.path("Misconfigurations")) {
                if (!m.path("Status").asText("").equals("FAIL")) continue;
                configs.add(new ConfigFinding(Severity.of(m.path("Severity").asText("")), file, m.path("CauseMetadata").path("StartLine").asInt(0),
                        m.path("ID").asText(""), m.path("Title").asText(""), m.path("Resolution").asText("")));
            }
        }
        if ((o.code() == FOUND) != (!issues.isEmpty() || !configs.isEmpty())) throw new ScanException("Trivy's exit code and report disagree");

        List<LibraryFinding> findings = new ArrayList<>();
        issues.forEach((k, v) -> findings.add(LibraryFinding.of(k.get(0), k.get(1), k.get(2), v)));
        findings.sort(Comparator.comparing(LibraryFinding::severity).thenComparing(LibraryFinding::file).thenComparing(LibraryFinding::library));
        configs.sort(Comparator.comparing(ConfigFinding::severity).thenComparing(ConfigFinding::file).thenComparing(ConfigFinding::id));
        int libraries = (int) seen.values().stream().flatMap(List::stream).filter(s -> !s.own() && !s.version().isBlank())
                .map(s -> s.name() + "@" + s.version()).distinct().count();
        return new Result(findings, configs, libraries, Coverage.gaps(app, seen, mavenCache));
    }
}
