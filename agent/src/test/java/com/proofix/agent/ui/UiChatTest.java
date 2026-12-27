package com.proofix.agent.ui;


import com.proofix.agent.ChatMain;
import com.proofix.agent.ChatOptions;
import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.ScriptedLlm;
import com.proofix.agent.TestMap;
import com.proofix.agent.app.FakeApp;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code chat --ui}: the options, the one link line, the browser, and the token never on disk. */
class UiChatTest {

    @TempDir
    Path tmp;

    FakeApp fake;
    /** A made-up key: the scripted model never sends it anywhere. */
    static final String KEY = "devbuddy-test-key-not-real";

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    static ChatOptions parse(String... more) throws Exception {
        List<String> a = new ArrayList<>(List.of("chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"));
        a.addAll(List.of(more));
        return ChatOptions.parse(a.toArray(String[]::new), k -> null);
    }

    @Test
    void theUiOptions() throws Exception {
        assertEquals(new ChatOptions.Ui(0), parse("--ui").ui());
        assertEquals(new ChatOptions.Ui(18080), parse("--ui", "--ui-port", "18080").ui());
        assertEquals(null, parse().ui());
        assertEquals(new ChatOptions.Ui(0), parse("--ui", "--app-start", "run app", "--test-cmd", "t").ui(), "with every chat option");
        for (String[] bad : List.of(new String[] {"--ui-port", "18080"}, new String[] {"--ui", "--ui-port", "80"},
                new String[] {"--ui", "--ui-port", "70000"}, new String[] {"--ui", "--ui", "x"},
                new String[] {"--ui", "--prove", "fix/x", "--page", "POST /a", "--app-start", "run"})) {
            assertThrows(ChatOptions.UsageException.class, () -> parse(bad), String.join(" ", bad));
        }
        assertThrows(ChatOptions.UsageException.class, () -> ChatOptions.parse(new String[] {"chat", "--list", "--ui"}, k -> null));
        assertThrows(ChatOptions.UsageException.class, () -> ChatOptions.parse(new String[] {"chat", "--check", "--ui"}, k -> null));
    }

    @Test
    void theLinkIsPrintedOnceTheBrowserOpensItAndTheTokenIsNeverSaved() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        ScriptedLlm model = new ScriptedLlm().reply("Hello.");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        PageDriver page = new PageDriver();
        BufferedReader console = new BufferedReader(new java.io.Reader() {
            @Override
            public int read(char[] b, int off, int len) {
                throw new AssertionError("in page mode the console is never read");
            }

            @Override
            public void close() { }
        });
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", KEY)::get, console, ps, ps, clock, paths,
                name -> model, clock::advance, ScriptedExecutor.healthy(clock), Schedulers.computation(),
                fake.host(new HashMap<>(Map.of("PATH", "/bin")), new ArrayList<>()), null, tmp, page.browser());
        page.start(() -> ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--app-start",
                "run-app", "--ui"}, env));
        assertEquals(202, page.ask("hi").statusCode());
        assertEquals("Hello.", page.next("agent").get("text"));
        assertEquals(202, page.exitChat().statusCode());
        page.drain();
        int code = page.exitCode();
        String o = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(ChatMain.OK, code, o);
        String link = page.link().toString();
        assertTrue(o.contains("Working on your question...\nAnswered in the page.\n"), o);
        assertFalse(o.contains("Hello."), "the reply is in the page, not the terminal: " + o);
        assertTrue(link.matches("http://127\\.0\\.0\\.1:\\d+/#[A-Za-z0-9_-]{43}"), link);
        String token = link.substring(link.indexOf('#') + 1);
        assertTrue(o.contains("DevBuddy page: " + link + " (opened in your browser)\n"), o);
        assertEquals(1, o.split(java.util.regex.Pattern.quote(token), -1).length - 1, "the token is printed exactly once");
        try (Stream<Path> files = Files.walk(tmp.resolve("data"))) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                assertFalse(Files.readString(f).contains(token), "the token is not in " + tmp.relativize(f));
            }
        }
    }

    /** Seen on the page: "set GOOGLE_API_KEY" at the top, while the question said that Google's AI will be used. */
    @Test
    void theTopSaysWhetherTheAiIsUsed() {
        assertEquals("no AI: GOOGLE_API_KEY is not set", UiCommand.ai(name -> null));
        String with = UiCommand.ai(name -> name.equals("GOOGLE_API_KEY") ? "canary-key" : null);
        assertEquals("AI only for \"What could break my app?\": " + com.proofix.agent.Thresholds.DEFAULT_MODEL, with);
    }
}
