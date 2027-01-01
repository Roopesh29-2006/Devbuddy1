package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Again.Word;
import com.proofix.agent.consistency.Before.Did;
import com.proofix.agent.consistency.Before.Kind;
import com.proofix.agent.consistency.Before.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The words for before and after, by code: nothing is ever called gone when that isn't known. */
class AgainTest {

    private static final String ACTIONS = "actions:\n  - {name: a, request: POST /a}\n  - {name: b, request: POST /b}\n";
    private static final String RULES = "rules:\n  - {name: stock, kind: never_negative, table: stock, value: have}\n";

    @TempDir
    Path dir;

    private static Before.Test test(Kind kind, int wrong, int overlapped, int done) {
        return new Before.Test("a + a (two customers)", "a", "a", false, new Outcome(kind, wrong, overlapped, kind == Kind.UNKNOWN ? "no try overlapped" : null), done, 1000, List.of(), "x");
    }

    private static Word word(Before.Test before, Before.Test after) {
        return Again.judge(before, after, Set.of()).word();
    }

    @Test
    void triesThatDidNotOverlapSayNothing() {
        Before.Test wrong = test(Kind.WRONG, 9, 10, 10);
        assertEquals(Word.COULD_NOT, word(wrong, test(Kind.UNKNOWN, 0, 0, 60)));
        Again.Verdict few = Again.judge(wrong, test(Kind.FINE, 0, 9, 60), Set.of());
        assertEquals(Word.COULD_NOT, few.word());
        assertEquals("Couldn't check", few.words());
        assertTrue(few.notes().toString().contains("Only 9 of 60 tries overlapped; 10 are needed"), few.notes().toString());
        assertEquals(Word.COULD_NOT, word(test(Kind.FINE, 0, 60, 60), test(Kind.FINE, 0, 20, 60)), "a test that was fine needs tries too");
        assertEquals("Not found again in 60 tries", Again.judge(wrong, test(Kind.FINE, 0, 60, 60), Set.of()).words());
    }

    @Test
    void aRareProblemNeedsMoreTries() {
        Before.Test rare = test(Kind.WRONG, 3, 51, 60);
        assertEquals(76, Again.needed(rare));
        assertEquals(99, Again.runs(rare, 60));
        assertEquals(Word.COULD_NOT, word(rare, test(Kind.FINE, 0, 60, 60)));
        assertEquals(Word.NOT_FOUND, word(rare, test(Kind.FINE, 0, 76, 99)));
        assertEquals(60, Again.runs(test(Kind.WRONG, 10, 10, 10), 60));
        assertTrue(Again.runs(test(Kind.ERROR, 1, 60, 60), 60) <= Again.MOST_RUNS);
    }

    @Test
    void everyOtherWord() {
        Before.Test wrong = test(Kind.WRONG, 9, 10, 10);
        Before.Test fine = test(Kind.FINE, 0, 60, 60);
        Before.Test unknown = test(Kind.UNKNOWN, 0, 0, 60);
        assertEquals(Word.STILL, word(wrong, test(Kind.WRONG, 1, 60, 60)));
        assertEquals(Word.OTHER, word(wrong, test(Kind.ERROR, 3, 10, 10)));
        assertEquals(Word.WORSE, word(fine, test(Kind.ERROR, 3, 10, 10)));
        assertEquals(Word.NOW, word(unknown, wrong));
        assertEquals(Word.NEW_FINE, word(unknown, fine));
        assertEquals(Word.STILL_FINE, word(fine, fine));
        Again.Verdict look = Again.judge(wrong, test(Kind.LOOK, 4, 60, 60), Set.of());
        assertEquals(Word.NOT_FOUND, look.word());
        assertTrue(look.notes().toString().contains("a page was not a usual one in 4 of 60 tries"), "another answer is shown, not hidden");
        Before.Test anyway = new Before.Test(fine.name(), "a", "a", false, fine.outcome(), 60, 1000, List.of("stock"), "x");
        assertEquals(Word.WORSE, word(wrong, anyway), "broken without any overlap: every try looks like the two orders");
        assertEquals(Word.NOT_FOUND, Again.judge(wrong, anyway, Set.of("stock")).word());
        for (Word w : Word.values()) assertFalse(w.words.toLowerCase().matches(".*\\b(fixed|proven|safe)\\b.*"), w.words);
        assertEquals(0, Word.WORSE.ordinal(), "it comes first");
    }

    @Test
    void whatAnActionNoLongerDoesIsNamed() {
        Did before = new Did(Map.of("sale", 1L, "stock", 0L, "gone", 1L), List.of());
        assertEquals(List.of(), Again.lost(before, new Did(Map.of("sale", 1L, "stock", 0L, "extra", 1L), List.of()), Set.of("sale", "stock")));
        assertEquals(1, Again.lost(before, new Did(Map.of("sale", 0L, "stock", 0L), List.of()), Set.of("sale", "stock")).size());
        assertEquals(1, Again.lost(before, new Did(Map.of("sale", 1L), List.of()), Set.of("sale", "stock")).size());
    }

    private Before check(String commit, String name, Kind kind) {
        Before.Test t = new Before.Test(name + " + " + name + " (two customers)", name, name, false, new Outcome(kind, kind == Kind.WRONG ? 9 : 0, 10, null), 10, 1000, List.of(), null);
        return new Before("2030-01-01T10:00:00+01:00", commit, "", 60, 5, "pairs: [{first: " + name + ", second: " + name + ", customers: 2}]\n" + ACTIONS, RULES, null, List.of(t), Map.of(name, new Did(Map.of("stock", 0L), List.of())));
    }

    @Test
    void theSavedCheckIsReadBackAndAChangedOneIsRefused() throws Exception {
        Path home = dir.resolve("home");
        assertThrows(Rules.Unusable.class, () -> Before.read(home, dir));
        Before one = check("a".repeat(40), "a", Kind.WRONG);
        one.save(home, dir);
        assertEquals(one, Before.read(home, dir));
        check("a".repeat(40), "b", Kind.FINE).save(home, dir);
        assertEquals(List.of("a", "b"), Before.read(home, dir).tests().stream().map(Before.Test::first).toList(), "the next tests of the same check belong to it");
        check("c".repeat(40), "b", Kind.FINE).save(home, dir);
        assertEquals(1, Before.read(home, dir).tests().size(), "another commit is another check");
        check("d".repeat(40), "b", Kind.UNKNOWN).save(home, dir);
        assertEquals("c".repeat(40), Before.read(home, dir).commit(), "a check without any result is nothing to compare with");
        Path file = Remembered.folder(home, dir).resolve("last.json");
        Files.writeString(file, Files.readString(file).replace("never_negative", "unique"));
        assertTrue(assertThrows(Rules.Unusable.class, () -> Before.read(home, dir)).getMessage().contains("was changed after DevBuddy wrote it"));
    }

    private int command(java.io.ByteArrayOutputStream err, String... args) {
        java.io.PrintStream out = new java.io.PrintStream(err, true, java.nio.charset.StandardCharsets.UTF_8);
        return ConsistencyCommand.run(args, dir, new java.io.ByteArrayInputStream(new byte[0]), out, out);
    }

    @Test
    void theCommandTakesOnlyTheFolder() {
        java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        assertEquals(ConsistencyCommand.STOPPED, command(said, "consistency", "again", "--ask-lines", "--repo", dir.toString()));
        assertTrue(said.toString().contains("there is no finished check of this folder"), said.toString());
        for (String other : List.of("--actions", "--rules", "--start")) assertEquals(ConsistencyCommand.WRONG_USE, command(said, "consistency", "again", other, "x"), other);
        assertEquals(ConsistencyCommand.WRONG_USE, command(said, "consistency", "check", "--actions", "x"));
    }

    @Test
    void theYesCoversEveryTestRuleAndRequest() throws Exception {
        List<String> covers = AgainCheck.covers(check("a".repeat(40), "a", Kind.WRONG));
        for (String c : List.of("Test: a + a (two customers), up to 60 runs", "First done alone in the copy, two times if the first one fails: a", "\"a\" is the request POST /a", "Rule: stock", "Start command: the one DevBuddy finds")) assertTrue(covers.contains(c), covers.toString());
        Map<String, Object> shown = AgainCheck.shown(check("a".repeat(40), "a", Kind.WRONG));
        assertEquals("a".repeat(40), shown.get("commit"));
        assertTrue(shown.get("tests").toString().contains("before=Problem: wrong data in 9 of 10 tries."), shown.toString());
    }
}
