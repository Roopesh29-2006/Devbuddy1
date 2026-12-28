package com.proofix.agent.security;

import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The library and configuration check: the pin, the database, reading results, what was not checked; and the real Trivy when installed. */
class TrivyTest {

    static final Clock NOW = Clock.fixed(Instant.parse("2026-12-19T12:00:00Z"), ZoneOffset.UTC);
    static final ScannerRunner.Output NOTHING = new ScannerRunner.Output(0, "{\"SchemaVersion\":2}", "");

    @TempDir
    Path tmp;
    private Path app;
    private Path work;
    private final List<List<String>> ran = new ArrayList<>();
    private final List<Map<String, String>> envs = new ArrayList<>();
    private final List<String> notes = new ArrayList<>();

    @BeforeEach
    void folders() throws IOException {
        app = Files.createDirectories(tmp.resolve("app"));
        work = Files.createDirectories(tmp.resolve("work"));
    }

    private Trivy fake(ScannerRunner.Output answer) {
        Trivy t = new Trivy(Path.of("trivy"), work, tmp.resolve("m2"), (words, env, dir, limit) -> {
            ran.add(words);
            envs.add(env);
            return answer;
        }, Map.of("TRIVY_SEVERITY", "LOW", "GITHUB_TOKEN", "x", "PATH", "p"), NOW);
        t.neededSpace = 0;
        return t;
    }

    private void database(String next) throws IOException {
        Path db = Files.createDirectories(work.resolve("cache/db"));
        Files.writeString(db.resolve("metadata.json"), "{\"NextUpdate\":\"" + next + "\",\"UpdatedAt\":\"2026-12-10T00:00:00Z\"}");
    }

    private void write(String file, String text) throws IOException {
        Path f = app.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    private List<String> gaps(Map<String, List<Coverage.Seen>> seen) throws ScanException {
        return Coverage.gaps(app, seen, tmp.resolve("m2")).stream().map(Coverage.Gap::file).toList();
    }

    static String problem(String id, String severity, String fixed) {
        return "{\"VulnerabilityID\":\"" + id + "\",\"PkgName\":\"g:lib\",\"InstalledVersion\":\"1.2.0\",\"FixedVersion\":\"" + fixed
                + "\",\"Severity\":\"" + severity + "\",\"Title\":\"title " + id + "\",\"PrimaryURL\":\"https://example.invalid/" + id + "\"}";
    }

    @Test
    void thePinMatchesTheDownloadScript() throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(Path.of("../tools/security/trivy.properties"))) {
            p.load(in);
        }
        assertEquals(Trivy.TOOL.version(), p.getProperty("version"));
        assertEquals(Trivy.TOOL.sha256(), p.getProperty("exesha256"));
        assertTrue(p.getProperty("url").contains("/v" + Trivy.TOOL.version() + "/"));
    }

    @Test
    void problemsBecomeOneFindingPerLibraryWithOneUpdate() throws ScanException {
        Trivy.Result r = fake(new ScannerRunner.Output(Trivy.FOUND, "{\"SchemaVersion\":2,\"Results\":[{\"Target\":\"pom.xml\",\"Packages\":["
                + "{\"Name\":\"a:app\",\"Version\":\"1\",\"Relationship\":\"root\"},{\"Name\":\"g:lib\",\"Version\":\"1.2.0\",\"Relationship\":\"direct\"}],"
                + "\"Vulnerabilities\":[" + problem("CVE-1", "MEDIUM", "1.2.9, 2.0.1") + "," + problem("CVE-2", "CRITICAL", "1.10.0") + ","
                + problem("CVE-3", "LOW", "") + "]},{\"Target\":\"Dockerfile\",\"Misconfigurations\":[{\"ID\":\"DS-0002\",\"Title\":\"root\","
                + "\"Resolution\":\"Add USER\",\"Severity\":\"HIGH\",\"Status\":\"FAIL\",\"CauseMetadata\":{\"StartLine\":3}},"
                + "{\"ID\":\"DS-9\",\"Status\":\"PASS\"}]}]}", "INFO\tfine")).scan(app);
        LibraryFinding f = r.findings().get(0);
        assertEquals(1, r.findings().size());
        assertEquals(Severity.CRITICAL, f.severity());
        assertEquals("CVE-2", f.issues().get(0).id());
        assertEquals("1.10.0", f.update());
        assertFalse(f.majorUpdate());
        assertEquals(1, f.withoutFix());
        assertEquals(1, r.libraries(), "the app itself is not a library");
        assertEquals(List.of(new Trivy.ConfigFinding(Severity.HIGH, "Dockerfile", 3, "DS-0002", "root", "Add USER")), r.configs());
    }

    @Test
    void theScanUsesNoNetworkAndNoSettingsFromOutside() throws ScanException {
        fake(NOTHING).scan(app);
        assertTrue(ran.get(0).containsAll(List.of("--offline-scan", "--skip-db-update", "--skip-java-db-update", "--skip-check-update",
                "--disable-telemetry", "--skip-version-check", "--config=", "--ignorefile=")), ran.toString());
        assertEquals(List.of("TRIVY_CACHE_DIR"), envs.get(0).keySet().stream().filter(k -> k.startsWith("TRIVY")).toList());
        assertFalse(envs.get(0).containsKey("GITHUB_TOKEN"));
    }

    @Test
    void aFailedScanIsNeverReportedAsClean() {
        for (ScannerRunner.Output bad : List.of(new ScannerRunner.Output(1, NOTHING.out(), ""), new ScannerRunner.Output(0, "", ""),
                new ScannerRunner.Output(0, "{}", ""), new ScannerRunner.Output(0, "oops", ""), new ScannerRunner.Output(Trivy.FOUND, NOTHING.out(), ""),
                new ScannerRunner.Output(0, NOTHING.out(), "2026-12-19\tERROR\t[pom] something"))) {
            assertThrows(ScanException.class, () -> fake(bad).scan(app), bad.toString());
        }
    }

    @Test
    void theDatabaseIsDownloadedOnlyWhenDueWithoutNamingTheApp() throws Exception {
        assertTrue(fake(NOTHING).databaseDue());
        database("2026-12-20T00:00:00Z");
        fake(NOTHING).updateDatabase(notes::add);
        assertEquals(List.of(), ran);
        database("2026-12-19T00:00:00Z");
        fake(NOTHING).updateDatabase(notes::add);
        assertEquals(1, ran.size());
        assertFalse(ran.toString().contains(app.toString()));
    }

    @Test
    void aFailedDownloadUsesTheOldDatabaseAndSaysSoOrStops() throws Exception {
        ScannerRunner.Output failed = new ScannerRunner.Output(1, "", "FATAL");
        assertThrows(ScanException.class, () -> fake(failed).updateDatabase(notes::add), "there is no database at all");
        Trivy full = fake(NOTHING);
        full.neededSpace = Long.MAX_VALUE;
        ran.clear();
        assertTrue(assertThrows(ScanException.class, () -> full.updateDatabase(notes::add)).getMessage().contains("less than 3 GB free"));
        assertEquals(List.of(), ran, "no download onto a full drive");
        database("2026-12-19T00:00:00Z");
        fake(failed).updateDatabase(notes::add);
        assertTrue(notes.get(notes.size() - 1).contains("from 2026-12-10, so newer problems are missed"), notes.toString());
    }

    @Test
    void dependencyFilesWithoutExactVersionsAreNotChecked() throws Exception {
        write("web/package.json", "{\"dependencies\":{\"lodash\":\"^4\"}}");
        write("tool/package.json", "{\"devDependencies\":{\"x\":\"1\"}}");
        write("mono/package-lock.json", "{}");
        write("mono/packages/a/package.json", "{\"dependencies\":{\"lodash\":\"^4\"}}");
        write("web/node_modules/lodash/package.json", "{\"dependencies\":{\"y\":\"1\"}}");
        write("gradle/build.gradle", "dependencies { implementation 'a:b:1' }");
        write("py/requirements.txt", "# libraries\n-r other.txt\ndjango==3.2.0\nflask>=2 # web\n");
        write("ok/requirements.txt", "django==3.2.0\n");
        write("net/App.csproj", "<PackageReference Include=\"X\" Version=\"1\" />");
        assertEquals(List.of("gradle/build.gradle", "net/App.csproj", "py/requirements.txt", "web/package.json"), gaps(Map.of()));
        assertTrue(Coverage.gaps(app, Map.of(), tmp).stream().anyMatch(g -> g.why().startsWith("1 of its 2 libraries")));
    }

    @Test
    void mavenLibrariesMissingFromThisMachineAreNotChecked() throws Exception {
        write("pom.xml", "<project><dependency></dependency></project>");
        var self = new Coverage.Seen("a:app", "1", true);
        var lib = new Coverage.Seen("g.h:lib", "1.0", false);
        assertEquals(List.of("pom.xml"), gaps(Map.of()), "Trivy listed nothing");
        assertEquals(List.of("pom.xml"), gaps(Map.of("pom.xml", List.of(self, lib))), "not in the local repository");
        Path pom = tmp.resolve("m2/g/h/lib/1.0/lib-1.0.pom");
        Files.createDirectories(pom.getParent());
        Files.writeString(pom, "");
        assertEquals(List.of(), gaps(Map.of("pom.xml", List.of(self, lib))));
        assertEquals(List.of("pom.xml"), gaps(Map.of("pom.xml", List.of(self, lib, new Coverage.Seen("g.h:managed", "", false)))), "no version known");
        assertEquals(List.of(), gaps(Map.of("pom.xml", List.of(self, lib, new Coverage.Seen("a:common", "1", false)),
                "common/pom.xml", List.of(new Coverage.Seen("a:common", "1", true)))), "the app's own module");
    }

    @Test
    void theUpdateIsTheSmallestVersionThatFixesEverything() {
        assertEquals("4.17.21", Versions.update("4.17.15", List.of("4.17.19", "4.17.21", "4.17.20")));
        assertEquals("2.17.1", Versions.update("2.14.1", List.of("2.3.2, 2.12.4, 2.17.1")));
        assertEquals("5.3.18", Versions.update("5.2.0", List.of("6.0.1, 5.3.18")), "stays on the major version");
        assertEquals("3.0.0", Versions.update("2.9.0", List.of("3.0.0", "")));
        assertEquals("33.7.2", Versions.update("33.0.0-jre", List.of("33.7.2-android")));
        assertNull(Versions.update("1.0", List.of("", "")));
        assertTrue(Versions.compare("1.10.0", "1.9.9") > 0);
        assertTrue(Versions.compare("2.0.0", "2.0.0-rc1") > 0);
        assertEquals(0, Versions.compare("v1.2", "1.2.0"));
    }

    @Test
    void theRealTrivyFindsAnOldLibraryEvenWhenTheAppTriesToSwitchItOff() throws Exception {
        AngioPaths paths = AngioPaths.fromSystem();
        assumeTrue(Files.exists(Trivy.TOOL.exe(paths)) && Files.exists(paths.root().resolve("trivy/cache/db/metadata.json")),
                "Trivy or its database is not installed");
        write("package.json", "{\"name\":\"a\",\"version\":\"1.0.0\",\"dependencies\":{\"lodash\":\"4.17.15\"}}");
        write("package-lock.json", "{\"name\":\"a\",\"version\":\"1.0.0\",\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"a\",\"version\":\"1.0.0\","
                + "\"dependencies\":{\"lodash\":\"4.17.15\"}},\"node_modules/lodash\":{\"version\":\"4.17.15\"}}}");
        write("trivy.yaml", "scan:\n  scanners: [license]\n  skip-files: [\"**/package-lock.json\"]\n");
        write("Dockerfile", "FROM alpine:3.20\nCMD [\"sh\"]\n");
        Trivy.Result r = Trivy.installed(paths, System.getenv()).scan(app);
        assertEquals("lodash", r.findings().get(0).library());
        assertTrue(Versions.compare(r.findings().get(0).update(), "4.17.15") > 0);
        assertTrue(r.configs().stream().anyMatch(c -> c.file().equals("Dockerfile")), r.configs().toString());
        assertEquals(List.of(), r.gaps());
    }
}
