package com.proofix.agent.questions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Code, not the AI, decides what may be shown. */
class QuestionCheckTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static FactSheet sheet(String id) {
        return new FactSheet(id, "GET /carts/<int:cart_id>/summary", "GET /carts/<cart_id>/summary", List.of(
                new Fact(id + ".F1", Fact.Kind.TIME, "time with 1 user", Map.of("ms", 140, "slowestMs", 180, "requests", 36), null),
                new Fact(id + ".F2", Fact.Kind.TIME, "time with 10 users", Map.of("ms", 610, "slowestMs", 900, "requests", 80), null),
                new Fact(id + ".F3", Fact.Kind.DB_CALLS, "database calls per request", Map.of("count", 52), null),
                new Fact(id + ".F5", Fact.Kind.DB_TIME, "in the database, per request with 10 users", Map.of("ms", 107), null),
                new Fact(id + ".F6", Fact.Kind.CALCULATING, "calculating, per request with 1 user", Map.of("ms", 75, "requests", 20), null),
                new Fact(id + ".F4", Fact.Kind.WAITING, "waiting for a free database connection", Map.of(), null)));
    }

    private static Map<String, Object> q(Object... change) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("side", "database", "question", "What happens to the 52 database calls when a cart has 500 lines?",
                "who", "People with a large cart", "fact", "P1.F3", "move", "none", "try", List.of(500)));
        for (int i = 0; i < change.length; i += 2) m.put((String) change[i], change[i + 1]);
        return m;
    }

    private static QuestionCheck.Judged judge(Map<String, Object> q) {
        return QuestionCheck.question(JSON.valueToTree(q), "Q1", sheet("P1"), false);
    }

    private static String no(Object... change) {
        QuestionCheck.Judged j = judge(q(change));
        assertNull(j.question(), String.valueOf(j.question()));
        return j.rejected().reason();
    }

    @Test
    void aGoodQuestionIsTakenAndItsNumberToTryIsMarked() {
        Question q = judge(q()).question();
        assertNotNull(q);
        assertEquals("What happens to the 52 database calls when a cart has 500 (to try) lines?", q.text());
        assertEquals("P1.F3", q.fact().id());
        assertEquals("no test yet", q.move().text);
        assertEquals(Question.Move.MORE_USERS, judge(q("move", "More users")).question().move());
        assertEquals(Question.Move.NONE, judge(q("move", "delete the database")).question().move(), "a test DevBuddy doesn't have is no test yet");
    }

    @Test
    void aFactMustExistBeMeasuredAndBelongToThePage() {
        assertEquals("its fact P1.F9 doesn't exist", no("fact", "P1.F9"));
        assertEquals("its fact P2.F3 belongs to another page", no("fact", "P2.F3"));
        assertEquals("its fact P1.F4 was not measured", no("fact", "P1.F4"));
        assertEquals("it names no fact", no("fact", ""));
        assertEquals("its fact because I say so, re... doesn't exist", no("fact", "because I say so, really"));
    }

    @Test
    void anInventedNumberIsRefused() {
        assertEquals("its number 500 was not measured and is not marked as one to try", no("try", List.of()));
        assertEquals("its number 90% was not measured and is not marked as one to try", no("question", "What happens when 90% of the time is waiting?"));
        assertEquals("its number 7 was not measured and is not marked as one to try", no("who", "7 people"));
        assertTrue(no("question", "What happens when a hundred people come?").contains("number as a word"));
        assertNotNull(judge(q("question", "What happens when hundreds of people click twice?")).question(), "a way to speak");
        assertNotNull(judge(q("question", "Why does it take 610 ms with 10 users, and what comes next?")).question());
    }

    /** A count is measured, also when the AI says "50 times" or lists it as a number to try; a comparison is not a count. */
    @Test
    void aMeasuredCountIsNotOneToTry() {
        assertEquals("What if the same call comes 52 times?", judge(q("question", "What if the same call comes 52 times?", "try", List.of(52))).question().text());
        assertEquals("What if more than 10 users come?", judge(q("question", "What if more than 10 users come?", "try", List.of(10))).question().text());
        assertEquals("What if 80 (to try) users come?", judge(q("question", "What if 80 users come?", "try", List.of(80))).question().text(), "80 requests were counted, not 80 users");
        assertTrue(no("question", "Why is it 52 times slower?", "try", List.of()).contains("52 times"));
        assertTrue(no("question", "Why is it 52 times as long?", "try", List.of()).contains("52 times"));
        assertTrue(no("question", "Why does it repeat 51 times?", "try", List.of()).contains("51 times"));
    }

    /** Seen with the real AI: 52 calls were measured, and "52 users" looked measured too. */
    @Test
    void aCountOfCallsIsNoNumberOfUsers() {
        assertEquals("What if 10 users grow to 52 (to try) users?", judge(q("question", "What if 10 users grow to 52 users?", "try", List.of(52))).question().text());
        assertEquals("its number 52 was not measured and is not marked as one to try", no("question", "What if 52 users come?", "try", List.of()));
        assertEquals("its number 52 was not measured and is not marked as one to try", no("question", "What if 52 more people come?", "try", List.of()));
        assertEquals("What if 610 ms grow to 900 ms and then to 4000 ms (to try)?",
                judge(q("question", "What if 610 ms grow to 900 ms and then to 4000 ms?", "try", List.of(610, 900, 4000))).question().text());
    }

    /** Seen with the real AI: "1534 ms is spent in the database" was the slowest time of the page. */
    @Test
    void aTimeBelongsToWhatItWasMeasuredFor() {
        String other = "its number 900 ms was measured for something else on this page";
        assertEquals(other, no("question", "What happens when more users come and 900 ms is spent in the database?"));
        assertEquals(other, no("question", "What if calculating takes 900 ms?", "try", List.of(900)), "marking it doesn't help");
        assertEquals("its number 107 ms was measured for something else on this page", no("question", "What if the page takes 107 ms?"));
        for (String good : List.of("What if 107 ms go to the database, and the page takes 900 ms?", "What if calculating takes 75 ms and more users come?",
                "What if people wait 900 ms?", "What if the database is asked more, because the page already takes 610 ms?")) {
            assertNotNull(judge(q("question", good, "try", List.of())).question(), good);
        }
        assertEquals("What if the database needs 3000 ms (to try)?", judge(q("question", "What if the database needs 3000 ms?", "try", List.of(3000))).question().text());
        assertEquals(other, QuestionCheck.reason("It spends 900 ms in the database.", "P1.F5", sheet("P1")));
    }

    /** Nothing was tested, so nothing broke, held or is safe. */
    @Test
    void aResultIsNeverClaimed() {
        String result = "it says that something broke, held or is safe, and nothing was tested";
        assertEquals(result, no("question", "The page broke. What now?"));
        assertEquals(result, no("question", "Why did it crash? Who held the connection?"));
        assertEquals(result, no("who", "Nobody, it is safe"));
        assertEquals("it says slow or fast, and its fact is not a time", no("question", "This page is slow. What happens with more people?"));
        assertNotNull(judge(q("question", "This page is slow. What happens with more people?", "fact", "P1.F2")).question());
        assertNotNull(judge(q("question", "Will it break when a cart has 500 lines?")).question(), "a question may ask");
        assertTrue(no("question", "Some requests failed. What now?").contains("failed"));
    }

    @Test
    void theShapeIsChecked() {
        assertEquals("it names none of the five sides", no("side", "network"));
        assertEquals("it is not a question", no("question", "Add an index."));
        assertEquals("it doesn't say who gets hurt", no("who", " "));
        assertEquals("it is too long", no("question", "a".repeat(500) + "?"));
    }

    @Test
    void aReasonFollowsTheSameRules() {
        FactSheet s = sheet("P1");
        assertNull(QuestionCheck.reason("It makes 52 database calls for one page.", "P1.F3", s));
        assertNotNull(QuestionCheck.reason("It makes 60 database calls.", "P1.F3", s));
        assertNotNull(QuestionCheck.reason("It holds up well.", "P1.F1", s));
        assertNotNull(QuestionCheck.reason("Reduce the number of calls.", "P1.F3", s));
    }

    /** Without facts, to compare, only the numbers and the claims are checked. */
    @Test
    void withNamesOnlyNoFactIsAsked() {
        QuestionCheck.Judged j = QuestionCheck.question(JSON.valueToTree(q("fact", "", "question", "What happens with 500 lines?")), "Q1", sheet("P1").nameOnly(), true);
        assertEquals("none: the AI got page names only", j.question().json().get("fact"));
        assertNull(QuestionCheck.question(JSON.valueToTree(q("fact", "")), "Q1", sheet("P1").nameOnly(), true).question(), "52 is not known without facts");
    }
}
