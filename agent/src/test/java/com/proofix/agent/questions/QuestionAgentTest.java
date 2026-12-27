package com.proofix.agent.questions;

import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedLlm;
import com.proofix.agent.chats.Redact;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.Test;

import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The agent with a scripted AI: no network, no waiting. */
class QuestionAgentTest {

    private final ScriptedLlm ai = new ScriptedLlm();
    private final FakeClock clock = new FakeClock();
    private final List<String> told = new ArrayList<>();
    private final List<Duration> waits = new ArrayList<>();
    private final List<String> live = new ArrayList<>();
    private Predicate<String> secret = t -> false;

    private static List<FactSheet> pages(int n) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> QuestionCheckTest.sheet("P" + i)).toList();
    }

    private QuestionAgent.Outcome run(List<FactSheet> pages, boolean namesOnly) {
        return new QuestionAgent(ai, "some-model", d -> {
            waits.add(d);
            clock.advance(d);
        }, Schedulers.computation(), clock, clock.instant().plus(Duration.ofMinutes(4)), told::add, secret, new Redact("canary")).run(pages, namesOnly, q -> live.add(q.id()));
    }

    private static String pick(int... pages) {
        return "{\"suspicious\":[" + String.join(",", IntStream.of(pages).mapToObj(p -> "{\"page\":\"P" + p + "\",\"fact\":\"P" + p + ".F3\",\"why\":\"It makes 52 database calls.\"}").toList())
                + "],\"healthy\":[]}";
    }

    private static String ask(int page, int questions) {
        return "{\"questions\":[" + String.join(",", java.util.Collections.nCopies(questions, "{\"side\":\"input\",\"question\":\"What happens with more data?\",\"who\":\"People with much data\",\"fact\":\"P"
                + page + ".F3\",\"move\":\"none\",\"try\":[]}")) + "]}";
    }

    @Test
    void itPicksAsksAndMarksTheBest() {
        ai.reply(pick(1, 2)).reply("```json\n" + ask(1, 5) + "\n```").reply(ask(2, 2)).reply("{\"best\":[\"Q4\",\"Q1\",\"Q99\",\"Q4\"]}");
        QuestionAgent.Outcome o = run(pages(3), false);
        assertNull(o.trouble());
        assertEquals(List.of("Q1", "Q2", "Q3", "Q4", "Q5"), live, "at most 3 for each page, each at once");
        assertEquals(List.of("Q4", "Q1"), o.best().stream().map(Question::id).toList());
        assertFalse(o.bestByCode());
        assertEquals(4, o.calls());
        assertEquals("some-model", o.model());
        assertFalse(o.tokensComplete(), "the scripted AI gives no tokens, and that is said");
    }

    @Test
    void atMostFivePagesAndTenCalls() {
        ai.reply(pick(1, 2, 3, 4, 5, 6, 7));
        for (int i = 0; i < 20; i++) ai.reply("nonsense");
        QuestionAgent.Outcome o = run(pages(8), false);
        assertEquals(5, o.picked().size());
        assertTrue(ai.requests.size() <= CallLimit.MOST, ai.requests.size() + " calls");
        assertEquals(ai.requests.size(), o.calls());
        assertTrue(o.questions().isEmpty());
        assertTrue(o.rejected().stream().anyMatch(r -> r.reason().contains("not one JSON object")));
    }

    /** Seen on FlaskBB: five pages, five empty lists, and nothing told the person. */
    @Test
    void anEmptyAnswerIsListed() {
        ai.reply(pick(1)).reply("{\"questions\":[]}");
        QuestionAgent.Outcome o = run(pages(1), false);
        assertEquals(List.of("the AI wrote no question for this page"), o.rejected().stream().map(Question.Rejected::reason).toList());
        assertEquals(2, o.calls());
    }

    /** The AI may name a page as it reads it; a page that doesn't exist, or a name two pages share, is refused. */
    @Test
    void aPageMayBeGivenByItsName() {
        String name = "{\"suspicious\":[{\"page\":\"GET /carts/<cart_id>/summary\",\"fact\":\"P1.F3\",\"why\":\"It makes 52 database calls.\"}],\"healthy\":[]}";
        ai.reply(name).reply(ask(1, 1)).reply("{\"best\":[\"Q1\"]}");
        assertEquals(1, run(pages(1), false).questions().size());
        ai.reply(name);
        QuestionAgent.Outcome two = run(pages(2), false);
        assertEquals(0, two.picked().size());
        assertEquals("GET /carts/<cart_id>/summary", two.rejected().get(0).page());
    }

    @Test
    void anInventedFactGetsOneMoreTryAndIsListed() {
        ai.reply(pick(1)).reply(ask(9, 1)).reply(ask(1, 1)).reply("{\"best\":[\"Q1\"]}");
        QuestionAgent.Outcome o = run(pages(1), false);
        assertEquals(1, o.questions().size());
        assertEquals("its fact P9.F3 belongs to another page", o.rejected().get(0).reason());
        assertTrue(ScriptedLlm.contentsText(ai.requests.get(2)).contains("belongs to another page"));
    }

    @Test
    void aPageWithABadReasonGetsTheFactAsItsReason() {
        ai.reply("{\"suspicious\":[{\"page\":\"P1\",\"fact\":\"P1.F3\",\"why\":\"It crashed.\"},{\"page\":\"P2\",\"fact\":\"P7.F1\",\"why\":\"I feel it.\"}],\"healthy\":[{\"page\":\"P3\",\"fact\":\"P3.F1\",\"why\":\"It takes 140 ms.\"}]}")
                .reply(ask(1, 1)).reply("{\"best\":[\"Q1\"]}");
        QuestionAgent.Outcome o = run(pages(3), false);
        assertEquals(List.of("database calls per request: 52"), o.picked().stream().map(QuestionAgent.Picked::why).toList(), "a page without a real fact is not picked");
        assertEquals(List.of("P3"), o.healthy().stream().map(p -> p.page().id()).toList());
        assertEquals(2, o.rejected().size());
    }

    /** Google's "too many requests" is not an answer of the AI: wait, say so, go on. Each request still counts. */
    @Test
    void tooManyRequestsMeansWaiting() {
        ai.fail(new ClientException(429, "RESOURCE_EXHAUSTED", "quota")).reply(pick(1)).reply(ask(1, 1)).reply("{\"best\":[\"Q1\"]}");
        QuestionAgent.Outcome o = run(pages(1), false);
        assertNull(o.trouble());
        assertEquals(List.of(QuestionAgent.BUSY_WAIT), waits);
        assertTrue(told.get(0).startsWith("Google says: too many requests."), told.toString());
        assertEquals(List.of(), o.rejected(), "not a bad answer");
        assertEquals(4, o.calls());
        assertEquals(1, o.busyAnswers());
    }

    @Test
    void whatWasFoundStaysWhenGoogleTurnsRequestsAway() {
        ai.reply(pick(1, 2)).reply(ask(1, 2));
        for (int i = 0; i < 5; i++) ai.fail(new ClientException(429, "RESOURCE_EXHAUSTED", "quota"));
        QuestionAgent.Outcome o = run(pages(2), false);
        assertTrue(o.busy());
        assertEquals(2, o.questions().size());
        assertTrue(o.bestByCode());
        assertEquals(5, o.calls());
    }

    @Test
    void noInternetAWrongKeyAndSilenceAreSaid() {
        ai.fail(new RuntimeException(new UnknownHostException("generativelanguage.googleapis.com")));
        assertEquals("DevBuddy can't reach Google's AI. Is there an internet connection?", run(pages(1), false).trouble());
        ai.fail(new ClientException(403, "PERMISSION_DENIED", "no canary here"));
        String no = run(pages(1), false).trouble();
        assertTrue(no.startsWith("Gemini rejected the key in GOOGLE_API_KEY"), no);
        assertFalse(no.contains("canary"));
        for (int i = 0; i < 9; i++) ai.fail(new ServerException(503, "UNAVAILABLE", "busy"));
        QuestionAgent.Outcome o = run(pages(1), false);
        assertEquals("Google's AI doesn't answer right now.", o.trouble());
        assertEquals(3, o.calls());
    }

    @Test
    void aTextWithASecretIsNeverSent() {
        secret = t -> t.contains("cart_id");
        QuestionAgent.Outcome o = run(pages(1), false);
        assertEquals(0, ai.requests.size());
        assertEquals(0, o.calls());
        assertTrue(o.trouble().contains("Nothing was sent"));
    }

    @Test
    void theTimeIsKept() {
        ai.reply(pick(1));
        clock.advance(Duration.ofMinutes(1));
        QuestionAgent late = new QuestionAgent(ai, "m", d -> { }, Schedulers.computation(), clock, clock.instant().plusSeconds(20), told::add, secret, new Redact(null));
        assertEquals("The time is up.", late.run(pages(1), false, q -> { }).trouble());
        assertEquals(0, ai.requests.size());
    }

    @Test
    void withNamesOnlyNoFactLeaves() {
        ai.reply("{\"suspicious\":[{\"page\":\"P1\"}],\"healthy\":[]}").reply("{\"questions\":[{\"side\":\"input\",\"question\":\"What happens with 500 lines?\",\"who\":\"People\",\"fact\":\"\",\"move\":\"none\",\"try\":[500]}]}")
                .reply("{\"best\":[\"Q1\"]}");
        QuestionAgent.Outcome o = run(pages(1), true);
        assertEquals(1, o.questions().size());
        for (String s : o.sent()) assertFalse(s.contains("P1.F3\"") || s.contains("52"), s);
        assertTrue(o.sent().get(0).contains("GET /carts/<cart_id>/summary"));
    }
}
