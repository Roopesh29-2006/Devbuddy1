package com.proofix.agent.ui;

import com.proofix.agent.approval.Approver;

import java.io.PrintStream;
import java.time.Clock;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * In page mode every approval comes only from the page's buttons: the question goes out as an
 * {@code approval} event (an id, its kind: test, experiment, proof, questions or install, and the exact question text) and the
 * chat waits until {@code /approve} answers it. The first answer counts; a second is ignored. Ending the
 * chat answers a waiting question with no. The terminal only says that an answer is awaited in the page.
 */
public final class UiApprover implements Approver {

    private final UiEvents events;
    private final PrintStream terminal;
    private final Clock clock;
    private final Map<String, CompletableFuture<Boolean>> open = new ConcurrentHashMap<>();
    private int next;
    private volatile boolean closed;

    public UiApprover(UiEvents events, PrintStream terminal, Clock clock) {
        this.events = events;
        this.terminal = terminal;
        this.clock = clock;
    }

    static String kind(Ask ask) {
        if (ask instanceof ExperimentProposal || ask instanceof com.proofix.agent.polyglot.PoolTest.Proposal) return "experiment";
        if (ask instanceof ProofProposal || ask instanceof com.proofix.agent.polyglot.RepoProof.Proposal) return "proof";
        if (ask instanceof InstallProposal) return "install";
        if (ask instanceof com.proofix.agent.questions.QuestionRun.Proposal) return "questions";
        return "test";
    }

    @Override
    public boolean approve(Ask ask) {
        if (closed) return false;
        String id;
        CompletableFuture<Boolean> answer = new CompletableFuture<>();
        synchronized (this) {
            id = "a" + (++next);
            open.put(id, answer);
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("kind", kind(ask));
        e.put("question", ask.question().strip());
        events.emit("approval", e);
        terminal.println("Waiting for your answer in the page.");
        terminal.flush();
        if (closed) answer(id, false);
        boolean yes;
        try {
            yes = answer.get();
        } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
            yes = false;
        } catch (ExecutionException x) {
            yes = false;
        }
        terminal.println(yes ? "You said yes in the page." : "You said no in the page.");
        terminal.flush();
        return yes;
    }

    /** The page's answer to question {@code id}: true when it counted (the first answer to an open question). */
    public boolean answer(String id, boolean yes) {
        CompletableFuture<Boolean> f = open.remove(id);
        if (f == null || !f.complete(yes)) return false;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("yes", yes);
        e.put("at", LocalTime.now(clock).format(DateTimeFormatter.ofPattern("HH:mm")));
        events.emit("answered", e);
        return true;
    }

    /** The chat is ending: every waiting question is answered no, and later ones are not asked. */
    public void close() {
        closed = true;
        for (String id : open.keySet().toArray(String[]::new)) answer(id, false);
    }
}
