package com.proofix.agent.consistency;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.consistency.Actions.Pair;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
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
    static final int CLEAN = ConsistencyCheck.CLEAN;
    static final int STOPPED = ConsistencyCheck.STOPPED;
    static final int WRONG_USE = 2;
    static final int NOT_CLEAN = ConsistencyCheck.NOT_CLEAN;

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
        List<String[]> people = new ArrayList<>();
        if (actions.login() != null) people.add(account(1, in, out));
        // one customer is enough when every pair is done by the same one
        if (actions.login() != null && pairs.stream().anyMatch(p -> actions.checks(p).isEmpty() || actions.checks(p).stream().anyMatch(k -> !k.same()))) people.add(account(2, in, out));
        try (IsolatedCopy copy = IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo), new IsolatedCopy.Request(start, "", postgres), approver, out::println, System.getenv())) {
            List<Map<String, String>> cookies = new ArrayList<>(List.of(Map.of(), Map.of()));
            for (int i = 0; i < people.size(); i++) { // one login for each start; both are in the saved state
                if (i > 0) copy.restart();
                cookies.set(i, copy.logIn(people.get(i)[0], people.get(i)[1], actions.login().page(), actions.login().members()));
                people.get(i)[1] = null;
            }
            if (people.size() > 1) {
                Person first = new Person(copy.baseUrl(), 1);
                first.cookies(cookies.get(0));
                Person.Said s = first.send(first.prepare(new Actions.Action("members", "GET", actions.login().members(), null, null, null, List.of(), true)));
                if (s.status() < 200 || s.status() > 299) throw new Rules.Unusable("the first login didn't survive a new start of the app, so two accounts can't be used here");
            }
            return ConsistencyCheck.run(place(copy), actions, rules, runs, cookies.get(0), cookies.get(1), approver, out);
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

    /** The only place that knows how the app was started. */
    private static PairRunner.Place place(IsolatedCopy copy) throws ResetFailed {
        SqlitePlace.Ask<Void> check = () -> {
            try {
                copy.check();
                return null;
            } catch (IsolatedCopy.Refused e) {
                throw new ResetFailed(e.getMessage());
            }
        };
        if (copy.postgres() != null) return new PostgresPlace(copy.baseUrl(), copy.postgres(), copy::lockedLines, check);
        return new SqlitePlace(copy.baseUrl(), () -> {
            try {
                return copy.databases();
            } catch (IOException e) {
                throw new ResetFailed("the copy's database could not be found");
            }
        }, () -> {
            try {
                return copy.save();
            } catch (IsolatedCopy.Refused e) {
                throw new ResetFailed(e.getMessage());
            }
        }, copy::lockedLines, check);
    }
}
