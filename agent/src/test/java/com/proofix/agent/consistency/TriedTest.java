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
        assertTrue(text.contains("Worth a test, different parts of the app first, then the worst harm (6 of 6 actions checked):\n    1. b + b (same customer): both change bill_line (money)\n"), text);
        assertTrue(text.endsWith("Other ideas, one line for each story, NOT TESTED:\n    y + y (same customer): both change y (other)\n"), text);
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

    private static final String PARTS = """
            actions:
              - {name: sign up, request: POST /join, form: {name: "guest{person}"}}
              - {name: sign up with the same name, request: POST /join, form: {name: same}}
              - {name: change the note, request: POST /notes/1, form: {text: x}}
              - {name: change another note, request: POST /notes/2, form: {text: y}}
              - {name: add a thing, request: POST /basket, json: {thing: 1}}
              - {name: pay, request: POST /pay}
              - {name: reserve, request: POST /seats/4/reserve}
              - {name: vote, request: POST /vote}
            """;
    private static final String PART_RULES = """
            rules:
              - {name: one account for a name, kind: unique, table: person, columns: [name]}
              - {name: accounts, kind: value, table: person, columns: [note]}
              - {name: note, kind: value, table: note, columns: [text]}
              - {name: free seats, kind: never_negative, table: seat, value: free}
              - {name: basket, kind: basket, table: basket, lines: {table: line, key: basket_id, product: thing_id, count: n}}
              - {name: total, kind: sum, table: bill, total: total, parts: {table: bill_line, key: bill_id, value: amount}}
            """;

    private static List<Alone> parts(Actions a) {
        Set<String> read = Set.of("person");
        return List.of(did(a, "sign up", Set.of("person"), read), did(a, "sign up with the same name", Set.of("person"), read), did(a, "change the note", Set.of("note"), read), did(a, "change another note", Set.of("note"), read),
                did(a, "add a thing", Set.of("line"), Set.of("person", "basket")), did(a, "pay", Set.of("basket", "bill", "bill_line"), Set.of("person", "line")), did(a, "reserve", Set.of("seat"), read), did(a, "vote", Set.of("vote"), read));
    }

    /** One or two customers, and the same request with another value, are one story; every story brings another part of the app. */
    @Test
    void fiveStoriesAreFiveDifferentOnes() throws Exception {
        Actions a = Actions.parse(PARTS);
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(PART_RULES), parts(a));
        assertEquals(List.of("pay + pay (same customer)", "sign up with the same name + sign up with the same name (two customers)", "reserve + reserve (two customers)",
                "change the note + change the note (same customer)", "add a thing + add a thing (same customer)"), Tried.best(ideas).stream().map(i -> i.check().name()).toList());
        String text = Tried.text(parts(a), Map.of(), List.of(), ideas, List.of());
        String copies = text.substring(text.indexOf("The same stories in another way, NOT TESTED:"));
        for (String x : List.of("sign up + sign up (two customers)", "sign up + sign up with the same name (two customers)", "change the note + change another note (same customer)", "pay + pay (two customers)")) {
            assertTrue(copies.contains("    " + x + ": "), x + " in " + copies);
        }
        assertTrue(text.contains("sign up with the same name + sign up with the same name (two customers): both change person (two people add the same new thing, which must be unique)"), text);
        assertTrue(text.contains("Other ideas, one line for each story, NOT TESTED:\n") && text.contains("    vote + vote (same customer)"), text);
    }

    /** The same request that once saves more and once less is one action; the same address for two different things is two. */
    @Test
    void aRightAndAWrongAnswerAreOneStory() throws Exception {
        Actions a = Actions.parse("actions:\n  - {name: right, request: POST /answer, json: {text: a}}\n  - {name: wrong, request: POST /answer, json: {text: b}}\n  - {name: save, request: POST /api, json: {do: save}}\n  - {name: send, request: POST /api, json: {do: send}}\n");
        List<Alone> all = List.of(did(a, "right", Set.of("answer", "score", "seen_by"), Set.of()), did(a, "wrong", Set.of("answer", "seen_by"), Set.of()), did(a, "save", Set.of("draft", "seen_by"), Set.of()), did(a, "send", Set.of("mail", "seen_by"), Set.of()));
        List<String> best = Tried.best(Tried.ideas(a, Rules.parse(RULES), all)).stream().map(i -> i.check().name()).toList();
        assertEquals(List.of("right + right (same customer)", "save + save (same customer)", "send + send (same customer)"), best.subList(0, 3));
        assertTrue(best.stream().noneMatch(x -> x.contains("wrong")), best.toString());
    }

    /** "One time for each" is about one action done two times: two different actions don't take its place. */
    @Test
    void anActionComesBeforeItsMixturesWithOthers() throws Exception {
        Actions a = actions("answer", "pay", "rate", "key");
        String rules = "rules:\n  - {name: one answer, kind: used_once, table: answer, key: [who], harm: money}\n  - {name: paid one time, kind: used_once, table: paid, key: [who], harm: money}\n";
        List<Alone> all = List.of(did(a, "answer", Set.of("answer"), Set.of("answer")), did(a, "pay", Set.of("paid"), Set.of("paid", "answer")), did(a, "rate", Set.of("rating"), Set.of("answer")), did(a, "key", Set.of("key"), Set.of("answer")));
        assertEquals(List.of("answer + answer", "pay + pay", "rate + rate", "key + key"), Tried.best(Tried.ideas(a, Rules.parse(rules), all)).stream().limit(4).map(i -> i.check().pair().name()).toList());
    }

    private static List<String> tests(List<Tried.Idea> ideas) {
        return ideas.stream().map(i -> i.check().name()).toList();
    }

    private static final String MONEY = "  - {name: %s, kind: value, table: %s, columns: [n], harm: money}\n";

    /** Money stories are mostly one person's own; where two people can take the same thing, that is one of the five. */
    @Test
    void atLeastOneStoryIsAboutTwoPeopleWhenOneIsUseful() throws Exception {
        StringBuilder file = new StringBuilder("actions:\n");
        for (String x : List.of("pay", "m1", "m2", "m3", "m4", "send", "note")) file.append("  - {name: ").append(x).append(", request: POST /").append(x.charAt(0) == 'm' ? "m/" + "abcd".charAt(x.charAt(1) - '1') : x).append("}\n");
        Actions a = Actions.parse(file.toString());
        StringBuilder rules = new StringBuilder("rules:\n  - {name: free, kind: never_negative, table: seat, value: free}\n  - {name: sent, kind: value, table: parcel, columns: [n], harm: stock}\n  - {name: note, kind: value, table: note, columns: [text]}\n");
        List<Alone> all = new ArrayList<>(List.of(did(a, "pay", Set.of("bill", "seat"), Set.of())));
        for (String x : List.of("bill", "m1", "m2", "m3", "m4")) rules.append(MONEY.formatted(x, x));
        for (String x : List.of("m1", "m2", "m3", "m4")) all.add(did(a, x, Set.of(x), Set.of()));
        all.add(did(a, "send", Set.of("parcel"), Set.of()));
        all.add(did(a, "note", Set.of("note"), Set.of()));
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(rules.toString()), all);
        List<String> best = tests(Tried.best(ideas));
        assertEquals(List.of("pay + pay (same customer)", "m1 + m1 (same customer)", "m2 + m2 (same customer)", "m3 + m3 (same customer)", "pay + pay (two customers)"), best);
        assertEquals(List.of("m4 + m4 (same customer)", "send + send (two customers)", "note + note (same customer)"), tests(Tried.next(ideas, Tried.best(ideas))));
        String text = Tried.text(all, Map.of(), List.of(), ideas, List.of());
        assertTrue(text.contains("    5. pay + pay (two customers): "), text);
        assertEquals(text.indexOf("pay + pay (two customers)"), text.lastIndexOf("pay + pay (two customers)"), "not among the near-copies too\n" + text);

        // without something that two people take, nothing is made up
        List<Tried.Idea> own = Tried.ideas(a, Rules.parse(rules.toString()), all.subList(1, 5));
        assertTrue(tests(Tried.best(own)).stream().allMatch(x -> x.endsWith("(same customer)")), tests(Tried.best(own)).toString());
    }

    /** Good stories that are left get numbers of their own; what does no harm, or only reads, stays an idea. */
    @Test
    void theNextFiveAreGoodOnesAndNoneIsThereTwice() throws Exception {
        String[] names = new String[13];
        for (int i = 0; i < 13; i++) names[i] = "m" + i;
        Actions a = actions(names);
        StringBuilder rules = new StringBuilder("rules:\n");
        List<Alone> all = new ArrayList<>();
        for (int i = 0; i < 13; i++) {
            if (i != 12) rules.append(MONEY.formatted("m" + i, "m" + i));
            all.add(did(a, "m" + i, Set.of("m" + i), Set.of()));
        }
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(rules.toString()), all);
        List<Tried.Idea> best = Tried.best(ideas);
        assertEquals(List.of("m5 + m5", "m6 + m6", "m7 + m7", "m8 + m8", "m9 + m9"), Tried.next(ideas, best).stream().map(i -> i.check().pair().name()).toList());
        String text = Tried.text(all, Map.of(), List.of(), ideas, List.of());
        assertTrue(text.contains("\nNext, offered to the person after the results, NOT TESTED yet:\n    6. m5 + m5 (same customer): "), text);
        assertTrue(text.contains("    10. m9 + m9 (same customer): ") && !text.contains("    11. "), text);
        assertTrue(text.substring(text.indexOf("Other ideas")).contains("    m12 + m12 (same customer)"), text);
        assertEquals(List.of(), Tried.next(ideas, best.subList(0, 4)), "fewer than five: none are left");
    }

    @Test
    void anActionMayNameItsPartOfTheApp() throws Exception {
        String shop = "actions:\n  - {name: a, request: POST /a%s}\n";
        assertEquals("a", Actions.parse(shop.formatted(", group: Shopping")).all().get(0).name());
        for (String bad : List.of("[x]", "\"\"", "\"a\\nb\"", "x".repeat(41))) assertThrows(Rules.Unusable.class, () -> Actions.parse(shop.formatted(", group: " + bad)), bad);
    }

    /** Two actions that a rule binds together can break what neither breaks with itself. */
    @Test
    void twoPartsThatARuleBindsAreAStoryOfTheirOwn() throws Exception {
        Actions a = Actions.parse(PARTS);
        List<Alone> few = parts(a).stream().filter(x -> List.of("add a thing", "pay", "vote").contains(x.action().name())).toList();
        List<Tried.Idea> ideas = Tried.ideas(a, Rules.parse(PART_RULES), few);
        assertEquals(List.of("pay + pay (same customer)", "add a thing + add a thing (same customer)", "add a thing + pay (same customer)", "vote + vote (same customer)"), Tried.best(ideas).stream().map(i -> i.check().name()).toList());
        assertTrue(Tried.text(few, Map.of(), List.of(), ideas, List.of()).contains("Only 4 different stories. For more, correct what failed"));
    }

    @Test
    void aUniqueRuleWithoutTheSameValueIsNamed() throws Exception {
        Actions a = Actions.parse(PARTS);
        Rules rules = Rules.parse(PART_RULES);
        assertEquals("", Tried.missing(parts(a), rules));
        assertTrue(Tried.missing(parts(a).subList(0, 1), rules).startsWith("No test yet for \"one account for a name\": write an action"));
        assertEquals("", Tried.missing(parts(a).subList(2, 3), rules), "no action touches it");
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
