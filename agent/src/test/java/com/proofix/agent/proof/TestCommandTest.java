package com.proofix.agent.proof;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The person's test command: filtered environment, its folder, the time limit, and the JUnit reports. */
class TestCommandTest {

    @TempDir
    Path tmp;

    /** Prints its environment variable names and folder, then exits with the code given. */
    public static final class EnvAndExit {
        public static void main(String[] args) {
            new TreeMap<>(System.getenv()).keySet().forEach(System.out::println);
            System.out.println("here " + Path.of("").toAbsolutePath());
            System.exit(Integer.parseInt(args[0]));
        }
    }

    /** Starts a child that waits, prints that child's pid, then waits for it (a build tool's forked JVM). */
    public static final class Forks {
        public static void main(String[] args) throws Exception {
            Process p = new ProcessBuilder(java(), "-cp", args[0], Waits.class.getName()).start();
            System.out.println("child " + p.pid());
            System.out.flush();
            p.waitFor();
        }
    }

    public static final class Waits {
        public static void main(String[] args) throws Exception {
            Thread.currentThread().join();
        }
    }

    static String java() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    static String classes() {
        return Path.of("target", "test-classes").toAbsolutePath().toString();
    }

    private static TestCommand command(Duration limit, Map<String, String> env, String... words) {
        return new TestCommand(List.of(words), limit, env, Clock.systemUTC());
    }

    @Test
    void theCommandRunsInTheCopyWithTheFilteredEnvironment() throws Exception {
        Map<String, String> env = new TreeMap<>(System.getenv());
        env.put("GOOGLE_API_KEY", "x");
        env.put("MY_DB_PASSWORD", "x");
        env.put("CI_TOKEN", "x");
        env.put("DEVBUDDY_TEST_PLAIN", "kept");
        Path copy = Files.createDirectories(tmp.resolve("copy"));
        Path log = tmp.resolve("logs").resolve("tests.log");
        TestCommand.Result r = command(Duration.ofSeconds(60), env, java(), "-cp", classes(), EnvAndExit.class.getName(), "0")
                .run(copy, copy, log);
        String out = Files.readString(log);
        assertTrue(r.finished());
        assertEquals(0, r.exitCode());
        assertTrue(out.contains("DEVBUDDY_TEST_PLAIN"), out);
        for (String hidden : List.of("GOOGLE_API_KEY", "MY_DB_PASSWORD", "CI_TOKEN")) assertFalse(out.contains(hidden), hidden);
        assertTrue(out.contains("here " + copy.toAbsolutePath()), out);
        assertNull(r.tests(), "no reports");
        assertEquals("passed (exit code 0, no test reports)", r.describe(Duration.ofSeconds(60)));
        TestCommand.Result failed = command(Duration.ofSeconds(60), env, java(), "-cp", classes(), EnvAndExit.class.getName(), "3")
                .run(copy, copy, log);
        assertEquals("failed (exit code 3, no test reports)", failed.describe(Duration.ofSeconds(60)));
    }

    @Test
    void theCommandIsStoppedAtItsTimeLimitWithEverythingItStarted() throws Exception {
        Path copy = Files.createDirectories(tmp.resolve("copy"));
        Path log = tmp.resolve("tests.log");
        TestCommand.Result r = command(Duration.ofSeconds(3), System.getenv(), java(), "-cp", classes(), Forks.class.getName(),
                classes()).run(copy, copy, log);
        assertTrue(r.timedOut());
        assertFalse(r.finished());
        assertEquals("did not finish in 3 s", r.describe(Duration.ofSeconds(3)));
        String out = Files.readString(log);
        long child = Long.parseLong(out.substring(out.indexOf("child ") + 6).strip().split("\\s+")[0]);
        assertFalse(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false), "the forked child is gone too");
    }

    @Test
    void aCommandThatCannotStartSaysSo() {
        TestCommand.Result r = command(Duration.ofSeconds(5), System.getenv(), "no-such-program-devbuddy-test")
                .run(tmp, tmp, tmp.resolve("t.log"));
        assertFalse(r.started());
        assertTrue(r.describe(Duration.ofSeconds(5)).startsWith("could not run (the --test-cmd command could not be run"));
    }

    static void report(Path file, String cases) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"s\">" + cases + "</testsuite>\n");
    }

    @Test
    void mavenAndGradleReportsGivePerTestResults() throws Exception {
        report(tmp.resolve("app/target/surefire-reports/TEST-a.ATest.xml"),
                "<testcase classname=\"a.ATest\" name=\"one\"/><testcase classname=\"a.ATest\" name=\"two\"><failure message=\"x\"/></testcase>"
                        + "<testcase classname=\"a.ATest\" name=\"three\"><skipped/></testcase>");
        report(tmp.resolve("lib/build/test-results/test/TEST-b.BTest.xml"),
                "<testcase classname=\"b.BTest\" name=\"four\"><system-out>ok</system-out></testcase>"
                        + "<testcase classname=\"b.BTest\" name=\"five\"><error type=\"E\"/></testcase>");
        report(tmp.resolve("app/target/failsafe-reports/TEST-c.CIT.xml"), "<testcase classname=\"c.CIT\" name=\"six\"/>");
        report(tmp.resolve("app/target/other/TEST-d.DTest.xml"), "<testcase classname=\"d.DTest\" name=\"ignored\"/>");
        report(tmp.resolve("app/target/surefire-reports/a.ATest.xml"), "<testcase classname=\"e\" name=\"ignored\"/>");
        Map<String, JUnitReports.Status> t = JUnitReports.read(tmp);
        assertEquals(Map.of("a.ATest#one", JUnitReports.Status.PASSED, "a.ATest#two", JUnitReports.Status.FAILED,
                "a.ATest#three", JUnitReports.Status.SKIPPED, "b.BTest#four", JUnitReports.Status.PASSED,
                "b.BTest#five", JUnitReports.Status.FAILED, "c.CIT#six", JUnitReports.Status.PASSED), t);
        TestCommand.Result r = new TestCommand.Result(true, false, 1, t, Duration.ofSeconds(4), null);
        assertEquals("3 passed, 2 failed, 1 skipped", r.describe(Duration.ofSeconds(60)));
    }

    @Test
    void aReportWithADoctypeIsNotRead() throws Exception {
        Path secret = Files.writeString(tmp.resolve("secret.txt"), "do-not-read");
        Path f = tmp.resolve("target/surefire-reports/TEST-x.xml");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "<?xml version=\"1.0\"?><!DOCTYPE t [<!ENTITY s SYSTEM \"" + secret.toUri() + "\">]>"
                + "<testsuite><testcase classname=\"&s;\" name=\"n\"/></testsuite>");
        report(tmp.resolve("target/surefire-reports/TEST-ok.xml"), "<testcase classname=\"ok.OkTest\" name=\"n\"/>");
        assertEquals(Map.of("ok.OkTest#n", JUnitReports.Status.PASSED), JUnitReports.read(tmp));
        assertNull(JUnitReports.read(tmp.resolve("nothing-here")));
    }
}
