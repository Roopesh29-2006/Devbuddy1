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
}
