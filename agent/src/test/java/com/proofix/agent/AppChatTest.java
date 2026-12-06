package com.proofix.agent;

import com.proofix.agent.app.AppHost;
import com.proofix.agent.app.FakeApp;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A chat with --app-start: DevBuddy starts the (fake) app, waits until it is ready, and stops it at the end. */
class AppChatTest {

    @TempDir
    Path tmp;

    /** A start command with words that must never reach the chat file. */
    static final String COMMAND = "run-my-app --profile very-distinctive-start-words";

    private Path graph;
    private AngioPaths paths;
    private FakeClock clock;
    private FakeApp fake;
    private final List<Thread> hooks = new ArrayList<>();
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
        clock = new FakeClock();
        fake = new FakeApp();
    }

    @AfterEach
    void tearDown() {
        if (fake.running()) fake.current().stop(Duration.ZERO);
    }

    private int chat(ScriptedLlm model, String typed, String... extra) {
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        AppHost host = fake.host(Map.of("PATH", "/bin", "GOOGLE_API_KEY", ChatFlowTest.KEY), hooks);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader(typed)), ps, ps, clock, paths, name -> model, clock::advance,
                ScriptedExecutor.healthy(clock), Schedulers.computation(), host);
        List<String> args = new ArrayList<>(List.of("chat", "--graph", graph.toString(), "--base-url", fake.baseUrl()));
        args.addAll(List.of(extra));
        return ChatMain.run(args.toArray(String[]::new), env);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private List<Path> chatFiles() throws Exception {
        Path dir = paths.root().resolve("chats");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".json")).toList();
        }
    }

    @Test
    void theAppIsStartedReadyAndStoppedWithTheChatAndItsCommandIsNeverSaved() throws Exception {
        int code = chat(new ScriptedLlm().reply("Hello."), "hi\n\n", "--app-start", COMMAND, "--app-ready-log", "demo data:");
        assertEquals(ChatMain.OK, code, output());
        String o = output();
        assertTrue(o.contains(ChatMain.APP_NOTICE + "\nStarting your app...\nYour app is ready (0 s).\n"), o);
        assertTrue(o.contains("DevBuddy> Hello."), o);
        assertTrue(o.endsWith("Chat saved: " + chatFiles().get(0).getFileName().toString().replace(".json", "")
                + " (reopen with chat --resume " + chatFiles().get(0).getFileName().toString().replace(".json", "") + ")\n"
                + "Stopped your app.\n"), o);
        assertFalse(fake.running(), "stopped at the end of the chat");
        assertEquals(List.of("run-my-app", "--profile", "very-distinctive-start-words"), fake.last().words());
        assertFalse(fake.last().env().containsKey("GOOGLE_API_KEY"), "the app never gets the key");
        assertEquals(List.of(), hooks, "the Ctrl+C hook was registered and removed again");
        assertFalse(o.contains("very-distinctive-start-words"), "never printed");

        String saved = Files.readString(chatFiles().get(0));
        assertFalse(saved.contains("very-distinctive-start-words"), saved);
        assertFalse(saved.contains("run-my-app"), saved);
        assertTrue(saved.contains("\"text\" : \"" + ChatMain.APP_COMMAND_SAVED + "\""), saved);
        assertTrue(Files.isRegularFile(paths.root().resolve("apps").resolve(chatFiles().get(0).getFileName().toString()
                .replace(".json", "-app.log"))), "the app's output goes to a log under the DevBuddy data folder");
    }

    @Test
    void ctrlCRunsTheHookWhichStopsTheAppOnce() throws Exception {
        // Ctrl+C while the chat waits for input: the JVM runs the hook; here the reader runs it, then input ends
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        BufferedReader ctrlC = new BufferedReader(new StringReader("")) {
            @Override
            public String readLine() {
                assertTrue(fake.running(), "the app runs while the chat waits");
                new ArrayList<>(hooks).forEach(Thread::run);
                return null;
            }
        };
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get, ctrlC, ps, ps,
                clock, paths, name -> new ScriptedLlm(), clock::advance, ScriptedExecutor.healthy(clock), Schedulers.computation(),
                fake.host(Map.of(), hooks));
        ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--app-start", COMMAND}, env);
        assertFalse(fake.running());
        assertEquals(1, output().split("Stopped your app\\.", -1).length - 1, "said once: " + output());
        assertEquals(1, fake.stops);
    }

    @Test
    void aBusyPortStopsBeforeAnythingIsStartedOrSaved() throws Exception {
        try (var s = new java.net.ServerSocket(fake.port, 1, java.net.InetAddress.getLoopbackAddress())) {
            int code = chat(new ScriptedLlm(), "hi\n\n", "--app-start", COMMAND);
            assertEquals(ChatMain.APP_ERROR, code);
        }
        assertTrue(output().contains("chat: the port of 127.0.0.1:" + fake.port + " is already in use; stop that process first"),
                output());
        assertEquals(0, fake.starts.size());
        assertEquals(List.of(), chatFiles(), "no chat was created");
    }

    @Test
    void anAppThatDoesNotStartEndsTheChatWithItsReason() throws Exception {
        fake.exitsAtStart = n -> true;
        int code = chat(new ScriptedLlm(), "hi\n\n", "--app-start", COMMAND);
        assertEquals(ChatMain.APP_ERROR, code);
        assertTrue(output().contains("Your app did not start: the app exited while starting. Its output is in the log "), output());
        assertEquals(List.of(), hooks);
        String saved = Files.readString(chatFiles().get(0));
        assertTrue(saved.contains("Your app did not start: the app exited while starting. Its output is in the log [path removed]\""), saved);
    }

    @Test
    void aPoolSizePlaceholderGetsTheCurrentValueForTheNormalStart() throws Exception {
        assertEquals(ChatMain.OK, chat(new ScriptedLlm().reply("Hello."), "hi\n\n", "--app-start",
                "powershell -File start.ps1 -PoolSize {pool_size}"));
        assertEquals(List.of("powershell", "-File", "start.ps1", "-PoolSize", "10"), fake.last().words(), "the map's pool size");
    }

    @Test
    void anUnknownPlaceholderIsAStartError() throws Exception {
        assertEquals(ChatMain.APP_ERROR, chat(new ScriptedLlm(), "hi\n\n", "--app-start", "run {threads}"));
        assertTrue(output().contains("Your app did not start: the --app-start command has {threads}, which DevBuddy does not fill."),
                output());
    }

    @Test
    void withoutAppStartNothingIsStarted() throws Exception {
        assertEquals(ChatMain.OK, chat(new ScriptedLlm().reply("Hello."), "hi\n\n"));
        assertEquals(0, fake.starts.size());
        assertFalse(output().contains("Starting your app"), output());
    }

    @Test
    void theAppOptions() throws Exception {
        ChatOptions o = ChatOptions.parse(new String[] {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080",
                "--app-start", COMMAND, "--app-ready-path", "/health", "--app-ready-log", "demo data:", "--app-ready-timeout-s", "60"},
                k -> null);
        assertEquals(new ChatOptions.App(COMMAND, "/health", "demo data:", 60, true), o.app());
        assertFalse(o.app().toString().contains("distinctive"), "the record never prints the command");
        ChatOptions d = ChatOptions.parse(new String[] {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080",
                "--app-start", COMMAND}, k -> null);
        assertEquals(new ChatOptions.App(COMMAND, "/", null, 120), d.app());
        assertEquals(null, ChatOptions.parse(new String[] {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"},
                k -> null).app());
        for (String[] bad : List.of(
                new String[] {"--app-ready-log", "x"},
                new String[] {"--app-start", COMMAND, "--app-ready-path", "health"},
                new String[] {"--app-start", COMMAND, "--app-ready-timeout-s", "4"},
                new String[] {"--app-start", COMMAND, "--app-ready-timeout-s", "601"},
                new String[] {"--app-start", " "})) {
            List<String> args = new ArrayList<>(List.of("chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"));
            args.addAll(List.of(bad));
            try {
                ChatOptions.parse(args.toArray(String[]::new), k -> null);
                throw new AssertionError("accepted " + args);
            } catch (ChatOptions.UsageException expected) {
                assertFalse(expected.getMessage().contains("distinctive"));
            }
        }
    }
}
