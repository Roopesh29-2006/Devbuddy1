package com.proofix.agent.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The real launcher with tiny Java child processes (no real app): environment, output, tree stop. */
class RealAppLauncherTest {

    @TempDir
    Path tmp;

    /** Prints its environment variable names, one per line, then exits. */
    public static final class EnvNames {
        public static void main(String[] args) {
            new TreeMap<>(System.getenv()).keySet().forEach(System.out::println);
        }
    }

    /** Starts a child that waits, prints that child's pid, then waits for it. */
    public static final class Parent {
        public static void main(String[] args) throws Exception {
            Process p = new ProcessBuilder(java(), "-cp", args[0], Waits.class.getName()).inheritIO().start();
            System.out.println("child " + p.pid());
            System.out.flush();
            p.waitFor();
        }
    }

    /** Prints the folder it runs in, then exits. */
    public static final class Here {
        public static void main(String[] args) {
            System.out.println("here " + Path.of("").toAbsolutePath());
        }
    }

    /** Waits (until it is ended). */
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

    @Test
    void theChildGetsExactlyTheFilteredEnvironmentAndItsOutputGoesToTheLog() throws Exception {
        Map<String, String> inherited = new TreeMap<>(System.getenv());
        inherited.put("GOOGLE_API_KEY", "should-not-pass");
        inherited.put("DEVBUDDY_TEST_SECRET", "should-not-pass");
        Path log = tmp.resolve("apps").resolve("a.log");
        AppProcess p = new RealAppLauncher().start(List.of(java(), "-cp", classes(), EnvNames.class.getName()),
                AppEnv.forApp(inherited, Map.of("DEVBUDDY_TEST_POOL", "50")), log, null);
        assertTrue(p.stop(Duration.ofSeconds(30)), "it has no children: stop waits for it to exit by itself");
        List<String> names = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertTrue(names.contains("DEVBUDDY_TEST_POOL"), names.toString());
        assertFalse(names.contains("GOOGLE_API_KEY"), names.toString());
        assertFalse(names.contains("DEVBUDDY_TEST_SECRET"), names.toString());
        assertEquals(List.of(), names.stream().filter(AppEnv::hidden).toList());
    }

    @Test
    void stoppingEndsTheWholeTree() throws Exception {
        Path log = tmp.resolve("apps").resolve("b.log");
        AppProcess p = new RealAppLauncher().start(List.of(java(), "-cp", classes(), Parent.class.getName(), classes()),
                AppEnv.forApp(System.getenv(), Map.of()), log, null);
        long child = -1;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); // readiness-style polling with a timeout
        while (child < 0 && System.nanoTime() < deadline) {
            List<String> lines = Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : new ArrayList<>();
            for (String l : lines) if (l.startsWith("child ")) child = Long.parseLong(l.substring(6).strip());
            if (child < 0) Thread.onSpinWait();
        }
        assertTrue(child > 0, "the parent started its child");
        ProcessHandle grandchild = ProcessHandle.of(child).orElseThrow();
        assertTrue(p.stop(Duration.ofSeconds(10)));
        assertFalse(p.isAlive());
        assertTrue(grandchild.onExit().get(10, TimeUnit.SECONDS) != null);
        assertFalse(grandchild.isAlive(), "the innermost process was ended too");
    }

    @Test
    void theChildRunsInTheGivenFolder() throws Exception {
        Path log = tmp.resolve("here.log");
        Path dir = Files.createDirectories(tmp.resolve("copy"));
        AppProcess p = new RealAppLauncher().start(List.of(java(), "-cp", classes(), Here.class.getName()),
                AppEnv.forApp(System.getenv(), Map.of()), log, dir);
        assertTrue(p.stop(Duration.ofSeconds(30)));
        assertTrue(Files.readString(log).contains("here " + dir.toAbsolutePath()), Files.readString(log));
    }
}
