package com.proofix.agent;

import com.proofix.agent.text.ForPeople;
import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The model's Markdown emphasis and code marks never reach the console; the saved chat keeps them. */
class MarkdownOnTheConsoleTest {

    @TempDir
    Path tmp;

    @Test
    void emphasisAndCodeMarksAreStripped() {
        assertEquals("Target: POST /checkout is slow.", ForPeople.plain("**Target:** `POST /checkout` is __slow__."));
        assertEquals("a ** b and 2 * 3", ForPeople.plain("a ** b and 2 * 3"), "unpaired marks and a times sign stay");
        assertEquals("snake__case_name stays", ForPeople.plain("snake__case_name stays"), "not inside a word");
        assertEquals("- one\n- two", ForPeople.plain("- one\n- two"), "lists stay");
        assertEquals(null, ForPeople.plain(null));
    }

    @Test
    void theConsoleHasNoMarksAndTheSavedChatIsUnchanged() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        String reply = "**Short answer:** the page `POST /checkout` is __not__ tested yet.";
        ScriptedLlm model = new ScriptedLlm().reply(reply);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Is checkout fast?\n\n")), ps, ps, clock, paths, name -> model, clock::advance,
                ScriptedExecutor.healthy(clock));
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url",
                "http://127.0.0.1:8080"}, env));
        String o = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(o.contains("DevBuddy> Short answer: the page POST /checkout is not tested yet.\n"), o);
        assertFalse(o.contains("**") || o.contains("`"), o);
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            String saved = Files.readString(s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow());
            assertTrue(saved.contains("\"text\" : \"**Short answer:** the page `POST /checkout` is __not__ tested yet.\""), saved);
        }
    }
}
