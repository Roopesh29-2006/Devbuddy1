package com.proofix.agent;

import com.proofix.agent.chats.ChatStore;
import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.spi.SLF4JServiceProvider;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** chat --list in the person's time zone; the no-op logging provider is found (no SLF4J warning). */
class LocalTimeAndLoggingTest {

    @TempDir
    Path tmp;

    @Test
    void listShowsStartTimesInThePersonsTimeZone() throws Exception {
        Instant start = Instant.parse("2026-11-26T20:15:00Z");
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        ChatStore.Chat chat = new ChatStore(paths.root(), new FakeClock(start)).create("m", "map.rl", null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(k -> null, new BufferedReader(new StringReader("")), ps, ps,
                new FakeClock(start, ZoneId.of("Asia/Kolkata")), paths, name -> null, d -> { }, null);
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--list"}, env));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith(chat.id() + "  2026-11-27 01:45 (UTC+05:30)  0 tests  "),
                out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void localTimeFormatting() {
        assertEquals("2026-11-26 20:15 (UTC)", ChatMain.localTime("2026-11-26T20:15:00Z", ZoneOffset.UTC));
        assertEquals("2026-11-26 15:15 (UTC-05:00)", ChatMain.localTime("2026-11-26T20:15:00Z", ZoneId.of("America/New_York")));
        assertEquals("not a time", ChatMain.localTime("not a time", ZoneOffset.UTC), "a damaged value is shown as it is");
    }

    @Test
    void theNoOpLoggingProviderIsOnTheClassPath() {
        List<String> providers = ServiceLoader.load(SLF4JServiceProvider.class).stream().map(p -> p.type().getName()).toList();
        assertEquals(List.of("org.slf4j.nop.NOPServiceProvider"), providers);
    }
}
