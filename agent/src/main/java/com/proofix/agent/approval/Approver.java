package com.proofix.agent.approval;

import java.time.Duration;
import java.util.List;

/**
 * Asks the person before every load test and every experiment. Our tool code calls it, never the
 * model: it runs only on a yes. Console y/n in real use ({@link ConsoleApprover}), scripted in tests.
 */
public interface Approver {

    /** Something to ask: the question shown, ending in "[y/n] ". */
    interface Ask {
        String question();
    }

    /** A step-up test the agent wants to run, and the question shown for it. */
    record Proposal(String page, List<Integer> levels, int secondsPerLevel, Duration estimate) implements Ask {
        public Proposal {
            levels = List.copyOf(levels);
        }

        /** "Run a step-up test on POST /orders: 10, 25, 50 users, 30 s each (about 1 min 49 s)? [y/n] " */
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

    /**
     * A setting experiment: restart the app with {@code setting = value} (now {@code current}), re-run the
     * baseline's step-up, restart it back.
     */
    record ExperimentProposal(String setting, int value, int current, List<Integer> levels, int secondsPerLevel,
                              Duration estimate) implements Ask {
        public ExperimentProposal {
            levels = List.copyOf(levels);
        }

        /** "Restart your app with ... = 50 (now 10), re-run the same test (10, 25 users, 30 s each, about 1 min 9 s), then restart it back to 10? [y/n] " */
        @Override
        public String question() {
            StringBuilder s = new StringBuilder("Restart your app with ").append(setting).append(" = ").append(value)
                    .append(" (now ").append(current).append("), re-run the same test (");
            for (int i = 0; i < levels.size(); i++) {
                if (i > 0) s.append(", ");
                s.append(levels.get(i));
            }
            return s.append(levels.size() == 1 && levels.get(0) == 1 ? " user, " : " users, ").append(secondsPerLevel)
                    .append(" s each, about ").append(roughly(estimate)).append("), then restart it back to ").append(current)
                    .append("? [y/n] ").toString();
        }
    }

    /** True to go ahead. */
    boolean approve(Ask ask);

    /** "45 s", "2 min 10 s", "10 min". */
    static String roughly(Duration d) {
        long s = Math.max(0, d.toSeconds());
        if (s < 60) return s + " s";
        return s % 60 == 0 ? (s / 60) + " min" : (s / 60) + " min " + (s % 60) + " s";
    }
}
