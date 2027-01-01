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

        /** What the button for a yes says, where there is one. */
        default String yes() {
            return "Yes, run exactly this";
        }

        /** What a program that shows the question needs to know of it, such as its kind; the person reads {@link #question}. */
        default java.util.Map<String, Object> about() {
            return java.util.Map.of();
        }
    }

    /** A step-up test the agent wants to run, and the question shown for it. */
    record Proposal(String page, List<Integer> levels, int secondsPerLevel, Duration estimate) implements Ask {
        public Proposal {
            levels = List.copyOf(levels);
        }

        /** "Run a step-up test on POST /accounts: 10, 25, 50 users, 30 s each (about 1 min 49 s)? [y/n] " */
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

    /**
     * A fix proof: {@code what} ("branch fix/x" or "commit 1a2b3c4") against the current code ({@code before},
     * a short commit id), the change's summary and flags, and the plan: tests on both (when {@code tests}),
     * an app start for each copy, the answer check of {@code page}, and the same step-up twice.
     */
    record ProofProposal(String what, String before, String change, List<String> flags, boolean tests, String page,
                         List<Integer> levels, int secondsPerLevel, Duration estimate) implements Ask {
        public ProofProposal {
            flags = List.copyOf(flags);
            levels = List.copyOf(levels);
        }

        /** "Prove branch fix/x against your current code (abc1234)? 2 files changed (+14 -9). DevBuddy will: ... [y/n] " */
        @Override
        public String question() {
            return "Prove " + what + " against your current code (" + before + ")? " + body() + " [y/n] ";
        }

        /** The same, as a statement ({@code --prove}: the command itself is the consent). */
        public String statement() {
            return "Proving " + what + " against your current code (" + before + "). " + body();
        }

        private String body() {
            StringBuilder s = new StringBuilder(change).append('.');
            if (!flags.isEmpty()) s.append(" Note: ").append(String.join("; ", flags)).append('.');
            s.append(" DevBuddy will: ");
            s.append(tests ? "run your tests on both, " : "not run your tests (no --test-cmd), ");
            s.append("restart your app on each, check ").append(page).append(" answers, and run the same test (");
            for (int i = 0; i < levels.size(); i++) {
                if (i > 0) s.append(", ");
                s.append(levels.get(i));
            }
            s.append(levels.size() == 1 && levels.get(0) == 1 ? " user, " : " users, ").append(secondsPerLevel)
                    .append(" s each) twice, about ").append(roughly(estimate))
                    .append(" of testing plus builds and starts. Your folder is not changed.");
            return s.toString();
        }
    }

    /**
     * A rate test: {@code pages} in turn at doubling request rates ({@code rates}) up to the target, {@code secondsPerLevel}
     * each, at most {@code estimate}; {@code warnings} (write pages) are shown first.
     */
    /** {@code headroom}: the rates past the target, run only if the target is met with no breaking point. */
    record RateProposal(List<String> pages, List<Integer> rates, int secondsPerLevel, Duration estimate, List<String> warnings,
                        List<Integer> headroom) implements Ask {
        public RateProposal {
            pages = List.copyOf(pages);
            rates = List.copyOf(rates);
            warnings = List.copyOf(warnings);
            headroom = List.copyOf(headroom);
        }

        public RateProposal(List<String> pages, List<Integer> rates, int secondsPerLevel, Duration estimate, List<String> warnings) {
            this(pages, rates, secondsPerLevel, estimate, warnings, List.of());
        }

        /** "Run a rate test on 3 pages (GET /a, ...): 25, 50, 100 requests per second, 30 s each (at most about 2 min)? [y/n] " */
        @Override
        public String question() {
            StringBuilder s = new StringBuilder();
            for (String w : warnings) s.append(w).append(' ');
            s.append("Run a rate test on ").append(pages.size()).append(pages.size() == 1 ? " page (" : " pages (");
            s.append(String.join(", ", pages.subList(0, Math.min(4, pages.size()))));
            if (pages.size() > 4) s.append(", ...");
            s.append("): ");
            for (int i = 0; i < rates.size(); i++) {
                if (i > 0) s.append(", ");
                s.append(rates.get(i));
            }
            s.append(" requests per second");
            if (!headroom.isEmpty()) {
                s.append(", then ").append(headroom.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")))
                        .append(" if the target is met (headroom)");
            }
            return s.append(", ").append(secondsPerLevel).append(" s each, stopping at the breaking point (at most about ")
                    .append(roughly(estimate)).append(")? [y/n] ").toString();
        }
    }

    /** Tracing packages for {@code what} ("Python 3.11") into DevBuddy's own folder {@code into}. */
    record InstallProposal(String what, int packages, List<String> names, String from, String size, String into) implements Ask {
        public InstallProposal {
            names = List.copyOf(names);
        }

        @Override
        public String question() {
            boolean all = names.size() == packages;
            return "Install DevBuddy's tracing packages for " + what + "? " + packages + " packages from " + from + ", about " + size
                    + ", with fixed versions and checksums" + (all ? ": " : "; the main ones: ") + String.join(", ", names)
                    + ". They go into DevBuddy's own folder (" + into + "). Your project and its packages are not changed. "
                    + "Without them DevBuddy can only time your pages. [y/n] ";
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
