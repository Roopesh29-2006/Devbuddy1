package com.proofix.agent.consistency;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.consistency.Actions.Pair;
import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.PairRunner.Result;
import com.proofix.agent.polyglot.IsolatedCopy;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.polyglot.PolyglotAnalyzer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code devbuddy consistency check}: finds data that is wrong only when two people act at the same moment, on a safe copy of
 * a Flask or Django app, with its SQLite database or, with {@code --postgres}, a private PostgreSQL server. Asks before the copy and again, with the measured time, before the check. Uses no AI.
 */
public final class ConsistencyCommand {
    private ConsistencyCommand() {}

    public static final String USAGE = "usage: devbuddy consistency check --actions <file> --rules <file> [--repo <path>] [--start \"<command>\"] [--postgres <file>] [--quick]";
    static final int CLEAN = 0;
    static final int STOPPED = 1;
    static final int WRONG_USE = 2;
    static final int NOT_CLEAN = 4;

    /** The question before the check itself. */
    record Proposal(int pairs, int runs, Duration estimate) implements Approver.Ask {
        @Override
        public String question() {
            return "Check " + pairs + (pairs == 1 ? " pair" : " pairs") + " of actions, " + runs + " overlapped runs each, in the copy? About " + Approver.roughly(estimate)
                    + ", measured by doing every pair once; longer when the app makes requests wait for its database. [y/n] ";
        }
    }

    public static int run(String[] args, Path cwd, InputStream in, PrintStream out, PrintStream err) {
        Map<String, String> given = new LinkedHashMap<>();
        boolean quick = false;
        if (args.length < 2 || !args[1].equals("check")) return usage(err, "only \"check\" is known");
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--quick")) quick = true;
            else if (List.of("--actions", "--rules", "--repo", "--start", "--postgres").contains(args[i]) && i + 1 < args.length) given.put(args[i], args[++i]);
            else return usage(err, "unexpected or incomplete argument " + args[i]);
        }
        if (!given.containsKey("--actions") || !given.containsKey("--rules")) return usage(err, "--actions and --rules are needed");
        try (PolyglotRepoService service = new PolyglotRepoService()) {
            BufferedReader answers = new BufferedReader(new InputStreamReader(in, Charset.defaultCharset()));
            return check(service, cwd.resolve(given.getOrDefault("--repo", ".")).normalize(), given.getOrDefault("--start", ""), given.containsKey("--postgres") ? PostgresSetup.read(cwd.resolve(given.get("--postgres"))) : null, Actions.read(cwd.resolve(given.get("--actions"))),
                    Rules.read(cwd.resolve(given.get("--rules"))), quick ? PairRunner.QUICK_RUNS : PairRunner.RUNS, answers, out);
        } catch (Rules.Unusable | IsolatedCopy.Refused | ResetFailed | AngioException | IOException e) {
            err.println("consistency: " + (e instanceof IOException ? "the app's folder could not be read" : e.getMessage()));
            return STOPPED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return STOPPED;
        }
    }

    private static int usage(PrintStream err, String why) {
        err.println("consistency: " + why);
        err.println(USAGE);
        return WRONG_USE;
    }

    static int check(PolyglotRepoService service, Path repo, String start, PostgresSetup postgres, Actions actions, Rules rules, int runs, BufferedReader in, PrintStream out)
            throws Rules.Unusable, IsolatedCopy.Refused, ResetFailed, AngioException, IOException, InterruptedException {
        Approver approver = new ConsoleApprover(in, out);
        List<Pair> pairs = actions.pairs();
        out.println(pairs.size() + (pairs.size() == 1 ? " pair" : " pairs") + " of actions, " + runs + " overlapped runs each. DevBuddy first does every pair once in a copy of your app, "
                + "to measure how long the check takes, and then asks again.");
        List<String[]> people = actions.login() == null ? List.of() : List.of(account(1, in, out), account(2, in, out));
        try (IsolatedCopy copy = IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo), new IsolatedCopy.Request(start, "", postgres), approver, out::println, System.getenv())) {
            List<Map<String, String>> cookies = new ArrayList<>(List.of(Map.of(), Map.of()));
            for (int i = 0; i < people.size(); i++) { // one login for each start; both are in the saved state
                if (i > 0) copy.restart();
                cookies.set(i, copy.logIn(people.get(i)[0], people.get(i)[1], actions.login().page(), actions.login().members()));
                people.get(i)[1] = null;
            }
            if (!people.isEmpty()) {
                Person first = new Person(copy.baseUrl(), 1);
                first.cookies(cookies.get(0));
                Person.Said s = first.send(first.prepare(new Actions.Action("members", "GET", actions.login().members(), null, null, null, List.of(), true)));
                if (s.status() < 200 || s.status() > 299) throw new Rules.Unusable("the first login didn't survive a new start of the app, so two accounts can't be used here");
            }
            try (PairRunner runner = new PairRunner(postgres == null ? place(copy) : new PostgresPlace(copy), actions, rules, cookies.get(0), cookies.get(1), System.nanoTime())) {
                double ms = 0;
                for (Pair p : pairs) ms += Math.max(0, runner.estimateMs(p, runs));
                if (!approver.approve(new Proposal(pairs.size(), runs, Duration.ofMillis(Math.max(1000, (long) ms))))) {
                    out.println("Nothing was checked.");
                    return STOPPED;
                }
                List<Result> all = new ArrayList<>();
                for (Pair p : pairs) {
                    all.add(runner.run(p, runs));
                    copy.check();
                    out.println("  " + all.size() + " of " + pairs.size() + " done: " + p.name());
                }
                out.println();
                out.print(text(all, rules.names(), postgres != null));
                return all.stream().allMatch(Result::clean) ? CLEAN : NOT_CLEAN;
            }
        }
    }

    private static String[] account(int n, BufferedReader in, PrintStream out) throws IOException {
        java.io.Console console = System.console();
        out.print("Test account " + n + ", email or user name: ");
        out.flush();
        String name = in.readLine();
        String password;
        if (console != null) {
            char[] typed = console.readPassword("Test account %d, password (not shown): ", n);
            password = typed == null ? null : new String(typed);
        } else {
            out.print("Test account " + n + ", password: ");
            out.flush();
            password = in.readLine();
            out.println();
        }
        if (name == null || password == null) throw new IOException("no account");
        return new String[] {name.strip(), password};
    }

    static PairRunner.Place place(IsolatedCopy copy) {
        return new PairRunner.Place() {
            @Override
            public String baseUrl() {
                return copy.baseUrl();
            }

            @Override
            public void fits(Rules rules) throws ResetFailed, Rules.Unusable {
                rules.fits(databases());
            }

            @Override
            public Map<String, Checker.Reading> look(Rules rules) throws ResetFailed, Rules.Unusable {
                return rules.look(databases());
            }

            private List<Path> databases() throws ResetFailed {
                try {
                    return copy.databases();
                } catch (IOException e) {
                    throw new ResetFailed("the copy's database could not be found");
                }
            }

            @Override
            public PairRunner.Saved save() throws ResetFailed {
                try {
                    DatabaseReset saved = copy.save();
                    return new PairRunner.Saved() {
                        @Override
                        public void reset() throws ResetFailed {
                            saved.reset();
                        }

                        @Override
                        public void close() {
                            saved.close();
                        }
                    };
                } catch (IsolatedCopy.Refused e) {
                    throw new ResetFailed(e.getMessage());
                }
            }

            @Override
            public long lockedLines() {
                return copy.lockedLines();
            }
        };
    }

    private static int order(Result r) {
        if (r.notCovered() != null) return 5;
        if (r.count(Bucket.INCONSISTENT) > 0 && r.notReliable() == null) return 0;
        if (r.count(Bucket.HALF_DONE) > 0) return 1;
        if (r.notReliable() != null) return 3;
        return r.clean() ? 4 : 2;
    }

    /** The result in plain words: broken pairs first, the most often broken at the top; clean ones last. */
    static String text(List<Result> all, List<String> rules) {
        return text(all, rules, false);
    }

    static String text(List<Result> all, List<String> rules, boolean postgres) {
        StringBuilder s = new StringBuilder();
        for (Result r : all.stream().sorted(java.util.Comparator.comparingInt(ConsistencyCommand::order)
                .thenComparingInt(r -> -r.count(Bucket.INCONSISTENT) - r.count(Bucket.HALF_DONE))).toList()) {
            s.append(r.pair()).append(": ");
            if (r.notCovered() != null) {
                s.append("NOT COVERED: ").append(r.notCovered()).append(".\n");
                continue;
            }
            s.append(switch (order(r)) {
                case 0 -> "INCONSISTENT";
                case 1 -> "HALF DONE";
                case 2 -> r.overlapped() == 0 ? "NOT COVERED: no run overlapped" : "NOT PROVEN SAFE";
                case 3 -> "NOT RELIABLE: " + r.notReliable();
                default -> "clean";
            }).append(". ").append(r.overlapped()).append(" of ").append(r.runs()).append(" runs overlapped.\n");
            r.brokenRules().forEach((rule, n) -> s.append("    broke \"").append(rule).append("\" in ").append(n).append(" of ").append(r.overlapped()).append(" runs\n"));
            r.impossible().forEach((rule, n) -> s.append("    values of \"").append(rule).append("\" that neither order gives (a lost or an extra change) in ").append(n).append(" of ")
                    .append(r.overlapped()).append(" runs\n"));
            for (Bucket b : Bucket.values()) if (r.count(b) > 0) s.append("    ").append(r.count(b)).append(": ").append(b.words).append('\n');
            for (String rule : r.brokenAnyway()) s.append("    \"").append(rule).append("\" is also broken without any overlap: an ordinary bug\n");
        }
        s.append("Rules checked: ").append(String.join(", ", rules)).append(".\n");
        if (postgres) s.append("Checked on a private PostgreSQL server, with the app's own settings. Clean means that none of these runs went wrong, not that none ever can.\n");
        else s.append("SQLite lets one request write at a time. A refused overlap says nothing about what the app would do on a database server such as PostgreSQL.\n");
        return s.toString();
    }
}
