package com.proofix.agent.consistency;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.approval.LineApprover;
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

    public static final String USAGE = "usage: devbuddy consistency check|try|normal --actions <file> --rules <file> [--repo <path>] [--start \"<command>\"] [--postgres <file>] [--quick] [--agreed <checksum>] [--test \"<name>\" | --twice \"<action>\"]";
    static final int CLEAN = ConsistencyCheck.CLEAN;
    static final int STOPPED = ConsistencyCheck.STOPPED;
    static final int WRONG_USE = 2;
    static final int NOT_CLEAN = ConsistencyCheck.NOT_CLEAN;

    public static int run(String[] args, Path cwd, InputStream in, PrintStream out, PrintStream err) {
        Map<String, String> given = new LinkedHashMap<>();
        boolean quick = false;
        boolean lines = false; // the program that started DevBuddy shows the questions to the person
        if (args.length < 2 || !List.of("check", "try", "normal").contains(args[1])) return usage(err, "only \"check\", \"try\" and \"normal\" are known");
        boolean once = args[1].equals("try"); // every action once and alone, to see whether it works
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--quick")) quick = true;
            else if (args[i].equals("--ask-lines")) lines = true;
            else if (List.of("--actions", "--rules", "--repo", "--start", "--postgres", "--agreed", "--test", "--twice").contains(args[i]) && i + 1 < args.length) given.put(args[i], args[++i]);
            else return usage(err, "unexpected or incomplete argument " + args[i]);
        }
        if (!given.containsKey("--actions") || !given.containsKey("--rules")) return usage(err, "--actions and --rules are needed");
        try (PolyglotRepoService service = new PolyglotRepoService()) {
            BufferedReader answers = new BufferedReader(new InputStreamReader(in, Charset.defaultCharset()));
            Locked lock = Locked.read(cwd.resolve(given.get("--actions")), cwd.resolve(given.get("--rules")), given.containsKey("--postgres") ? cwd.resolve(given.get("--postgres")) : null,
                    given.getOrDefault("--start", ""), quick ? PairRunner.QUICK_RUNS : PairRunner.RUNS);
            if (given.containsKey("--agreed")) lock.is(given.get("--agreed"));
            Path repo = cwd.resolve(given.getOrDefault("--repo", ".")).normalize();
            if (args[1].equals("normal") && given.containsKey("--twice")) return twice(service.paths().root(), repo, lock.actions(), given.get("--twice"), out);
            if (args[1].equals("normal")) return normal(service.paths().root(), repo, lock.actions(), given.getOrDefault("--test", ""), out);
            Approver person = new ConsoleApprover(answers, out);
            if (!lines) return check(service, repo, lock, once, answers, out, person, person);
            if (lock.actions().login() != null) throw new Rules.Unusable("a password can't be typed here, so let the test customers sign up in the copy instead of \"login\"");
            List<String> copy = new ArrayList<>(lock.shown().stream().filter(s -> s.startsWith("Command run") || s.startsWith("Variables set") || s.startsWith("Start command")).toList());
            if (once) for (Actions.Action a : lock.actions().all()) copy.add("Done once in the copy: " + a.name());
            return check(service, repo, lock, once, answers, out,
                    new LineApprover(answers, out, copy, lock.checksum()), new LineApprover(answers, out, lock.shown(), lock.checksum()));
        } catch (IsolatedCopy.Refused e) {
            if (!lines) err.println("consistency: " + e.getMessage());
            else err.println("consistency: " + e.safe() + (e.safe().equals(e.getMessage()) ? "" : ". The app's own words are not shown here, because they may hold data"));
            return STOPPED;
        } catch (Rules.Unusable | ResetFailed | AngioException | IOException e) {
            err.println("consistency: " + (e instanceof IOException ? "the app's folder could not be read" : e.getMessage()));
            return STOPPED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return STOPPED;
        }
    }

    /** Keeps that the person called the result of a test normal. Every later report still names it. */
    static int normal(Path home, Path repo, Actions actions, String test, PrintStream out) throws Rules.Unusable, IOException {
        for (Pair p : actions.pairs()) for (Actions.Check k : actions.checks(p)) {
            if (!k.name().equals(test)) continue;
            Remembered.of(home, repo).normal(Remembered.test(actions, k));
            out.println("Remembered as normal: " + test);
            return CLEAN;
        }
        throw new Rules.Unusable("--test must name a test of the actions file");
    }

    /** Keeps that an action may be saved two times when it is done two times, so that nobody is asked again. */
    static int twice(Path home, Path repo, Actions actions, String action, PrintStream out) throws Rules.Unusable, IOException {
        Actions.Action a = actions.all().stream().filter(x -> x.name().equals(action)).findFirst().orElseThrow(() -> new Rules.Unusable("--twice must name an action of the file"));
        Remembered.of(home, repo).normal(Remembered.twice(actions, a));
        out.println("Remembered: \"" + action + "\" may be saved two times");
        return CLEAN;
    }

    private static int usage(PrintStream err, String why) {
        err.println("consistency: " + why);
        err.println(USAGE);
        return WRONG_USE;
    }

    static int check(PolyglotRepoService service, Path repo, String start, PostgresSetup postgres, Actions actions, Rules rules, int runs, BufferedReader in, PrintStream out)
            throws Rules.Unusable, IsolatedCopy.Refused, ResetFailed, AngioException, IOException, InterruptedException {
        Approver person = new ConsoleApprover(in, out);
        return check(service, repo, new Locked(actions, rules, postgres, start, runs, ""), false, in, out, person, person);
    }

    /** {@code once}: only try every action. {@code forCopy} is asked before the copy is made, {@code forTests} before the tests. */
    private static int check(PolyglotRepoService service, Path repo, Locked lock, boolean once, BufferedReader in, PrintStream out, Approver forCopy, Approver forTests)
            throws Rules.Unusable, IsolatedCopy.Refused, ResetFailed, AngioException, IOException, InterruptedException {
        Actions actions = lock.actions();
        Rules rules = lock.rules();
        int runs = lock.runs();
        List<Pair> pairs = actions.pairs();
        if (once) out.println("DevBuddy does every action once, alone, in a copy of your app.");
        else out.println(pairs.size() + (pairs.size() == 1 ? " pair" : " pairs") + " of actions, " + runs + " overlapped runs each. DevBuddy first does every pair once in a copy of your app, "
                + "to measure how long the check takes, and then asks again.");
        List<String[]> people = new ArrayList<>();
        if (actions.login() != null) people.add(account(1, in, out));
        // one customer is enough when every pair is done by the same one
        if (!once && actions.login() != null && pairs.stream().anyMatch(p -> actions.checks(p).isEmpty() || actions.checks(p).stream().anyMatch(k -> !k.same()))) people.add(account(2, in, out));
        try (IsolatedCopy copy = IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo), new IsolatedCopy.Request(lock.start(), "", lock.postgres(), once), forCopy, out::println, System.getenv())) {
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
            Remembered remembered = Remembered.of(service.paths().root(), repo);
            remembered.at(copy.commit());
            if (once) return ConsistencyTry.run(place(copy), actions, rules, cookies.get(0), forCopy, remembered, out);
            return ConsistencyCheck.run(place(copy), actions, rules, runs, cookies.get(0), cookies.get(1), forTests, remembered, out);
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
        return new PlaceWithFiles(database(copy), copy.root(), copy.beside(), () -> databases(copy), copy::hide);
    }

    private static List<Path> databases(IsolatedCopy copy) throws ResetFailed {
        try {
            return copy.databases();
        } catch (IOException e) {
            throw new ResetFailed("the copy's database could not be found");
        }
    }

    private static PairRunner.Place database(IsolatedCopy copy) throws ResetFailed {
        SqlitePlace.Ask<Void> check = () -> {
            try {
                copy.check();
                return null;
            } catch (IsolatedCopy.Refused e) {
                throw new ResetFailed(e.getMessage());
            }
        };
        if (copy.postgres() != null) return new PostgresPlace(copy.baseUrl(), copy.postgres(), copy::lockedLines, check);
        return new SqlitePlace(copy.baseUrl(), () -> databases(copy), () -> {
            try {
                return copy.save();
            } catch (IsolatedCopy.Refused e) {
                throw new ResetFailed(e.getMessage());
            }
        }, copy::lockedLines, check, () -> {
            try {
                return copy.reads();
            } catch (IOException e) {
                throw new ResetFailed("what the copy reads could not be seen");
            }
        });
    }
}
