package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Remembered.Normal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Corrections are counted here, not by whoever makes them, and "normal" is only for what the person saw. */
class RememberedTest {

    private static final String RULES = "rules:\n  - {name: stock, kind: never_negative, table: stock, value: have}\n";

    @TempDir
    Path dir;

    private Remembered again() throws Exception {
        return Remembered.of(dir.resolve("home"), Files.createDirectories(dir.resolve("app")));
    }

    private static Actions actions(String path) throws Exception {
        return Actions.parse("actions:\n  - {name: start, request: POST " + path + ", only_prepares: true}\n  - {name: buy, request: POST /buy, needs: [start]}\n");
    }

    @Test
    void whatThePersonCallsNormalOnThePageIsKept() throws Exception {
        Actions a = Actions.parse("pairs: [{first: one, second: one, customers: 2}]\nactions:\n  - {name: one, request: POST /one}\n");
        Path home = dir.resolve("home");
        Path app = Files.createDirectories(dir.resolve("app"));
        java.io.PrintStream to = new java.io.PrintStream(java.io.OutputStream.nullOutputStream());
        assertThrows(Rules.Unusable.class, () -> ConsistencyCommand.normal(home, app, a, "one + one (same customer)", to), "not a test of this file");
        assertTrue(again().normal().isEmpty());
        assertEquals(ConsistencyCheck.CLEAN, ConsistencyCommand.normal(home, app, a, "one + one (two customers)", to));
        assertTrue(again().isNormal(Remembered.test(a, a.exact().get(0))));
    }

    @Test
    void threeCorrectionsAndThenNoMore() throws Exception {
        again().at("c1");
        for (int i = 0; i < 4; i++) {
            assertFalse(again().givenUp("buy"), "try " + i);
            again().failed("buy", "way " + i);
            again().failed("buy", "way " + i); // the same again is no correction
            assertEquals(i, again().corrections("buy"));
        }
        assertTrue(again().givenUp("buy"));
        assertFalse(again().givenUp("add"));
        again().at("c1");
        assertTrue(again().givenUp("buy"));
        again().at("c2"); // the person changed the app
        assertFalse(again().givenUp("buy"));
    }

    @Test
    void whatWorksMayBeCorrectedAgain() throws Exception {
        for (int i = 0; i < 3; i++) again().failed("buy", "way " + i);
        again().worked("buy");
        assertEquals(0, again().corrections("buy"));
    }

    @Test
    void aChangedPreparationIsAnotherTry() throws Exception {
        assertEquals(actions("/a").definition(actions("/a").all().get(1)), actions("/a").definition(actions("/a").all().get(1)));
        assertFalse(actions("/a").definition(actions("/a").all().get(1)).equals(actions("/b").definition(actions("/b").all().get(1))));
    }

    @Test
    void normalIsForThisRuleAndThisActionOnly() throws Exception {
        Normal n = Remembered.rule(actions("/a"), Rules.parse(RULES), "stock", actions("/a").all().get(1));
        again().normal(n);
        again().normal(n);
        assertEquals(List.of(n), again().normal());
        assertTrue(again().isNormal(Remembered.rule(actions("/a"), Rules.parse(RULES), "stock", actions("/a").all().get(1))));
        assertFalse(again().isNormal(Remembered.rule(actions("/b"), Rules.parse(RULES), "stock", actions("/b").all().get(1))));
        assertFalse(again().isNormal(Remembered.rule(actions("/a"), Rules.parse(RULES.replace("have", "had")), "stock", actions("/a").all().get(1))));
        assertFalse(Remembered.of(dir.resolve("home"), Files.createDirectories(dir.resolve("other"))).isNormal(n));
    }

    @Test
    void exactPairsAreCheckedAndNoOthers() throws Exception {
        String two = "actions:\n  - {name: buy, request: POST /buy}\n  - {name: add, request: POST /add}\n  - {name: go, request: POST /go, only_prepares: true}\n";
        Actions a = Actions.parse("pairs:\n  - {first: buy, second: add, customers: 1}\n  - {first: buy, second: add, customers: 2}\n  - {first: add, second: add, customers: 2}\n" + two);
        assertEquals(List.of("buy + add (same customer)", "buy + add (two customers)", "add + add (two customers)"), a.pairs().stream().flatMap(p -> a.checks(p).stream()).map(Actions.Check::name).toList());
        Actions n = Actions.parse("pairs: [{first: buy, second: add, customers: 1}]\nnormal: [{first: add, second: add, customers: 2}]\n" + two);
        assertEquals(List.of("add + add (two customers)"), n.normal().stream().map(Actions.Check::name).toList());
        assertThrows(Rules.Unusable.class, () -> Actions.parse("normal: [{first: add, second: add, customers: 2}]\n" + two), "nothing is run");
        assertThrows(Rules.Unusable.class, () -> Actions.parse("pairs: [{first: add, second: add, customers: 2}]\nnormal: [{first: add, second: add, customers: 2}]\n" + two), "both");
        for (String bad : List.of("[]", "[{first: buy, second: add}]", "[{first: buy, second: add, customers: 3}]", "[{first: buy, second: no, customers: 1}]", "[{first: buy, second: go, customers: 1}]",
                "[{first: buy, second: add, customers: 1}, {first: buy, second: add, customers: 1}]")) {
            assertThrows(Rules.Unusable.class, () -> Actions.parse("pairs: " + bad + "\n" + two), bad);
        }
    }
}
