package com.proofix.agent.polyglot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An app that outlived its DevBuddy once answered for a new one that never started: the wrong program was tested. */
class OwnAppsTest {

    @TempDir
    Path dir;
    final List<Process> started = new ArrayList<>();

    @AfterEach
    void stop() {
        started.forEach(p -> {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        });
    }

    /** A small web server, or with port 0 a program that only waits. */
    private List<String> program(int port, int waitMs) throws IOException {
        Path f = dir.resolve("Main.java");
        Files.writeString(f, """
                public class Main {
                    public static void main(String[] a) throws Exception {
                        Thread.sleep(Integer.parseInt(a[1]));
                        if (!a[0].equals("0")) {
                            var s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", Integer.parseInt(a[0])), 0);
                            s.createContext("/", x -> { x.sendResponseHeaders(200, -1); x.close(); });
                            s.start();
                        }
                        Thread.sleep(120_000);
                    }
                }
                """);
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), f.toString(), String.valueOf(port), String.valueOf(waitMs));
    }

    private Process run(List<String> words) throws IOException {
        Process p = new ProcessBuilder(words).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        started.add(p);
        return p;
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void anotherProgramsAnswerIsNotTheApps() throws Exception {
        int port = freePort();
        run(program(port, 4000)); // like the leftover: the port is still free when the new app starts
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("ws"))) {
            PolyglotRepoService.RunningApp app = service.startApp(new PolyglotRepoService.StartAppRequest(dir, program(0, 0), "http://127.0.0.1:" + port, "/", 30, Map.of()), null);
            assertFalse(app.ready(), app.message());
            assertTrue(app.message().contains("isn't the app DevBuddy just started"), app.message());
            assertTrue(service.activeApp().isEmpty());
        }
        int own = freePort();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("ws"))) {
            PolyglotRepoService.RunningApp app = service.startApp(new PolyglotRepoService.StartAppRequest(dir, program(own, 0), "http://127.0.0.1:" + own, "/", 30, Map.of()), null);
            assertTrue(app.ready(), app.message());
        }
    }

    @Test
    void anAppWhoseDevBuddyIsGoneIsStoppedAndNothingElse() throws Exception {
        Process left = run(program(0, 0));
        Process other = run(program(0, 0));
        Path notes = dir.resolve("running");
        OwnApps.note(notes, "x", left.toHandle());
        assertEquals(0, OwnApps.stopLeftovers(notes), "this DevBuddy still runs");
        assertTrue(left.isAlive());

        Path note = notes.resolve("app-x.txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(note));
        lines.set(0, "devbuddy 1 1");
        lines.add("app " + other.pid() + " 12345"); // an id the computer gave to another program since
        Files.write(note, lines);
        assertEquals(1, OwnApps.stopLeftovers(notes));
        assertTrue(left.waitFor(5, TimeUnit.SECONDS));
        assertTrue(other.isAlive(), "the start time doesn't match, so it is not DevBuddy's");
        assertFalse(Files.exists(note));
    }

    @Test
    void netstatIsReadInEveryLanguage() {
        assertEquals(12, OwnApps.listener("  TCP    0.0.0.0:8080   0.0.0.0:0   ABHÖREN   12", 8080));
        assertEquals(12, OwnApps.listener("  TCP    [::]:8080   [::]:0   LISTENING   12", 8080));
        assertEquals(-1, OwnApps.listener("  TCP    127.0.0.1:8080   127.0.0.1:5000   ESTABLISHED   12", 8080));
        assertEquals(-1, OwnApps.listener("  TCP    0.0.0.0:18080   0.0.0.0:0   LISTENING   12", 8080));
        assertNull(OwnApps.stranger(-1, ProcessHandle.current()));
    }
}
