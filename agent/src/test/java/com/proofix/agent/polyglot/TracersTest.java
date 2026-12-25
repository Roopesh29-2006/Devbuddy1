package com.proofix.agent.polyglot;

import com.proofix.agent.approval.Approver;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tracing packages: only after a yes, only in DevBuddy's folder, and a plain reason when it doesn't work. */
class TracersTest {

    @TempDir
    Path dir;

    private final List<List<String>> ran = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private String version = "3.11";
    private Tracers.Out installs = new Tracers.Out(0, "");

    private Tracers tracers() {
        return new Tracers(new AngioPaths(dir), (command, at, env, limit) -> {
            ran.add(command);
            assertTrue(at.startsWith(dir), "never run in the person's project");
            assertFalse(env.containsKey("MY_API_KEY"));
            return command.contains("install") || command.contains("ci") ? installs : new Tracers.Out(0, version);
        });
    }

    private Approver says(boolean yes) {
        return ask -> {
            asked.add(ask.question());
            return yes;
        };
    }

    private Tracers.Setup python(Approver approver) {
        return tracers().prepare(Tracers.PYTHON, List.of("python", "-m", "flask", "run"), "python",
                Map.of("PYTHONPATH", "mine", "MY_API_KEY", "canary"), approver, s -> { });
    }

    private List<String> tracerFolders(String language) throws IOException {
        Path p = dir.resolve("tracers").resolve(language);
        if (!Files.exists(p)) return List.of();
        try (Stream<Path> s = Files.list(p)) {
            return s.map(x -> x.getFileName().toString()).toList();
        }
    }

    @Test
    void javaIsTracedOnlyWithTheVerifiedAgent() throws Exception {
        Tracers.Setup none = tracers().prepare(Tracers.JAVA, List.of("mvnw.cmd", "spring-boot:run"), "", Map.of(), says(true), s -> { });
        assertFalse(none.on());
        assertTrue(none.why().contains("missing or failed its check") && Tracers.notTraced(none).equals(none.why()));
        Path jar = new AngioPaths(dir).agentJar();
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "not the agent");
        assertFalse(tracers().prepare(Tracers.JAVA, List.of("mvnw.cmd"), "", Map.of(), says(true), s -> { }).on(), "a swapped file never runs in the app");
        assertTrue(tracers().prepare(Tracers.JAVA, List.of("mvnw.cmd"), "", Map.of("JAVA_TOOL_OPTIONS", "-javaagent:mine.jar"), says(true), s -> { })
                .why().contains("leaves that alone"));
        assertEquals(List.of(), ran, "nothing was run or installed");
        assertEquals(List.of(), asked);
    }

    @Test
    void pythonPackagesAreInstalledOnceAfterAYes() throws Exception {
        Tracers.Setup s = python(says(true));
        assertTrue(s.on(), s.why());
        assertEquals(1, asked.size());
        assertTrue(asked.get(0).startsWith("Install DevBuddy's tracing packages for Python 3.11? 18 packages from pypi.org"), asked.get(0));
        assertTrue(asked.get(0).contains("opentelemetry-sdk 1.46.2") && asked.get(0).contains("wrapt 2.5.2"), "the whole list is shown");
        List<String> pip = ran.get(1);
        assertTrue(pip.containsAll(List.of("--require-hashes", "--no-deps", "--only-binary=:all:", "--target")), pip.toString());
        assertTrue(Path.of(pip.get(pip.indexOf("--target") + 1)).startsWith(dir.resolve("tracers")));
        assertTrue(s.env().get("PYTHONPATH").endsWith(File.pathSeparator + "mine"), "the app keeps its own");
        assertEquals("0.02", s.env().get("DEVBUDDY_TRACE_SAMPLE"), "the same share as for Java");
        assertEquals(new AngioPaths(dir).liveTraces().toString(), s.env().get("DEVBUDDY_TRACE_FILE"), "the file the Java agent writes");

        assertTrue(python(says(false)).on(), "installed: not asked again");
        assertEquals(1, asked.size());
        assertEquals(1, tracerFolders("python").size());
    }

    @Test
    void theConfiguredShareIsUsed() throws Exception {
        Path live = Files.createDirectories(new AngioPaths(dir).live());
        Files.writeString(live.resolve(LiveSettings.AGENT_SETTINGS), LiveSettings.agentSettingsJson(0.5));
        assertEquals("0.5", python(says(true)).env().get("DEVBUDDY_TRACE_SAMPLE"));
    }

    @Test
    void aNoOrNobodyToAskInstallsNothing() throws Exception {
        assertEquals("you said no to installing the tracing packages", python(says(false)).why());
        assertTrue(python(null).why().contains("are not installed"));
        assertEquals(List.of(), tracerFolders("python"));
        assertTrue(ran.stream().noneMatch(c -> c.contains("install")));
    }

    @Test
    void aFailedInstallLeavesNothingBehind() throws Exception {
        installs = new Tracers.Out(1, "ERROR: THESE PACKAGES DO NOT MATCH THE HASHES FROM THE REQUIREMENTS FILE");
        assertTrue(python(says(true)).why().contains("did not match its checksum"));
        installs = new Tracers.Out(1, "/x/python: No module named pip");
        assertTrue(python(says(true)).why().endsWith("the app's Python has no pip"));
        installs = new Tracers.Out(1, "strange");
        assertEquals("the tracing packages couldn't be installed", python(says(true)).why(), "never a guess");
        assertEquals(List.of(), tracerFolders("python"));
    }

    /** Environments made by uv have no pip: the Python they were made from installs the same files. */
    @Test
    void withoutPipTheBasePythonInstalls() {
        String base = dir.resolve("base/python.exe").toAbsolutePath().toString();
        Tracers t = new Tracers(new AngioPaths(dir), (command, at, env, limit) -> {
            ran.add(command);
            if (command.contains("install")) return command.get(0).equals(base) ? new Tracers.Out(0, "") : new Tracers.Out(1, "python: No module named pip");
            return new Tracers.Out(0, command.toString().contains("_base_executable") ? base + "\n" : version);
        });
        Tracers.Setup s = t.prepare(Tracers.PYTHON, List.of("python", "-m", "flask", "run"), "python", Map.of(), says(true), x -> { });
        assertTrue(s.on(), s.why());
        assertEquals(1, asked.size(), "asked once");
        List<String> pip = ran.get(ran.size() - 1);
        assertEquals(base, pip.get(0));
        assertTrue(pip.containsAll(List.of("--require-hashes", "--no-deps", "--only-binary=:all:", "--target")), "the same checks");
    }

    @Test
    void oldVersionsAreOnlyTimed() {
        version = "3.9";
        assertTrue(python(says(true)).why().contains("need Python 3.10 or newer"));
        version = "v16.20.1";
        assertTrue(tracers().prepare(Tracers.NODE, List.of("npm", "start"), null, Map.of(), says(true), s -> { }).why().contains("need Node"));
        assertEquals(List.of(), asked);
    }

    @Test
    void nodeUsesTheLockedPackages() throws Exception {
        version = "v22.19.0";
        Tracers.Setup s = tracers().prepare(Tracers.NODE, List.of("npm", "start"), null, Map.of("NODE_OPTIONS", "--max-old-space-size=512"),
                says(true), x -> { });
        assertTrue(s.on(), s.why());
        assertTrue(asked.get(0).contains("instrumentation-express 0.71.1") && asked.get(0).contains("instrumentation-pg 0.76.0") && asked.get(0).contains("mysql2"), asked.get(0));
        assertTrue(asked.get(0).contains("Node 22? 41 packages from registry.npmjs.org"), asked.get(0));
        assertTrue(ran.get(1).containsAll(List.of("ci", "--ignore-scripts")), ran.get(1).toString());
        String o = s.env().get("NODE_OPTIONS");
        assertTrue(o.startsWith("--max-old-space-size=512 --require \"") && o.endsWith("/register.cjs\"") && !o.contains("\\"), o);
    }

    @Test
    void aJavaStartKeepsItsEnvironment() {
        Map<String, String> env = Map.of("A", "b");
        assertSame(env, tracers().traced(List.of("java", "-jar", "app.jar"), env, says(true), asked::add));
        assertEquals(List.of(), asked);
        assertEquals(List.of(), ran);
        assertTrue(tracers().traced(List.of("python", "manage.py", "runserver"), env, says(true), s -> { }).containsKey("DEVBUDDY_TRACE_FILE"));
    }

    @Test
    void whatTheAppSaidIsPutInPlainWords() throws Exception {
        Path status = dir.resolve("s.txt");
        Tracers.Setup s = new Tracers.Setup(Map.of(), status, null);
        assertTrue(Tracers.notTraced(s).contains("didn't load DevBuddy's tracing"));
        Files.writeString(status, "ready\non flask\nunsupported sqlalchemy\nfailed redis TypeError\n");
        assertNull(Tracers.notTraced(s));
        assertEquals(List.of("sqlalchemy", "redis"), Tracers.untraced(s));
        Files.writeString(status, "own\n");
        assertTrue(Tracers.notTraced(s).contains("already traces itself"));
        Files.writeString(status, "failed setup ImportError\n");
        assertTrue(Tracers.notTraced(s).contains("didn't load in the app"));
    }

    @Test
    void theLanguageComesFromTheCommand() {
        assertEquals("python", Tracers.languageOf(List.of("C:/v/Scripts/python.exe", "manage.py")));
        assertEquals("node", Tracers.languageOf(List.of("npm.cmd", "start")));
        assertNull(Tracers.languageOf(List.of("java", "-jar", "x.jar")));
        assertNull(Tracers.languageOf(List.of("go", "run", ".")));
        assertEquals(List.of("py", "-3.12"), Tracers.python(List.of("py", "-3.12", "app.py"), "python"));
        assertEquals(List.of("python"), Tracers.python(List.of("flask", "run"), "python"));
    }

    @Test
    void aBigTraceFileIsEmptiedAndASmallOneKept() throws Exception {
        Path f = dir.resolve("t.jsonl");
        Files.writeString(f, "small");
        Tracers.trim(f);
        assertEquals(5, Files.size(f));
        try (java.io.RandomAccessFile big = new java.io.RandomAccessFile(f.toFile(), "rw")) {
            big.setLength(201L * 1024 * 1024);
        }
        Tracers.trim(f);
        assertEquals(0, Files.size(f));
    }
}
