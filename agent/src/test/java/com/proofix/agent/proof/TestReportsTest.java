package com.proofix.agent.proof;

import com.proofix.agent.proof.JUnitReports.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Per-test results of pytest, Django and go test; every other command stays as the person wrote it. */
class TestReportsTest {

    @TempDir
    Path dir;

    private List<String> words(String... w) throws Exception {
        return TestReports.of(List.of(w), dir.resolve("t.log")).words();
    }

    @Test
    void onlyKnownToolsGetAReport() throws Exception {
        assertEquals(List.of("mvnw.cmd", "test"), words("mvnw.cmd", "test"));
        assertEquals(List.of("npm", "test"), words("npm", "test"));
        assertEquals(List.of("go", "vet"), words("go", "vet"));
        assertEquals(List.of("go", "test", "-json", "-count=1", "./..."), words("go", "test", "./..."));
        assertEquals(List.of("go", "test", "-json", "-count=2", "./..."), words("go", "test", "-count=2", "./..."));
        assertTrue(words("C:\\a b\\.venv\\Scripts\\python.exe", "-m", "pytest", "-q").get(4).startsWith("--junitxml="));
        assertEquals(3, words("pytest", "--junitxml=mine.xml", "x").size(), "the person's own report file stays");
        List<String> django = words("python", "manage.py", "test", "shop");
        assertTrue(django.get(1).endsWith("devbuddy_django_tests.py"), django.toString());
        assertEquals(List.of("manage.py", "test", "shop"), django.subList(3, 6));
    }

    @Test
    void goResultsComeFromThisRunOnly() throws Exception {
        Path log = dir.resolve("go.log");
        Files.writeString(log, "{\"Action\":\"pass\",\"Package\":\"shop\",\"Test\":\"TestOld\"}\n");
        TestReports r = TestReports.of(List.of("go", "test", "./..."), log);
        assertNull(r.read(), "nothing from this run yet");
        Files.writeString(log, Files.readString(log) + """
                {"Action":"run","Package":"shop","Test":"TestA"}
                {"Action":"output","Package":"shop","Test":"TestA","Output":"x"}
                {"id": 7}
                {not json
                {"Action":"pass","Package":"shop","Test":"TestA"}
                {"Action":"fail","Package":"shop","Test":"TestB"}
                {"Action":"skip","Package":"shop","Test":"TestC"}
                {"Action":"fail","Package":"shop"}
                """);
        assertEquals(Map.of("shop#TestA", Status.PASSED, "shop#TestB", Status.FAILED, "shop#TestC", Status.SKIPPED), r.read());
    }

    /** The script runs manage.py unchanged: same exit code, one result per test, errors and failed subtests included. */
    @Test
    void djangoResultsAreReadPerTest() throws Exception {
        Path python = python();
        Files.writeString(dir.resolve("manage.py"), """
                import sys, unittest
                class T(unittest.TestCase):
                    def test_ok(self): print("test_x ... ok")
                    def test_bad(self): self.assertEqual(1, 2)
                    def test_error(self): raise ValueError("<&>")
                    @unittest.skip("later")
                    def test_skip(self): pass
                    def test_sub(self):
                        for i in range(3):
                            with self.subTest(i=i): self.assertNotEqual(i, 1)
                if __name__ == "__main__":
                    assert sys.argv == ["manage.py", "test"], sys.argv
                    unittest.main(argv=["x"])
                """);
        TestCommand.Result r = new TestCommand(List.of(python.toString(), "manage.py", "test"), Duration.ofSeconds(60), System.getenv(), Clock.systemUTC())
                .run(dir, dir, dir.resolve("logs").resolve("t.log"));
        assertEquals(1, r.exitCode());
        assertEquals(Map.of("__main__.T#test_ok", Status.PASSED, "__main__.T#test_bad", Status.FAILED, "__main__.T#test_error", Status.FAILED,
                "__main__.T#test_skip", Status.SKIPPED, "__main__.T#test_sub", Status.FAILED), r.tests());
    }

    /** Tests that never ran, and a test tool that fails the same way on both copies, prove nothing. */
    @Test
    void onlyAPassedTestCountsAsTested() {
        assertFalse(new TestCommand.Result(true, false, 0, Map.of(), Duration.ZERO, null).somePassed());
        assertFalse(new TestCommand.Result(true, false, 1, null, Duration.ZERO, null).somePassed());
        assertTrue(new TestCommand.Result(true, false, 0, null, Duration.ZERO, null).somePassed());
        List<Map<?, ?>> slow = List.of(Map.of("users", 5, "requests", 100, "rateLimited", 0, "errors", 0, "errorShare", 0.0, "p95Ms", 400.0));
        List<Map<?, ?>> fast = List.of(Map.of("users", 5, "requests", 100, "rateLimited", 0, "errors", 0, "errorShare", 0.0, "p95Ms", 40.0));
        TestCommand.Result broken = new TestCommand.Result(true, false, 1, null, Duration.ZERO, null);
        ProofVerdict.Result v = ProofVerdict.decide(new ProofVerdict.Input("branch x", "GET /a", 1000, slow, fast, broken, broken, Duration.ofSeconds(9),
                new AnswerCheck.Diff(true, "same status, fields and values", List.of(), List.of())));
        assertEquals(ProofVerdict.Kind.IMPROVED, v.kind());
        assertTrue(v.lines().get(0).contains("No test passed, so not proven."), v.lines().toString());
    }

    static Path python() throws Exception {
        for (String name : List.of("python", "python3")) {
            try {
                Process p = new ProcessBuilder(name, "-c", "import sys; print(sys.executable)").start();
                String out = new String(p.getInputStream().readAllBytes()).strip();
                if (p.waitFor() == 0 && !out.isEmpty()) return Path.of(out);
            } catch (java.io.IOException e) {
                // the next name
            }
        }
        assumeTrue(false, "needs Python");
        return null;
    }
}
