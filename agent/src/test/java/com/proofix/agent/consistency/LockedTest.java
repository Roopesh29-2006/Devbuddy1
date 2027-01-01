package com.proofix.agent.consistency;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.approval.LineApprover;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One yes covers exactly what was shown, and only the person's own answer is one. */
class LockedTest {

    private static final String ACTIONS = "shared: [stock]\nnext_page: /home\nactions:\n  - {name: buy, request: POST /buy, touches: [stock]}\n";
    private static final String RULES = "rules:\n  - {name: stock, kind: never_negative, table: stock, value: have}\nignore: [stock.changed]\n";
    private static final String POSTGRES = "env: {DB: \"{url}\"}\ncommands: [python manage.py migrate]\n";

    @TempDir
    Path dir;
    private Path actions;
    private Path rules;
    private Path postgres;

    @BeforeEach
    void files() throws Exception {
        actions = Files.writeString(dir.resolve("a.yml"), ACTIONS);
        rules = Files.writeString(dir.resolve("r.yml"), RULES);
        postgres = Files.writeString(dir.resolve("p.yml"), POSTGRES);
    }

    private Locked lock(String start, int runs) throws Exception {
        return Locked.read(actions, rules, postgres, start, runs);
    }

    @Test
    void anyChangeNeedsANewYes() throws Exception {
        String agreed = lock("run", 60).checksum();
        lock("run", 60).is(agreed);
        Files.writeString(actions, ACTIONS.replace("\n", "\r\n"));
        lock("run", 60).is(agreed); // the same text, saved by another editor
        assertNotEquals(agreed, lock("run", 20).checksum());
        assertNotEquals(agreed, lock("other", 60).checksum());
        for (Object[] change : new Object[][] {{actions, ACTIONS, "/home", "/other"}, {rules, RULES, "have", "had"}, {postgres, POSTGRES, "migrate", "flush"}}) {
            Files.writeString((Path) change[0], ((String) change[1]).replace((String) change[2], (String) change[3]));
            assertTrue(assertThrows(Rules.Unusable.class, () -> lock("run", 60).is(agreed)).getMessage().contains("changed after the yes"), (String) change[2]);
            Files.writeString((Path) change[0], (String) change[1]);
        }
        lock("run", 60).is(agreed);
    }

    @Test
    void everythingThatIsLockedIsShown() throws Exception {
        assertEquals(List.of("Test: buy + buy (two customers), up to 60 runs", "Rule: stock", "Not compared, by the rules file: stock.changed", "Page opened after every try: /home",
                "Command run in the copy: python manage.py migrate", "Variables set for the copy: DB", "Start command: run"), lock("run", 60).shown());
    }

    @Test
    void aFileThatChangesWhileItWaitsChangesNothing() throws Exception {
        Locked before = lock("run", 60);
        Files.writeString(actions, ACTIONS.replace("/buy", "/steal"));
        assertEquals("/buy", before.actions().all().get(0).path());
    }

    @Test
    void theCommandRefusesWhatWasNotAgreed() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream to = new PrintStream(err, true, StandardCharsets.UTF_8);
        String[] args = {"consistency", "check", "--actions", "a.yml", "--rules", "r.yml", "--agreed", "0".repeat(64)};
        assertEquals(ConsistencyCheck.STOPPED, ConsistencyCommand.run(args, dir, new ByteArrayInputStream("y\ny\n".getBytes(StandardCharsets.UTF_8)), to, to));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("changed after the yes"), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aQuestionSaysWhatItIs() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Approver a = new LineApprover(new BufferedReader(new StringReader("")), new PrintStream(out, true, StandardCharsets.UTF_8), List.of("Rule: stock"), "abc");
        assertFalse(a.approve(new ConsistencyCheck.Proposal(1, 60, java.time.Duration.ofSeconds(90), null)));
        assertTrue(out.toString(StandardCharsets.UTF_8).strip().endsWith(",\"about\":{\"kind\":\"tests\",\"seconds\":90}}"), out.toString(StandardCharsets.UTF_8));
    }

    /** The program that shows the page makes the same checksum from what it showed. */
    @Test
    void theChecksumIsMadeOfExactlyTheseParts() throws Exception {
        String a = Files.readString(actions).replace("\r\n", "\n");
        String r = Files.readString(rules).replace("\r\n", "\n");
        assertEquals(PostgresReset.sha("check 1\n60\n3:run\n" + a.length() + ":" + a + "\n" + r.length() + ":" + r + "\n-\n"), Locked.read(actions, rules, null, "run", 60).checksum());
    }

    private static boolean ask(String typed, ByteArrayOutputStream out) {
        Approver a = new LineApprover(new BufferedReader(new StringReader(typed)), new PrintStream(out, true, StandardCharsets.UTF_8), List.of("Rule: stock"), "abc");
        return a.approve(() -> "Go on? [y/n] ");
    }

    @Test
    void onlyTheRightAnswerToThisQuestionIsAYes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ask("yes 1 abc\n", out));
        assertEquals("DEVBUDDY ASKS {\"number\":1,\"question\":\"Go on?\",\"yes\":\"Yes, run exactly this\",\"covers\":[\"Rule: stock\"],\"checksum\":\"abc\"}", out.toString(StandardCharsets.UTF_8).strip());
        for (String no : List.of("", "y\n", "yes\n", "yes 2 abc\n", "yes 1 other\n", "no\n", "\nyes 1 abc\n")) assertFalse(ask(no, new ByteArrayOutputStream()), no);
    }
}
