package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Tried.Alone;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which pairs are worth a test comes from what the database saw, not from what the file says. */
class TriedTest {

    private static final String RULES = """
            rules:
              - {name: note, kind: value, table: note, columns: [text]}
              - {name: left, kind: never_negative, table: seat, value: free}
              - {name: total, kind: sum, table: bill, total: total, parts: {table: bill_line, key: bill_id, value: amount}}
              - {name: points, kind: value, table: points, columns: [n], harm: money}
            """;

    private static Actions actions(String... names) throws Exception {
        StringBuilder s = new StringBuilder("personal: [mine]\nshared: [ours]\nactions:\n");
        for (String n : names) s.append("  - {name: ").append(n).append(", request: POST /").append(n).append(", touches: [mine]}\n");
        return Actions.parse(s.toString());
    }

    private static Alone did(Actions a, String name, Set<String> writes, Set<String> reads) {
        return new Alone(a.all().stream().filter(x -> x.name().equals(name)).findFirst().orElseThrow(), 200, null, writes, reads, List.of());
    }

    private static List<String> names(List<Tried.Idea> ideas) {
        return ideas.stream().map(i -> i.check().name().replace(" (same customer)", "") + " " + i.harm().words + (i.both().isEmpty() ? " read" : "")).toList();
    }

    @Test
    void aPairCountsWhenOneWritesWhatTheOtherReadsOrWrites() throws Exception {
        Actions a = actions("write", "look", "else", "log");
        List<Alone> all = List.of(did(a, "write", Set.of("note"), Set.of()), did(a, "look", Set.of(), Set.of("note")), did(a, "else", Set.of("thing"), Set.of()), did(a, "log", Set.of("access_log"), Set.of("access_log")));
        assertEquals(List.of("write + write lost data", "write + look lost data read", "else + else other"), names(Tried.ideas(a, Rules.parse(RULES), all)));
    }

    @Test
    void theWorstHarmComesFirstAndTheRestIsNamed() throws Exception {
        Actions a = actions("n", "s", "b", "p", "x", "y");
        List<Alone> all = List.of(did(a, "n", Set.of("note"), Set.of()), did(a, "s", Set.of("seat"), Set.of()), did(a, "b", Set.of("bill_line"), Set.of()), did(a, "p", Set.of("points"), Set.of()), did(a, "x", Set.of("x"), Set.of()), did(a, "y", Set.of("y"), Set.of()));
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(RULES), all);
        assertEquals(List.of("b + b money", "p + p money", "s + s stock", "n + n lost data", "x + x other", "y + y other"), names(ideas));
        String text = Tried.text(all, Map.of(), List.of(), ideas, List.of());
        assertTrue(text.contains("Worth a test, the worst harm first (6 of 6 actions checked):\n    1. b + b (same customer): both change bill_line (money)\n"), text);
        assertTrue(text.endsWith("Other ideas, NOT TESTED:\n    y + y (same customer): both change y (other)\n"), text);
        assertThrows(Rules.Unusable.class, () -> Rules.parse(RULES.replace("harm: money", "harm: big")));
    }

    @Test
    void theDatabaseKnowsBetterThanTheFile() throws Exception {
        Actions a = Actions.parse("personal: [mine]\nshared: [ours]\nactions:\n  - {name: a, request: POST /a, touches: [mine]}\n  - {name: b, request: POST /b, touches: [ours]}\n");
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(RULES), List.of(did(a, "a", Set.of("seat"), Set.of()), did(a, "b", Set.of(), Set.of("seat"))));
        assertEquals(List.of("a + a (same customer)", "a + b (same customer)", "a + b (two customers)"), ideas.stream().map(i -> i.check().name()).toList());
    }

    @Test
    void whatOnlyOneChangesIsNotCalledChangedByBoth() throws Exception {
        Actions a = actions("buy", "add");
        List<Alone> all = List.of(did(a, "buy", Set.of("seat", "note"), Set.of()), did(a, "add", Set.of("note"), Set.of("seat")));
        String text = Tried.text(all, Map.of(), List.of(), Tried.ideas(a, Rules.parse(RULES), all), List.of());
        assertTrue(text.contains("buy + add (same customer): both change note; one changes what the other reads: seat (stock)"), text);
    }

    @Test
    void amountsStatesAndOwnersAreNamedFirst() {
        for (String x : List.of("quantity", "total_incl_tax", "status", "orderState", "owner_id", "user_id")) assertTrue(Columns.important(x, false), x);
        for (String x : List.of("num_seats", "taken")) assertTrue(Columns.important(x, true) && !Columns.important(x, false), x);
        for (String x : List.of("id", "country_id", "sort", "version")) assertFalse(Columns.important(x, true), x);
        for (String x : List.of("first_name", "notes", "statement", "hash")) assertFalse(Columns.important(x, false), x);
        assertEquals("2 important fields not watched: quantity, status. 1 technical field left out.", Columns.line(Set.of("a.quantity", "b.status", "b.hash"), new java.util.TreeSet<>(Set.of("a.quantity", "b.status")), List.of()));
        assertEquals("2 important fields not watched: a.n, b.n.", Columns.line(Set.of("a.n", "b.n"), new java.util.TreeSet<>(Set.of("a.n", "b.n")), List.of()));
    }

    @Test
    void noClashIsNeverCalledImpossible() throws Exception {
        Actions a = actions("a", "b", "c");
        List<Alone> all = new ArrayList<>(List.of(did(a, "a", Set.of(), Set.of("note")), did(a, "b", Set.of(), null)));
        all.add(new Alone(a.all().get(2), 500, "status 500", Set.of(), null, List.of()));
        String text = Tried.text(all, Map.of("c", 0), List.of(), Tried.ideas(a, Rules.parse(RULES), all), List.of());
        assertTrue(text.contains("No clash found among the 2 of 3 actions checked; not checked: c."), text);
        assertTrue(text.contains("b: answered with status 200, changes no table; reads not known"), text);
        assertTrue(text.contains("c: COULDN'T RUN: status 500"), text);
        assertFalse(text.toLowerCase().contains("nothing can clash"), text);
        text = Tried.text(all.subList(2, 3), Map.of(), List.of(), List.of(), List.of());
        assertTrue(text.contains("No action worked, so nothing is known about clashes"), text);
    }
}
