package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Database use per page from a rate test's traces; the rate-test agent config writes to a file only. */
class TracePerPageTest {

    static String server(String trace, String method, String route, long start, long ms) {
        String routeAttr = route == null ? "" : ",{\"key\":\"http.route\",\"value\":{\"stringValue\":\"" + route + "\"}}";
        return "{\"traceId\":\"" + trace + "\",\"kind\":2,\"startTimeUnixNano\":" + start + ",\"endTimeUnixNano\":" + (start + ms * 1_000_000)
                + ",\"attributes\":[{\"key\":\"http.request.method\",\"value\":{\"stringValue\":\"" + method + "\"}},"
                + "{\"key\":\"url.path\",\"value\":{\"stringValue\":\"/a/12345\"}}" + routeAttr + "]}";
    }

    static String db(String trace, long start, long ms) {
        return "{\"traceId\":\"" + trace + "\",\"kind\":3,\"startTimeUnixNano\":" + start + ",\"endTimeUnixNano\":" + (start + ms * 1_000_000)
                + ",\"attributes\":[{\"key\":\"db.system.name\",\"value\":{\"stringValue\":\"h2\"}},"
                + "{\"key\":\"db.query.text\",\"value\":{\"stringValue\":\"select secret from t\"}}]}";
    }

    static String line(List<String> spans) {
        return "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + String.join(",", spans) + "]}]}]}";
    }

    @Test
    void averagesDatabaseCallsAndTimePerPageWithTheMostCallsFirst(@TempDir Path dir) throws Exception {
        long t = 1_000_000_000_000L;
        List<String> a = new ArrayList<>();
        for (String tr : List.of("t1", "t2")) {
            a.add(server(tr, "GET", "/a/{id}", t, 20));
            for (int i = 0; i < 12; i++) a.add(db(tr, t, 1));
        }
        List<String> b = List.of(server("t3", "GET", "/b", t, 10), db("t3", t, 4),
                server("t4", "GET", null, t, 10), db("t4", t, 1),       // no route: never reported by its concrete path
                server("t5", "GET", "/b", t - 10, 10));                 // before the test: left out
        Path f = dir.resolve("traces.jsonl");
        Files.writeString(f, line(a) + "\nnot json\n" + line(b) + "\n");
        List<TraceFile.PageDb> pages = TraceFile.perPage(f, t);
        assertEquals(2, pages.size(), pages.toString());
        assertEquals("GET /a/{id}", pages.get(0).page());
        assertEquals(2, pages.get(0).traced());
        assertEquals(12.0, pages.get(0).dbCallsAvg(), 1e-9);
        assertEquals(12.0, pages.get(0).dbMsAvg(), 1e-9);
        assertEquals(20.0, pages.get(0).serverMsAvg(), 1e-9);
        assertEquals("GET /b", pages.get(1).page());
        assertEquals(1, pages.get(1).traced());
        assertEquals(4.0, pages.get(1).dbMsAvg(), 1e-9);
        assertFalse(pages.toString().contains("12345") || pages.toString().contains("secret"));
    }

    @Test
    void theRateTestAgentConfigWritesToALocalFileOnly(@TempDir Path dir) throws Exception {
        String y = AgentConfig.rateYaml(dir.resolve("traces.jsonl"), 0.02);
        assertTrue(y.contains("otlp_file/development:") && y.contains("output_stream: \"file://"), y);
        assertTrue(y.contains("ratio: 0.02"), y);
        assertFalse(y.contains("otlp_http") || y.contains("otlp_grpc") || y.contains("endpoint"), y);
        assertFalse(y.contains("meter_provider") || y.contains("logger_provider"), "metrics and logs stay off");
    }
}
