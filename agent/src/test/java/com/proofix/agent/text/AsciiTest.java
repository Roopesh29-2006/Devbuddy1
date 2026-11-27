package com.proofix.agent.text;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.report.Report;
import com.proofix.agent.report.ReportRenderer;
import com.proofix.agent.verdict.Verdict;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Everything DevBuddy prints is plain ASCII (Windows PowerShell 5.1 shows other characters as "?"). */
class AsciiTest {

    static boolean isAscii(String s) {
        return s.chars().allMatch(c -> c < 128);
    }

    @Test
    void theAgentsOwnCodeHasNoNonAsciiCharacterAtAll() throws IOException {
        Path main = Path.of("src/main");
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = Files.walk(main)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (!isAscii(lines.get(i))) bad.add(main.relativize(f) + ":" + (i + 1));
                }
            }
        }
        assertEquals(List.of(), bad, "use \\u escapes for characters the code must recognise in input");
    }

    @Test
    void typographicCharactersGetTheirPlainSpelling() {
        assertEquals("Not yet tested - no run", ForPeople.ascii("Not yet tested \u2014 no run"));
        assertEquals("a - b", ForPeople.ascii("a\u2014b"));
        assertEquals("10-20 users", ForPeople.ascii("10\u201320 users"));
        assertEquals("Testing...", ForPeople.ascii("Testing\u2026"));
        assertEquals("2.5x faster", ForPeople.ascii("2.5\u00d7 faster"));
        assertEquals("don't \"wait\"", ForPeople.ascii("don\u2019t \u201cwait\u201d"));
        assertEquals("Cafe resume", ForPeople.ascii("Caf\u00e9 r\u00e9sum\u00e9"));
        assertEquals(">= 50% -> ok", ForPeople.ascii("\u2265 50% \u2192 ok"));
        assertEquals("? and ?", ForPeople.ascii("\u4e2d and \ud83d\ude00"));
        assertEquals("plain", ForPeople.ascii("plain"));
    }

    @Test
    void theConsoleStreamPrintsOnlyAscii() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        AsciiPrintStream out = new AsciiPrintStream(bytes);
        out.println("DevBuddy> the wait fell \u2014 a lot\u2026");
        out.print("x \u00d7 ");
        out.print((Object) "\u2019");
        out.printf("%s%n", "\u201cq\u201d");
        out.append("\u2013").append('\u2014');
        out.flush();
        String text = bytes.toString(StandardCharsets.US_ASCII);
        assertEquals("DevBuddy> the wait fell - a lot..." + System.lineSeparator() + "x x '\"q\"" + System.lineSeparator()
                + "- - ", text);
        for (byte b : bytes.toByteArray()) assertTrue(b >= 0, "non-ASCII byte " + b);
    }

    @Test
    void theRenderersOwnStringsAreAscii() {
        Report.Claim c = new Report.Claim("Some text.", List.of(new Report.Ref("r1", "avgMs", null, 420.0)), "measured");
        Report problem = new Report(1, Report.PROBLEM, "POST /x", c, c, List.of(c), c, List.of(), null, List.of(),
                List.of("one page"), List.of(), List.of("unknown"));
        Report healthy = new Report(1, Report.HEALTHY, "POST /x", null, null, List.of(c), null, List.of(), c, List.of(c),
                List.of("one page"), List.of(c), List.of());
        for (Report r : List.of(problem, healthy, problem.withRemoved(java.util.Set.of("rootCause")))) {
            String text = ReportRenderer.render(r, new ReportRenderer.Context("a verdict", true, List.of("x is not saved"), true));
            assertTrue(isAscii(text), text);
        }
        assertTrue(isAscii(ReportRenderer.NOT_YET_TESTED));
        assertTrue(isAscii(ReportRenderer.NOT_ESTABLISHED));
        List<Map<String, Object>> levels = List.of(Map.of("users", 10, "requests", 100, "p95Ms", 1137.4, "errorShare", 0.5,
                "rateLimited", 0));
        assertTrue(isAscii(Verdict.line(levels, 1000)));
        assertTrue(isAscii(new Approver.Proposal("POST /x", List.of(10, 25), 30, Duration.ofSeconds(80)).question()));
    }
}
