package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppController;
import com.proofix.agent.app.RealAppLauncher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An app started with Docker: ending "docker run" leaves its container running, so DevBuddy stops that one too. Docker is a stand-in: it needs no Docker. */
class DockerStopTest {

    private static final String OURS = "a".repeat(64);
    private static final String OTHER = "b".repeat(64);
    /** docker run: answers at its port and stays; docker ps: what the test wrote; docker stop: noted. */
    private static final String DOCKER = """
            import java.nio.file.*;
            public class Docker {
                public static void main(String[] a) throws Exception {
                    Path dir = Path.of(a[0]);
                    if (a[1].equals("ps")) System.out.print(Files.readString(dir.resolve("ps.txt")));
                    else if (a[1].equals("stop")) Files.writeString(dir.resolve("stopped.txt"), a[a.length - 1] + "\\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    else {
                        var s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", Integer.parseInt(a[2])), 0);
                        s.createContext("/", x -> { x.sendResponseHeaders(200, 2); x.getResponseBody().write("ok".getBytes()); x.close(); });
                        s.start();
                    }
                }
            }
            """;

    @TempDir
    Path dir;
    private Path docker;
    private int port;
    private PolyglotRepoService service;

    @BeforeEach
    void docker() throws Exception {
        Files.writeString(dir.resolve("Docker.java"), DOCKER);
        String java = ProcessHandle.current().info().command().orElse("java");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        docker = dir.resolve(windows ? "docker.cmd" : "docker");
        String call = "\"" + java + "\" \"" + dir.resolve("Docker.java") + "\" \"" + dir + "\" ";
        Files.writeString(docker, windows ? "@" + call + "%*\r\n" : "#!/bin/sh\nexec " + call + "\"$@\"\n");
        docker.toFile().setExecutable(true);
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Files.writeString(dir.resolve("ps.txt"), OTHER + "\t127.0.0.1:1->80/tcp\n" + OURS + "\t127.0.0.1:" + port + "->80/tcp\n");
        service = new PolyglotRepoService(dir.resolve("ws"));
    }

    @AfterEach
    void close() {
        service.close();
    }

    private PolyglotRepoService.RunningApp start() {
        return service.startApp(new PolyglotRepoService.StartAppRequest(dir, List.of(docker.toString(), "run", String.valueOf(port)), "http://127.0.0.1:" + port, "/", 60, Map.of()), null);
    }

    private String stopped() throws Exception {
        return Files.exists(dir.resolve("stopped.txt")) ? Files.readString(dir.resolve("stopped.txt")) : "";
    }

    @Test
    void theAppsContainerIsStoppedAndNoOther() throws Exception {
        PolyglotRepoService.RunningApp app = start();
        assertTrue(app.ready(), app.message());
        assertEquals("", stopped());
        Files.writeString(dir.resolve("ps.txt"), "c".repeat(64) + "\t127.0.0.1:" + port + "->80/tcp\n"); // one the person starts there later is not the app's
        assertTrue(service.stopApp());
        assertEquals(OURS + "\n", stopped());
        assertTrue(service.stopApp());
        assertEquals(OURS + "\n", stopped(), "once");
    }

    @Test
    void theNextDevBuddyStopsAContainerThatWasLeft() throws Exception {
        assertTrue(start().ready());
        Path notes = dir.resolve("ws").resolve("running");
        Path note;
        try (var all = Files.list(notes)) {
            note = all.findFirst().orElseThrow();
        }
        List<String> lines = new java.util.ArrayList<>(Files.readAllLines(note));
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("container ") && l.contains(OURS)), lines.toString());
        lines.set(0, "devbuddy 1 1");
        Files.write(note, lines);
        assertEquals(1, OwnApps.stopLeftovers(notes));
        assertEquals(OURS + "\n", stopped());
        assertFalse(Files.exists(note));
    }

    @Test
    void theSameForAppStart() throws Exception {
        AppController app = new AppController(new AppController.Config(List.of(docker.toString(), "run", String.valueOf(port)), "http://127.0.0.1:" + port + "/", null, Duration.ofSeconds(60), dir.resolve("app.log")),
                System.getenv(), new RealAppLauncher(), Clock.systemUTC(), d -> Thread.sleep(d.toMillis()), new PrintStream(OutputStream.nullOutputStream()));
        assertTrue(app.start(AppController.Start.PLAIN).ready());
        app.stop();
        assertEquals(OURS + "\n", stopped());
    }
}
