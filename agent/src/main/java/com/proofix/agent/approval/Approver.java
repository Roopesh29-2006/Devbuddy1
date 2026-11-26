package com.proofix.agent.approval;

import java.time.Duration;
import java.util.List;

/**
 * Asks the person before every load test. Our tool code calls it, never the model: a test runs
 * only on a yes. Console y/n in real use ({@link ConsoleApprover}), scripted in tests.
 */
public interface Approver {

    /** What the agent wants to run, and the question shown for it. */
    record Proposal(String page, List<Integer> levels, int secondsPerLevel, Duration estimate) {
        public Proposal {
            levels = List.copyOf(levels);
        }

        /** "Run a step-up test on POST /checkout: 10, 25, 50 users, 30 s each (about 1 min 49 s)? [y/n] " */
        public String question() {
            StringBuilder s = new StringBuilder("Run a step-up test on ").append(page).append(": ");
            for (int i = 0; i < levels.size(); i++) {
                if (i > 0) s.append(", ");
                s.append(levels.get(i));
            }
            return s.append(levels.size() == 1 && levels.get(0) == 1 ? " user, " : " users, ").append(secondsPerLevel)
                    .append(" s each (about ").append(roughly(estimate)).append(")? [y/n] ").toString();
        }
    }

    /** True to run the test. */
    boolean approve(Proposal proposal);

    /** "45 s", "2 min 10 s", "10 min". */
    static String roughly(Duration d) {
        long s = Math.max(0, d.toSeconds());
        if (s < 60) return s + " s";
        return s % 60 == 0 ? (s / 60) + " min" : (s / 60) + " min " + (s % 60) + " s";
    }
}
