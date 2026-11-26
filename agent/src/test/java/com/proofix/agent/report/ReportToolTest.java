package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.proofix.agent.report.Reports.claim;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** submit_report: an unknown reference is sent back once; the second try is printed, marked unverified if still wrong. */
class ReportToolTest {

    @TempDir
    Path tmp;

    private ReportTool tool;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final List<String> printed = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tool = new ReportTool(new ReportValidator(TestMap.writeWithRun(tmp.resolve("map.rl"))),
                new PrintStream(out, true, StandardCharsets.UTF_8), (r, verified, text) -> printed.add(r.shape() + " " + verified));
    }

    private static Map<String, Object> withUnknownRef() {
        Map<String, Object> a = Reports.healthy();
        a.put("evidence", List.of(claim("Average 420 ms.", Map.of("runId", "20990101-000000-000000", "metric", "avgMs"))));
        return a;
    }

    @Test
    void aGoodReportIsPrintedVerified() {
        Map<String, Object> r = tool.invoke(Reports.problem());
        assertEquals(true, r.get("accepted"));
        assertEquals(true, r.get("verified"));
        assertEquals(List.of("problem true"), printed);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Problem found - POST /checkout"));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("UNVERIFIED"));
    }

    @Test
    void anUnknownReferenceIsSentBackOnceThenPrintedUnverified() {
        Map<String, Object> first = tool.invoke(withUnknownRef());
        assertEquals(false, first.get("accepted"));
        assertEquals(List.of("run 20990101-000000-000000 is not a saved run"), first.get("problems"));
        assertEquals(List.of(), printed, "nothing shown yet");
        assertEquals("", out.toString(StandardCharsets.UTF_8));

        Map<String, Object> second = tool.invoke(withUnknownRef());
        assertEquals(true, second.get("accepted"));
        assertEquals(false, second.get("verified"));
        assertEquals(List.of("healthy false"), printed);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains(
                "UNVERIFIED: some evidence references could not be found on the map or in the saved runs:\n"
                        + "  ! run 20990101-000000-000000 is not a saved run\n"), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aFixedSecondTryIsVerified() {
        tool.invoke(withUnknownRef());
        Map<String, Object> second = tool.invoke(Reports.healthy());
        assertEquals(true, second.get("verified"));
        assertEquals(List.of("healthy true"), printed);
    }

    @Test
    void eachNewReportGetsItsOwnRetry() {
        tool.invoke(withUnknownRef());
        tool.invoke(withUnknownRef());
        assertEquals(false, tool.invoke(withUnknownRef()).get("accepted"), "a new report after a printed one is sent back again");
    }
}
