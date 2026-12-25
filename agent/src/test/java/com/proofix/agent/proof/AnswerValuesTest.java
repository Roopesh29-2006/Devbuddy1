package com.proofix.agent.proof;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The value part of the answer check: the "fast but wrong" fixes (duplicate rows, dropped rows, reordered rows,
 * a changed total) are changes; ids, timestamps and values that differ between one copy's own answers are not.
 */
class AnswerValuesTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final String ORDER = "{\"orderId\":%d,\"createdAt\":\"t%d\",\"total\":%s,"
            + "\"lines\":[%s]}";
    static final String TWO_LINES = "{\"sku\":\"a\",\"qty\":1,\"price\":10},{\"sku\":\"b\",\"qty\":2,\"price\":5}";

    /** Three answers of one copy, as AnswerCheck.check would fold them. */
    static AnswerCheck.Answers answers(Set<String> ignored, String... bodies) throws Exception {
        TreeSet<String> fields = new TreeSet<>();
        List<AnswerCheck.Shape> shapes = new ArrayList<>();
        for (String b : bodies) {
            var tree = OM.readTree(b);
            AnswerCheck.names(tree, "", fields);
            shapes.add(AnswerCheck.shape(tree));
        }
        return AnswerCheck.summarize(new TreeSet<>(List.of("2xx")), fields, true, 0, shapes, ignored);
    }

    static AnswerCheck.Answers copy(String total, String lines) throws Exception {
        return answers(Set.of(), ORDER.formatted(1, 1, total, lines), ORDER.formatted(2, 2, total, lines),
                ORDER.formatted(3, 3, total, lines));
    }

    @Test
    void sameValuesWithNewIdsAndTimesAreTheSame() throws Exception {
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("20.0", TWO_LINES));
        assertTrue(d.same(), d.line());
        assertEquals("same status, fields and values", d.line());
    }

    @Test
    void duplicateRowsAreARowCountChange() throws Exception {
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("20", TWO_LINES + "," + TWO_LINES));
        assertFalse(d.same());
        assertEquals(List.of("lines [2] -> [4]"), d.rowCountChanged());
        assertTrue(d.valuesChanged().isEmpty(), "the row change explains the value lists under lines[]");
        assertEquals("changed: row count changed: lines [2] -> [4]", d.line());
    }

    @Test
    void aDroppedRowIsARowCountChange() throws Exception {
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("20", "{\"sku\":\"a\",\"qty\":1,\"price\":10}"));
        assertEquals(List.of("lines [2] -> [1]"), d.rowCountChanged());
    }

    @Test
    void reorderedRowsAreAnOrderChange() throws Exception {
        String swapped = "{\"sku\":\"b\",\"qty\":2,\"price\":5},{\"sku\":\"a\",\"qty\":1,\"price\":10}";
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("20", swapped));
        assertFalse(d.same());
        assertEquals(Set.of("lines[].price", "lines[].qty", "lines[].sku"), Set.copyOf(d.orderChanged()));
        assertTrue(d.valuesChanged().isEmpty());
    }

    @Test
    void aChangedTotalIsAValueChange() throws Exception {
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("25", TWO_LINES));
        assertEquals(List.of("total"), d.valuesChanged());
        assertEquals("changed: values changed: total", d.line());
    }

    @Test
    void aValueThatDiffersWithinOneCopyIsVolatile() throws Exception {
        AnswerCheck.Answers before = answers(Set.of(), "{\"total\":20,\"stockLeft\":97}", "{\"total\":20,\"stockLeft\":96}",
                "{\"total\":20,\"stockLeft\":95}");
        AnswerCheck.Answers after = answers(Set.of(), "{\"total\":20,\"stockLeft\":7}", "{\"total\":20,\"stockLeft\":7}",
                "{\"total\":20,\"stockLeft\":7}");
        assertTrue(before.volatileFields().contains("stockLeft"));
        assertTrue(AnswerCheck.compare(before, after).same());
    }

    @Test
    void listedFieldsAreNotComparedByValue() throws Exception {
        AnswerCheck.Answers before = answers(Set.of("meta.region"), "{\"meta\":{\"region\":\"x\"},\"total\":1}");
        AnswerCheck.Answers after = answers(Set.of("meta.region"), "{\"meta\":{\"region\":\"y\"},\"total\":1}");
        assertTrue(AnswerCheck.compare(before, after).same());
        assertEquals(Set.of("a", "b"), AnswerCheck.ignoredFromEnv(java.util.Map.of(AnswerCheck.IGNORE_ENV, " a, b ,")));
    }

    @Test
    void noRawValueIsKept() throws Exception {
        AnswerCheck.Answers a = copy("12345.67", TWO_LINES);
        String all = a.toJson().toString() + a.values() + a.lengths() + a.baselineHash();
        assertFalse(all.contains("12345"), "values are only kept as hashes");
        assertFalse(all.contains("\"sku\":\"a\""));
    }

    @Test
    void fasterButDuplicateRowsBrokeSomething() throws Exception {
        AnswerCheck.Diff d = AnswerCheck.compare(copy("20", TWO_LINES), copy("20", TWO_LINES + "," + TWO_LINES));
        ProofVerdict.Result r = ProofVerdictTest.decide(ProofVerdictTest.run("b", 957), ProofVerdictTest.run("a", 142),
                ProofVerdictTest.tests(ProofVerdictTest.FOUR), ProofVerdictTest.tests(ProofVerdictTest.FOUR), d);
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertEquals("What broke: POST /orders answers changed: row count changed: lines [2] -> [4].", r.lines().get(0));
    }

    // --- over HTTP: answers that only look like JSON, and very large ones ---

    private static AnswerCheck.Diff compareBodies(byte[] before, byte[] after) throws Exception {
        java.util.concurrent.atomic.AtomicReference<byte[]> body = new java.util.concurrent.atomic.AtomicReference<>(before);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            x.sendResponseHeaders(200, body.get().length);
            try (var out = x.getResponseBody()) {
                out.write(body.get());
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            AnswerCheck.Answers a = AnswerCheck.check(url, "GET", "/x", null, Set.of());
            body.set(after);
            return AnswerCheck.compare(a, AnswerCheck.check(url, "GET", "/x", null, Set.of()));
        } finally {
            server.stop(0);
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void aCsvFileIsComparedToItsEnd() throws Exception {
        String csv = "\"id\",\"name\"\r\n\"1\",\"a\"\r\n\"2\",\"b\"\r\n";
        assertTrue(compareBodies(utf8(csv), utf8(csv)).same());
        AnswerCheck.Diff dropped = compareBodies(utf8(csv), utf8("\"id\",\"name\"\r\n\"1\",\"a\"\r\n"));
        assertFalse(dropped.same(), "a dropped row");
        assertFalse(compareBodies(utf8(csv), utf8(csv.replace("\"b\"", "\"c\""))).same(), "a changed value");
        assertFalse(compareBodies(utf8("12 items left"), utf8("12 items sold")).same(), "text that starts with a number");
        assertFalse(compareBodies(utf8("{\"a\":1}\n{\"a\":2}\n"), utf8("{\"a\":1}\n{\"a\":3}\n")).same(), "one JSON value per line");
    }

    @Test
    void anAnswerThatLostItsContentIsAChange() throws Exception {
        String page = "<html>\n<p>Hello</p>\n</html>";
        assertFalse(compareBodies(utf8(page), utf8("")).same(), "a page that turned blank");
        assertFalse(compareBodies(utf8(""), utf8(page)).same(), "a blank page that got content");
        assertFalse(compareBodies(utf8(page), utf8("[1,2]")).same(), "a page that turned into a list");
        assertFalse(compareBodies(utf8("[1,2]"), utf8("")).same(), "a list that turned blank");
        assertFalse(compareBodies(utf8("{\"x\":[1]}"), utf8("{\"x\":null}")).same(), "a list that turned into nothing");
        assertFalse(compareBodies(utf8("{\"x\":[]}"), utf8("{\"x\":null}")).same(), "an empty list that turned into nothing");
        assertTrue(compareBodies(utf8(""), utf8("")).same());
        assertEquals("changed: row count changed: lines [2] -> [0]",
                compareBodies(utf8("{\"lines\":[{\"a\":1},{\"a\":2}]}"), utf8("{\"lines\":[]}")).line().replace("missing fields: lines[].a; ", ""));
        assertEquals("changed: row count changed: text lines [3] -> [2]", compareBodies(utf8("a\nb\nc"), utf8("a\nb")).line());
    }

    @Test
    void theEndOfAVeryLargeAnswerCounts() throws Exception {
        byte[] big = new byte[AnswerCheck.MAX_BODY + 1000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i % 8000 == 7999 ? '\n' : 'x');
        byte[] other = big.clone();
        other[other.length - 5] = 'y';
        assertTrue(compareBodies(big, big).same());
        assertFalse(compareBodies(big, other).same());
        assertFalse(compareBodies(big, java.util.Arrays.copyOf(big, AnswerCheck.MAX_BODY)).same(), "the end is missing");
    }
}
