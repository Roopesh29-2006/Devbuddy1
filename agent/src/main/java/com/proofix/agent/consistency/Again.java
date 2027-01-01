package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Before.Did;
import com.proofix.agent.consistency.Before.Kind;
import com.proofix.agent.consistency.Before.Outcome;
import com.proofix.agent.consistency.Before.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Compares one test before and after a change. Only code decides. Nothing here ever says that a problem is gone for sure: only what was not found again, in how many tries. */
final class Again {
    private Again() {}

    /** In the order in which they are shown. */
    enum Word {
        WORSE("This got worse after your change"),
        STOPPED("This action stopped working"),
        STILL("Still there"),
        OTHER("Still a problem, but another one than before"),
        NOW("There is a problem now; before, this was not known"),
        COULD_NOT("Couldn't check"),
        CAN_NOT("Can't compare"),
        NOT_FOUND("Not found again in %d tries"),
        NEW_FINE("No problem found in %d tries; before, this was not known"),
        STILL_FINE("No problem before, and none found now in %d tries");

        final String words;

        Word(String words) {
            this.words = words;
        }

        boolean problem() {
            return ordinal() <= NOW.ordinal();
        }

        /** Only then there is a result that a later check can be compared with. */
        boolean compared() {
            return problem() && this != STOPPED || ordinal() >= NOT_FOUND.ordinal();
        }
    }

    /** {@code after}: what the new tries gave, or null when there were none. {@code notes}: sentences for the person. */
    record Verdict(Test before, Word word, Outcome after, List<String> notes) {
        String words() {
            return String.format(word.words, after == null ? 0 : after.overlapped());
        }
    }

    /** With so many good tries, a problem that is as frequent as before would stay away by luck in less than 1 of 100 times. */
    static final double LUCK = 0.01;
    static final int FEWEST = 10;
    static final int MOST_RUNS = 600;

    /** How many tries must overlap before "not found" says anything. */
    static int needed(Test before) {
        Outcome o = before.outcome();
        if (!o.problem()) return Math.max(FEWEST, o.overlapped() / 2);
        if (o.wrong() >= o.overlapped()) return FEWEST;
        return Math.max(FEWEST, (int) Math.ceil(Math.log(LUCK) / Math.log(1 - (double) o.wrong() / o.overlapped())));
    }

    /** As many as before, and more for a rare problem; some of them will not overlap. */
    static int runs(Test before, int usual) {
        if (!before.outcome().problem()) return usual;
        double overlap = before.done() == 0 ? 1 : (double) before.outcome().overlapped() / before.done();
        return Math.min(MOST_RUNS, Math.max(usual, (int) Math.ceil(needed(before) / Math.max(0.1, overlap) * 1.1)));
    }

    /**
     * What an action did before, alone, and doesn't do any more; empty when it does all of it. {@code there}: the tables of the new code.
     * A table that is gone is another matter: then nothing can be compared.
     */
    static List<String> lost(Did before, Did now, Set<String> there) {
        List<String> out = new ArrayList<>();
        before.rows().forEach((table, more) -> {
            if (!there.contains(table)) return;
            Long rows = now.rows().get(table);
            if (rows == null) out.add("it no longer saves anything in the table " + table);
            else if (more > 0 && rows <= 0) out.add("it no longer adds anything to the table " + table);
        });
        return out;
    }

    /** {@code after}: of the new tries. {@code normal}: rules that the person called normal with one of the two actions. */
    static Verdict judge(Test before, Test after, Set<String> normal) {
        Outcome was = before.outcome();
        Outcome now = after.outcome();
        List<String> notes = new ArrayList<>();
        // A rule that breaks without any overlap moves what is right: the tries would then look fine.
        Set<String> anyway = new TreeSet<>(after.anyway());
        anyway.removeAll(before.anyway());
        anyway.removeAll(normal);
        if (!anyway.isEmpty()) {
            notes.add("Now this breaks even when the two are done one after the other: " + quoted(anyway) + ".");
            return new Verdict(before, was.known() ? Word.WORSE : Word.NOW, now, notes);
        }
        if (before.inOrder() != null && after.inOrder() != null && !before.inOrder().equals(after.inOrder())) {
            notes.add("Done one after the other, the two now save something else than before. Look whether that is what you wanted.");
        }
        if (now.problem()) {
            Word w = !was.known() ? Word.NOW : !was.problem() ? Word.WORSE : was.kind() == now.kind() ? Word.STILL : Word.OTHER;
            return new Verdict(before, w, now, notes);
        }
        if (!now.known()) return new Verdict(before, Word.COULD_NOT, now, notes);
        int needed = needed(before);
        if (now.overlapped() < needed) {
            notes.add("Only " + now.overlapped() + " of " + after.done() + " tries overlapped; " + needed + " are needed to say anything.");
            return new Verdict(before, Word.COULD_NOT, now, notes);
        }
        if (now.kind() == Kind.LOOK) notes.add("Look at this: the data was right, but a page was not a usual one in " + now.wrong() + " of " + now.overlapped() + " tries.");
        return new Verdict(before, was.problem() ? Word.NOT_FOUND : was.known() ? Word.STILL_FINE : Word.NEW_FINE, now, notes);
    }

    static String quoted(java.util.Collection<String> names) {
        return "\"" + String.join("\", \"", names) + "\"";
    }
}
