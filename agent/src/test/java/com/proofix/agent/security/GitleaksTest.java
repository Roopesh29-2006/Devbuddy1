package com.proofix.agent.security;

import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The secrets scan: the pin, reading results, failures, the command; and the real Gitleaks when it is installed. */
class GitleaksTest {

    /** Looks like a GitHub token and is not one; put together here so that this file holds no match itself. */
    static final String FAKE = "ghp_" + "aB3xK9mQ7wE2rT5yU8iO" + "1pL4sD6fG0hJ2kZv";
    static final String COMMIT = "9275b1eb950a2fb6772f783668db67efee6f4b03";

    @TempDir
    Path tmp;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final List<List<String>> ran = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private Path app;
    /** The library check: finds nothing, with a fresh database, unless a test replaces it. */
    private Trivy trivy;

    @BeforeEach
    void app() throws IOException {
        app = Files.createDirectories(tmp.resolve("app"));
        trivy = trivy(TrivyTest.NOTHING);
    }

    private Trivy trivy(ScannerRunner.Output answer) throws IOException {
        Path db = Files.createDirectories(tmp.resolve("trivy/cache/db"));
        Files.writeString(db.resolve("metadata.json"), "{\"NextUpdate\":\"2026-12-20T00:00:00Z\"}");
        return new Trivy(Path.of("trivy"), tmp.resolve("trivy"), tmp.resolve("m2"), (words, env, dir, limit) -> answer, Map.of(), TrivyTest.NOW);
    }

    static String sarif(String... results) {
        return "{\"runs\":[{\"tool\":{\"driver\":{\"rules\":[{\"id\":\"github-pat\",\"shortDescription\":{\"text\":\"A GitHub token.\"}}]}},"
                + "\"results\":[" + String.join(",", results) + "]}]}";
    }

    static String result(String file, int line, String commit) {
        return "{\"ruleId\":\"github-pat\",\"message\":{\"text\":\"" + FAKE + "\"},\"locations\":[{\"physicalLocation\":{"
                + "\"artifactLocation\":{\"uri\":\"" + file + "\"},\"region\":{\"startLine\":" + line + ",\"snippet\":{\"text\":\"" + FAKE
                + "\"}}}}],\"partialFingerprints\":{\"commitSha\":\"" + commit + "\",\"commitMessage\":\"add " + FAKE + "\"}}";
    }

    private Gitleaks fake(ScannerRunner.Output files, ScannerRunner.Output history) {
        return new Gitleaks(Path.of("gitleaks"), (words, env, dir, limit) -> {
            ran.add(words);
            return words.get(1).equals("git") ? history : files;
        }, Map.of());
    }

    private static ScannerRunner.Output found(String... results) {
        return new ScannerRunner.Output(Gitleaks.FOUND, sarif(results), "");
    }

    private static final ScannerRunner.Output NOTHING = new ScannerRunner.Output(0, sarif(), "");

    private int command(SecurityCommand.Source<Gitleaks> scanner, boolean yes, String... args) {
        return SecurityCommand.run(args, new SecurityCommand.Env(tmp, tmp.resolve("no-hooks"), System.getenv(), scanner, () -> trivy, ask -> {
            asked.add(ask.question());
            return yes;
        }), new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void thePinMatchesTheDownloadScripts() throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(Path.of("../tools/security/gitleaks.properties"))) {
            p.load(in);
        }
        assertEquals(Gitleaks.TOOL.version(), p.getProperty("version"));
        assertEquals(Gitleaks.TOOL.sha256(), p.getProperty("exesha256"));
        assertTrue(p.getProperty("url").contains("/v" + Gitleaks.TOOL.version() + "/"));
    }

    @Test
    void aMissingOrChangedProgramIsRefused() throws IOException {
        Path exe = tmp.resolve("gitleaks.exe");
        assertTrue(assertThrows(ScanException.class, () -> Gitleaks.TOOL.verify(exe)).getMessage().contains("not installed"));
        Files.writeString(exe, "something else");
        assertTrue(assertThrows(ScanException.class, () -> Gitleaks.TOOL.verify(exe)).getMessage().startsWith("refused:"));
    }

    @Test
    void filesAndHistoryBecomeOneFindingPerRuleAndFile() throws ScanException {
        List<SecretFinding> got = fake(found(result("new.txt", 3, ""), result("a.txt", 7, ""), result("a.txt", 2, "")),
                found(result("svc/a.txt", 1, COMMIT), result("svc/gone.txt", 4, COMMIT))).scan(app, "svc/");
        assertEquals(List.of(
                new SecretFinding(Severity.HIGH, "github-pat", "A GitHub token.", "a.txt", List.of(2, 7), List.of(COMMIT)),
                new SecretFinding(Severity.HIGH, "github-pat", "A GitHub token.", "gone.txt", List.of(), List.of(COMMIT)),
                new SecretFinding(Severity.MEDIUM, "github-pat", "A GitHub token.", "new.txt", List.of(3), List.of())), got);
        for (List<String> words : ran) assertTrue(words.contains("--redact"));
    }

    @Test
    void aFailedScanIsNeverReportedAsClean() {
        for (ScannerRunner.Output bad : List.of(new ScannerRunner.Output(1, "", "boom " + FAKE),
                new ScannerRunner.Output(0, sarif(), "ERR [git] fatal: not a git repository"),
                new ScannerRunner.Output(0, "", ""), new ScannerRunner.Output(0, "{}", ""), new ScannerRunner.Output(0, FAKE, ""),
                new ScannerRunner.Output(Gitleaks.FOUND, sarif(), ""))) {
            ScanException e = assertThrows(ScanException.class, () -> fake(NOTHING, bad).scan(app, ""), bad.toString());
            assertFalse(e.getMessage().contains(FAKE), e.getMessage());
            assertThrows(ScanException.class, () -> fake(bad, NOTHING).scan(app, null), bad.toString());
        }
        assertEquals(2, command(() -> fake(new ScannerRunner.Output(1, "", "boom"), NOTHING), true, "security", "app"));
        assertFalse(out().contains("No secrets found"), out());
    }

    @Test
    void theCommandAsksFirstAndNeverPrintsTheSecret() {
        SecurityCommand.Source<Gitleaks> s = () -> fake(found(result("a.txt", 7, "")), NOTHING);
        assertEquals(2, command(s, false, "security", "app"));
        assertEquals(List.of(), ran, "nothing runs after a no");
        assertEquals(1, command(s, true, "security", "app"));
        assertTrue(asked.get(1).contains("no git history here"), asked.get(1));
        assertTrue(out().contains("MEDIUM  a.txt  [github-pat]") && out().contains("line 7"), out());
        assertFalse((out() + err()).contains(FAKE));
    }

    @Test
    void oneBrokenScannerDoesNotHideTheOtherAndIsNotAnAllClear() throws IOException {
        trivy = trivy(new ScannerRunner.Output(1, "", "FATAL"));
        assertEquals(1, command(() -> fake(found(result("a.txt", 7, "")), NOTHING), true, "security", "app"));
        assertTrue(out().contains("MEDIUM  a.txt") && out().contains("not an all-clear"), out());
        assertEquals(2, command(() -> fake(NOTHING, NOTHING), true, "security", "app"), "nothing found, but the library check failed");
        trivy = trivy(TrivyTest.NOTHING);
        Files.writeString(app.resolve("build.gradle"), "dependencies { }");
        outBytes.reset();
        assertEquals(2, command(() -> fake(NOTHING, NOTHING), true, "security", "app"), "nothing found, but a file was not checked");
        assertTrue(out().contains("build.gradle: it has no lock file"), out());
        assertEquals(2, command(() -> {
            throw new ScanException("not installed");
        }, true, "security", "app"));
        assertTrue(err().contains("no check for secrets: not installed"), err());
    }

    @Test
    void lessUrgentLibraryProblemsAreCountedAndShownWithAll() throws IOException {
        trivy = trivy(new ScannerRunner.Output(Trivy.FOUND, "{\"SchemaVersion\":2,\"Results\":[{\"Target\":\"x.lock\",\"Vulnerabilities\":["
                + TrivyTest.problem("CVE-1", "LOW", "2.0.0") + "]}]}", ""));
        assertEquals(1, command(() -> fake(NOTHING, NOTHING), true, "security", "app"));
        assertTrue(out().contains("Not shown: 1 libraries") && !out().contains("CVE-1"), out());
        assertEquals(1, command(() -> fake(NOTHING, NOTHING), true, "security", "app", "--all"));
        assertTrue(out().contains("LOW  g:lib 1.2.0  (x.lock)") && out().contains("update to 2.0.0 or newer. This is a new major version"), out());
    }

    @Test
    void usageAndAMissingFolder() {
        SecurityCommand.Source<Gitleaks> s = () -> fake(NOTHING, NOTHING);
        assertEquals(2, command(s, true, "security"));
        assertTrue(err().contains(SecurityCommand.USAGE));
        assertEquals(2, command(s, true, "security", "nowhere"));
        assertTrue(err().contains("no such folder"));
        assertEquals(0, command(s, true, "security", "app"));
        assertTrue(out().contains("No secrets found"));
    }

    @Test
    void theRealGitleaksFindsCurrentAndDeletedSecretsInTheAppsFolderOnly() throws Exception {
        AngioPaths paths = AngioPaths.fromSystem();
        assumeTrue(Files.exists(Gitleaks.TOOL.exe(paths)), "Gitleaks is not installed");
        TempRepo repo = new TempRepo(tmp.resolve("repo"));
        repo.write("svc/old.txt", "token=" + FAKE + "\n").write("other/x.txt", "token=" + FAKE + "\n").commit("add " + FAKE);
        repo.write("svc/old.txt", "gone\n").commit("remove it");
        Files.writeString(repo.dir.resolve("svc/big.txt"), "x".repeat(21 * 1024 * 1024) + "\ntoken=" + FAKE + "\n");
        repo.write("svc/new.txt", "\ntoken=" + FAKE + "\n").write("svc/.gitleaks.toml", "[allowlist]\npaths = ['''.*''']\n");
        var before = repo.files();

        assertEquals(1, command(() -> Gitleaks.installed(paths, System.getenv()), true, "security", "repo/svc"), err());

        assertTrue(asked.get(0).contains("its git history"), asked.get(0));
        assertTrue(out().contains("Possible secrets: 2 (1 HIGH, 1 MEDIUM)"), out());
        assertTrue(out().contains("Files over 20 MB were not read."), out());
        assertTrue(out().contains("HIGH  old.txt  [github-pat]"), out());
        assertTrue(out().contains("MEDIUM  new.txt  [github-pat]") && out().contains("line 2"), out());
        assertFalse((out() + err()).contains(FAKE), "the secret is never printed");
        assertEquals(before, repo.files(), "the scan changes nothing");
    }
}
