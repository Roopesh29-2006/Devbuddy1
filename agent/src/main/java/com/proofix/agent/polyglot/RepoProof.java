package com.proofix.agent.polyglot;

import com.proofix.agent.Thresholds;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.evidence.EvidencePacket;
import com.proofix.agent.proof.AnswerCheck;
import com.proofix.agent.proof.ChangeChecks;
import com.proofix.agent.proof.Copies;
import com.proofix.agent.proof.Git;
import com.proofix.agent.proof.ProofVerdict;
import com.proofix.agent.proof.ProveTool;
import com.proofix.agent.proof.TestCommand;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoginLostException;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Proves a fix of a Flask, Django or Go app: the Java proof's copies, tests, answer check and verdict
 * ({@link Copies}, {@link TestCommand}, {@link AnswerCheck}, {@link ProofVerdict}) with the load test and the look inside
 * the requests of the Quick Check. Order: checks, one question, two copies, the tests on both, then the app started and
 * measured four times: before, after, after, before. Flask and Django apps are started once more each before that, with
 * tracing, to count the database calls: tracing makes their pages up to 44% slower, so no time is measured with it. So a computer that gets slower (or faster) meanwhile doesn't look
 * like a change. The person's folder is never changed, the copies are always removed.
 */
public final class RepoProof {

    static final int MAX_ADDRESSES = 5;
    public static final int SECONDS = 10;
    static final int WARM_UP_SECONDS = 3;
    /** Starts of the copies: before, after, after, before; after a doubt one more of each. */
    static final int STARTS = 4;
    static final int MOST_STARTS = 6;
    /** The short look: one user on a traced copy, for the number of database calls only. */
    static final int LOOK_SECONDS = 5;
    static final int LOOKS = 2;
    static final Duration TEST_LIMIT = Duration.ofMinutes(10);
    private static final Set<String> PYTHON_PACKAGES = Set.of("pyproject.toml", "pipfile", "pipfile.lock", "poetry.lock", "uv.lock",
            "setup.py", "setup.cfg", "environment.yml");

    /**
     * What the person asked for. {@code page}: a page of the page list ("/users/<int:id>"); {@code addresses}: the
     * addresses of that page to compare (empty: one with 1 for every variable part), the first one is load tested.
     * {@code login}: the test account to log in with after every start of a copy, itself never logged in (null: nobody);
     * {@code ownLogin}: the caller logs in once more, to the person's own app.
     */
    public record Request(String ref, String method, String page, List<String> addresses, List<Integer> levels, int secondsPerLevel,
                          int targetP95Ms, String startCommand, String baseUrl, String healthPath, String testCommand, TestLogin login, boolean ownLogin) {
        /** Nobody is logged in. */
        public Request(String ref, String method, String page, List<String> addresses, List<Integer> levels, int secondsPerLevel,
                       int targetP95Ms, String startCommand, String baseUrl, String healthPath, String testCommand) {
            this(ref, method, page, addresses, levels, secondsPerLevel, targetP95Ms, startCommand, baseUrl, healthPath, testCommand, null, false);
        }

        public Request {
            addresses = List.copyOf(addresses);
            levels = List.copyOf(levels);
        }
    }

    /** The question: what will run, and which local files are copied. */
    public record Proposal(String what, String before, ChangeChecks.Change change, boolean tests, List<String> addresses, List<Integer> levels,
                    int seconds, Duration estimate, List<String> files, boolean logsIn, boolean ownLogin, boolean looks) implements Approver.Ask {
        @Override
        public String question() {
            StringBuilder s = new StringBuilder("Prove ").append(what).append(" against your current code (").append(before).append(")? ")
                    .append(change.summary()).append('.');
            if (!change.flags().isEmpty()) s.append(" Note: ").append(String.join("; ", change.flags())).append('.');
            s.append(" DevBuddy will make two temporary copies of your code, ")
                    .append(tests ? "run your tests on both, " : "not run any tests (there is no test command), ")
                    .append("compare the answers of ").append(String.join(", ", addresses)).append(", and run the same load test (")
                    .append(String.join(", ", levels.stream().map(String::valueOf).toList()))
                    .append(levels.equals(List.of(1)) ? " user, " : " users, ").append(seconds)
                    .append(" s each) twice on each copy: about ").append(Approver.roughly(estimate)).append(" plus tests and app starts, and half as long again when the first runs leave a doubt.");
            if (looks) s.append(" Before that, each copy runs once for a short look that counts its database calls; the times are measured without tracing.");
            if (!files.isEmpty()) {
                s.append(" These local files are not in git, so DevBuddy copies them into the two copies and deletes those copies afterwards: ")
                        .append(String.join(", ", files)).append('.');
            }
            if (logsIn) {
                s.append(" DevBuddy logs in with your test account once after every start of a copy: at most ").append(STARTS + (looks ? LOOKS : 0)).append(" times, or ")
                        .append(MOST_STARTS + (looks ? LOOKS : 0)).append(" when the first runs leave a doubt").append(ownLogin ? ", and once more when your own app starts again" : "")
                        .append(". A login may change something small in your database, such as the time of the last login.");
            }
            if (tests) s.append(" Your tests run with your own settings: be sure they use a test database.");
            return s.append(" The copies use the same settings and database server as your app. Your folder is not changed. [y/n] ").toString();
        }
    }

    /** Why there is no proof, in words for the person. */
    static final class Refused extends Exception {
        Refused(String why) {
            super(why);
        }
    }

    /** One start of one copy. */
    private record Side(List<PolyglotRepoService.LevelSummary> levels, List<AnswerCheck.Answers> answers, Double dbCalls, boolean traced) {}

    private final PolyglotRepoService service;
    private final Approver approver;
    private final Consumer<String> say;
    private final Map<String, String> env;
    private final Clock clock;

    public RepoProof(PolyglotRepoService service, Approver approver, Consumer<String> say, Map<String, String> env, Clock clock) {
        this.service = service;
        boolean[] noPackages = {false}; // the copies are started several times: a no to the packages is asked for once
        this.approver = approver == null ? null : ask -> {
            boolean packages = ask instanceof Approver.InstallProposal;
            if (packages && noPackages[0]) return false;
            boolean yes = approver.approve(ask);
            if (packages && !yes) noPackages[0] = true;
            return yes;
        };
        this.say = say;
        this.env = env;
        this.clock = clock;
    }

    /**
     * The proof's result: "result" is a {@link ProofVerdict} label, or NOT RUN with "why". {@code stopApp} is called right
     * before the copies are started (the person's own app holds the port); the caller restarts it.
     */
    public Map<String, Object> run(RepoAnalysis app, Request q, Runnable stopApp) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("page", q.method() + " " + q.page());
        out.put("what", "branch " + q.ref());
        out.put("targetP95Ms", q.targetP95Ms());
        try {
            prove(app, q, stopApp, out);
        } catch (Refused | Copies.Refused e) {
            notRun(out, e.getMessage());
        } catch (Git.GitException e) {
            notRun(out, "DevBuddy could not read your repository: " + e.getMessage());
        } catch (AngioException | IOException | RuntimeException e) {
            notRun(out, "the proof stopped: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return out;
    }

    private static void notRun(Map<String, Object> out, String why) {
        out.put("result", "NOT RUN");
        out.put("why", why);
    }

    private void prove(RepoAnalysis app, Request q, Runnable stopApp, Map<String, Object> out)
            throws Refused, Copies.Refused, Git.GitException, AngioException, IOException {
        String language = app.primaryLanguage();
        boolean python = language.equals("python");
        if (!language.equals("go") && !(python && Set.of("flask", "django").contains(app.primaryFramework()))) {
            throw new Refused("proofs of cloned apps cover Flask, Django and Go for now");
        }
        if (!q.method().equals("GET")) throw new Refused("proofs of cloned apps test GET pages only for now, so they never change your data");
        List<String> addresses = addresses(app, q);
        LoopbackGuard.check(q.baseUrl());

        Path folder = app.repoPath();
        Path data = service.paths().root();
        Path worktrees = data.resolve("worktrees");
        Git git = new Git(folder, worktrees.resolve(".no-hooks"), env);
        Copies.Plan plan;
        try {
            plan = Copies.check(git, folder, q.ref());
        } catch (Copies.Refused e) {
            if (!e.getMessage().equals(Copies.DIRTY)) throw e;
            List<String> changedNow = Copies.changed(git, git.toplevel());
            throw new Refused(Copies.DIRTY + " Changed: " + String.join(", ", changedNow.subList(0, Math.min(3, changedNow.size())))
                    + (changedNow.size() > 3 ? " and " + (changedNow.size() - 3) + " more" : ""));
        }
        String what = ProveTool.what(q.ref(), plan.after());
        out.put("what", what);
        out.put("ref", plan.ref());
        out.put("before", plan.beforeShort());
        out.put("after", plan.afterShort());
        String changed = git.nameStatus(plan.before(), plan.after());
        refuseChange(changed, python);
        Path appDir = folder.resolve(app.appPath()).normalize();
        CommandWords.WithSettings given = CommandWords.settings(split(q.startCommand().isBlank() ? app.startCommandDisplay() : q.startCommand(), "start"));
        List<String> start = given.words();
        if (start.isEmpty()) throw new Refused("the start command has only settings, no program");
        List<String> tests = q.testCommand().isBlank() ? null : split(q.testCommand(), "test");
        LinkedInstall linked = LinkedInstall.find(python ? CommandWords.resolveIn(start, appDir).get(0) : "", plan.top());
        List<String> files = LocalFiles.find(folder, git.ignored());
        if (files.size() > LocalFiles.MAX_FILES || LocalFiles.bytes(folder, files) > LocalFiles.MAX_BYTES) {
            throw new Refused("the app's local files (.env and SQLite databases) are too many or too big to copy");
        }
        ChangeChecks.Change change = ChangeChecks.of(changed, git.stat(plan.before(), plan.after()));
        out.put("change", change.toJson());

        Duration estimate = Duration.ofSeconds(4L * (WARM_UP_SECONDS + (long) q.levels().size() * q.secondsPerLevel()) + (python ? LOOKS * LOOK_SECONDS : 0));
        if (approver == null || !approver.approve(new Proposal(what, plan.beforeShort(), change, tests != null, addresses, q.levels(),
                q.secondsPerLevel(), estimate, files, q.login() != null, q.ownLogin(), python))) {
            throw new Refused("you said no to the proof");
        }

        stopApp.run();
        if (!portFree(q.baseUrl())) {
            throw new Refused("another program is using " + q.baseUrl() + ". Stop it first, so DevBuddy can start the copies there");
        }
        String id = "repo-" + clock.instant().toEpochMilli();
        Copies copies = Copies.create(git, plan, worktrees, id);
        List<Path> made = new ArrayList<>();
        Thread hook = new Thread(() -> cleanUp(copies, made), "devbuddy-remove-repo-copies");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            say.accept("Proof: made two temporary copies of your code.");
            synchronized (made) {
                made.addAll(LocalFiles.copy(folder, files, copies.before()));
                made.addAll(LocalFiles.copy(folder, files, copies.after()));
            }
            measure(app, q, addresses, plan, what, copies, appDir, given, tests, linked, data.resolve("apps"), id, out);
        } finally {
            if (!cleanUp(copies, made)) {
                String left = "DevBuddy could not delete every temporary copy. Please delete " + worktrees.resolve(id + "-before") + " and "
                        + worktrees.resolve(id + "-after") + (files.isEmpty() ? "" : ": they may hold your local files (" + String.join(", ", files) + ")");
                say.accept(left + ".");
                out.put("copiesLeft", true);
            } else {
                say.accept("Proof: removed the two copies.");
            }
            portFree(q.baseUrl()); // the person's own app is started next
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // DevBuddy is ending; the hook runs
            }
        }
    }

    /** A stopped app's port can look busy for a moment longer; false when it still is after 10 s. */
    public static boolean portFree(String baseUrl) {
        for (int i = 0; ReadyCheck.portBusy(baseUrl); i++) {
            if (i == 50) return false;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private boolean cleanUp(Copies copies, List<Path> made) {
        service.stopApp(); // it holds files of its copy open
        boolean all;
        synchronized (made) {
            all = LocalFiles.delete(made); // first: they may hold passwords
        }
        copies.close();
        return all && copies.gone();
    }

    private void measure(RepoAnalysis app, Request q, List<String> addresses, Copies.Plan plan, String what, Copies copies, Path appDir,
                         CommandWords.WithSettings given, List<String> tests, LinkedInstall linked, Path logs, String id, Map<String, Object> out)
            throws Refused, AngioException, IOException {
        List<String> start = given.words();
        linked.check(copies.before(), copies.before().resolve(app.appPath()).normalize(), env);
        linked.check(copies.after(), copies.after().resolve(app.appPath()).normalize(), env);
        TestCommand.Result tb = null;
        TestCommand.Result ta = null;
        if (tests != null) {
            say.accept("Proof: running your tests on your current code...");
            tb = test(tests, given, app, linked, appDir, copies.before(), copies.beforeRoot(), logs.resolve(id + "-tests-before.log"));
            say.accept("Proof: your tests on your current code: " + tb.describe(TEST_LIMIT) + ".");
            if (!tb.finished()) throw new Refused("your tests on your current code " + tb.describe(TEST_LIMIT) + ", so there is nothing to compare the fix with");
            say.accept("Proof: running your tests on " + what + "...");
            ta = test(tests, given, app, linked, appDir, copies.after(), copies.afterRoot(), logs.resolve(id + "-tests-after.log"));
            say.accept("Proof: your tests on " + what + ": " + ta.describe(TEST_LIMIT) + ".");
            out.put("testsBefore", tb.toJson(TEST_LIMIT));
            out.put("testsAfter", ta.toJson(TEST_LIMIT));
        }

        List<Side> before = new ArrayList<>();
        List<Side> after = new ArrayList<>();
        String afterProblem = null;
        boolean broke = false;
        List<Set<String>> clocks = addresses.stream().map(a -> Set.<String>of()).toList(); // lines that show the time now
        boolean looks = app.primaryLanguage().equals("python");
        Double[] counted = new Double[LOOKS]; // before, after
        List<Start> order = order(looks);
        for (int i = 0; i < order.size(); i++) {
            boolean fix = order.get(i).fix();
            boolean look = order.get(i).look();
            if (look && fix && counted[0] == null) continue; // one number alone says nothing
            if (fix && broke) continue; // its answers are wrong already: no more load
            String name = fix ? what : "your current code";
            Path copy = fix ? copies.after() : copies.before();
            int run = (fix ? after : before).size() + 1;
            say.accept("Proof: starting " + name + (look ? " with tracing, only to count its database calls..." : " (run " + run + (run > 2 ? ", extra" : " of 2") + ")..."));
            Side side;
            TestLogin account;
            try (OwnCode code = app.primaryLanguage().equals("python") ? new OwnCode(service.paths().root(), fix ? copies.afterRoot() : copies.beforeRoot(), copy.resolve(app.appPath()).normalize()) : null) {
                RepoAnalysis there = in(app, copy, appDir, start);
                AppStarter.Started s = AppStarter.start(service, there, AppStarter.line(java.util.stream.Stream.concat(given.prefix().stream(), there.startCommand().stream()).toList()), q.baseUrl(), q.healthPath(), false, x -> { }, approver,
                        code == null ? Map.of() : code.env(linked.first(copy)), look || !looks);
                if (s.failure() != null && look && fix) { // the next start of it says what is wrong
                    service.stopApp();
                    portFree(q.baseUrl());
                    continue;
                }
                if (s.failure() != null) {
                    say.accept("Proof: " + name + " did not start: " + s.failure()); // with the app's last lines and paths: for the page only
                    String reason = s.failure().lines().findFirst().orElse("").strip().replaceAll("[.:]+$", "");
                    if (!fix) throw new Refused("your current code did not start from its copy (" + reason + "). A copy has only "
                            + "what is in git, .env files and SQLite databases: does the app need another local file?");
                    afterProblem = "the app did not start from " + what + " (" + reason + ")";
                    break;
                }
                ownCode(code, OwnCode.STARTED, name);
                if (app.primaryLanguage().equals("go")) goCode(app, q, name, fix ? copies.afterRoot() : copies.beforeRoot());
                account = logIn(q, name, out);
                try {
                    side = side(q, addresses, s, fix, !broke, look, account, () -> ownCode(code, OwnCode.OPENED, name));
                } catch (LoginLostException e) {
                    q.login().end(); // no more logins, not even to the person's own app
                    out.put("lost", true);
                    throw new Refused(TestLogin.LOST + " on " + name + ". The app asked for it again, so there is no verdict");
                } finally {
                    if (account != null) account.end();
                }
            }
            service.stopApp();
            if (account != null) service.awaitLogEnd();
            portFree(q.baseUrl());
            if (look) {
                counted[fix ? 1 : 0] = side.dbCalls();
                continue;
            }
            AnswerCheck.Diff diff = null;
            if (!before.isEmpty()) {
                // a line that differs only in a time: whether it is a clock is known after the second run of the old code
                List<Set<String>> times = clocks(before.get(0).answers(), side.answers());
                diff = answersDiff(addresses, without(before.get(0).answers(), times), side.answers());
                if (!fix) clocks = times;
            }
            boolean same = diff == null || diff.same();
            if (!fix && !same) {
                throw new Refused("your current code's own answers changed during the proof (" + diff.line().replaceFirst("^changed: ", "") + "), so the data is changing and the fix can't be judged fairly. "
                        + "Try again with data that stays the same");
            }
            if (fix && !same) broke = true;
            if (fix || !broke) (fix ? after : before).add(side);
            if (i == order.size() - 1 && before.size() == 2 && !broke && doubtful(before, after)) {
                say.accept("Proof: the times leave a doubt (another program may have slowed some runs), so DevBuddy measures each version once more.");
                order.addAll(List.of(new Start(true, false), new Start(false, false)));
            }
        }

        if (!after.isEmpty() && before.stream().anyMatch(Side::traced) != after.stream().allMatch(Side::traced)) {
            throw new Refused("tracing worked on one copy only, so the times can't be compared fairly");
        }
        AnswerCheck.Diff answers = null;
        for (Side a : after) {
            answers = answersDiff(addresses, without(before.get(0).answers(), clocks), a.answers());
            if (!answers.same()) break;
        }
        List<Side> usedBefore = withoutSlowest(before);
        List<Side> usedAfter = withoutSlowest(after);
        List<Map<String, Object>> bl = levels(usedBefore);
        List<Map<String, Object>> al = levels(usedAfter);
        ProofVerdict.Result v = ProofVerdict.decide(new ProofVerdict.Input(what, q.method() + " " + addresses.get(0), q.targetP95Ms(), bl, al, tb, ta,
                TEST_LIMIT, answers, afterProblem));
        boolean compared = !after.isEmpty() && before.get(0).answers().stream().allMatch(AnswerCheck.Answers::comparable);
        if (v.users() != null) v = careful(v, p95s(usedBefore, v.users()), p95s(usedAfter, v.users()), compared);

        out.putAll(v.toJson());
        List<String> lines = new ArrayList<>();
        for (String l : v.lines()) {
            if (l.startsWith("Runs: before none, after none")) continue;
            lines.add(l.equals("Tests not run: no --test-cmd") ? "Tests not run: there is no test command." : l);
        }
        if (v.users() != null && before.size() > 2 && after.size() > 2) {
            lines.add("Measured 3 times each, because the first two runs left a doubt: before " + ms(p95s(before, v.users())) + "; after "
                    + ms(p95s(after, v.users())) + "." + (usedBefore.size() < before.size() || usedAfter.size() < after.size()
                    ? " The slowest run of a version without errors is left out." : ""));
        }
        if (q.login() != null) lines.add(TestLogin.SHARED + " DevBuddy logged in " + out.get("logins") + " times, once after every start of a copy.");
        int times = clocks.stream().mapToInt(Set::size).sum();
        if (times > 0) lines.add("Not compared: " + times + (times == 1 ? " line that shows" : " lines that show") + " the current time (it changed for your current code too).");
        Double cb = looks ? counted[0] : calls(before);
        Double ca = looks ? counted[1] : calls(after);
        if (cb != null && ca != null) {
            lines.add("Database calls per request: " + Math.round(cb) + " -> " + Math.round(ca) + (looks ? ", counted in a short traced look." : "."));
            out.put("dbCallsBefore", Math.round(cb));
            out.put("dbCallsAfter", Math.round(ca));
        } else {
            lines.add("Database calls not counted: " + (app.primaryLanguage().equals("go") ? "DevBuddy has no tracing for Go yet." : "the requests were not traced."));
        }
        if (looks) {
            lines.add("Measured without tracing. Older proofs were measured with it, so their times are longer: don't compare them.");
            out.put("timesTraced", false);
        }
        if (Set.of("flask", "django").contains(app.primaryFramework()) && (start.contains("runserver") || start.contains("flask"))) {
            lines.add("Measured on the development server: compare the two times with each other, not with production.");
        }
        out.put("headline", v.headline());
        out.put("lines", lines);
        out.put("beforeLevels", bl);
        out.put("afterLevels", al);
        if (answers != null) out.put("answersDiff", answers.toJson());
        out.put("baselineHash", before.get(0).answers().get(0).baselineHash());
        evidence(out, q, id);
    }

    private static boolean doubtful(List<Side> before, List<Side> after) {
        int users = before.get(0).levels().stream().mapToInt(PolyglotRepoService.LevelSummary::users).max().orElse(0);
        List<Double> b = p95s(before, users);
        List<Double> a = p95s(after, users);
        return b.size() == 2 && a.size() == 2 && doubt(b, a);
    }

    /**
     * One pair of runs says the fix is faster, and another pair says it isn't; or a run says it is slower. The fix's two
     * runs follow each other, so one busy minute can slow both: "slower" is never believed the first time.
     */
    static boolean doubt(List<Double> before, List<Double> after) {
        double bLow = java.util.Collections.min(before);
        double bHigh = java.util.Collections.max(before);
        double aLow = java.util.Collections.min(after);
        double aHigh = java.util.Collections.max(after);
        double less = 1 - Thresholds.FIX_MIN_IMPROVEMENT;
        double more = 1 + Thresholds.FIX_MIN_IMPROVEMENT;
        return aLow <= bHigh * less && aHigh > bLow * less || aHigh >= bLow * more;
    }

    /**
     * Of three runs, the two fastest: other programs can only make a run slower, and both versions are treated alike.
     * A run with errors is never left out.
     */
    private static List<Side> withoutSlowest(List<Side> sides) {
        if (sides.size() < 3) return sides;
        Side slowest = sides.stream().max(java.util.Comparator.comparingDouble(RepoProof::slowestP95)).orElseThrow();
        if (slowest.levels().stream().anyMatch(l -> l.errors() > 0)) return sides;
        return sides.stream().filter(s -> s != slowest).toList();
    }

    private static double slowestP95(Side s) {
        return s.levels().isEmpty() ? Double.MAX_VALUE : s.levels().get(s.levels().size() - 1).p95Ms();
    }

    /** One start of a copy: {@code fix} or the current code, for the times or only for the {@code look} that counts. */
    record Start(boolean fix, boolean look) {}

    static List<Start> order(boolean looks) {
        List<Start> out = new ArrayList<>();
        if (looks) out.addAll(List.of(new Start(false, true), new Start(true, true)));
        for (boolean fix : new boolean[] {false, true, true, false}) out.add(new Start(fix, false));
        return out;
    }

    private interface Look {
        void now() throws Refused;
    }

    /** No verdict when the running copy uses code of another folder; which one is for the page only: it holds paths. */
    private void ownCode(OwnCode code, String question, String name) throws Refused {
        if (code == null) return;
        String why = code.ask(question, x -> say.accept("Proof: " + name + " loaded " + x.module() + " from " + x.file() + ", not from its copy."));
        if (why != null) throw new Refused(why);
    }

    /** The same for Go, whose code is built into the program before it starts: one look is enough. */
    private void goCode(RepoAnalysis app, Request q, String name, Path copy) throws Refused {
        GoCode.Seen seen = GoCode.look(service.programs(q.baseUrl()), copy, GoCode.advice(app.startCommandDisplay()));
        if (seen.why() == null) return;
        if (seen.from() != null) say.accept("Proof: " + name + " was built with " + seen.from() + ", which is not in its copy.");
        throw new Refused(seen.why());
    }

    /** The one login after a start of a copy; null when nobody logs in. What the app prints is cleaned of it until its last line. */
    private TestLogin logIn(Request q, String name, Map<String, Object> out) throws Refused {
        if (q.login() == null) return null;
        TestLogin account = q.login().again();
        if (account == null) throw new Refused("the login was forgotten, so there is no verdict");
        service.cleanLog(account::clean, account::forget);
        String why = null;
        try {
            why = account.logIn();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            why = "it was stopped";
        } finally {
            service.goLog();
            if (account.sent()) out.merge("logins", 1, (a, b) -> (Integer) a + (Integer) b);
        }
        if (why != null) {
            account.end();
            q.login().end();
            throw new Refused("DevBuddy couldn't log in on " + name + " (" + why.replace(" Nothing was tested.", "").replaceAll("[.]+$", "") + "), so there is no verdict");
        }
        say.accept("Proof: logged in with the test account.");
        return account;
    }

    /** {@code load} false: the answers only; {@code look}: a short traced load after them, for the database calls. Answers first, then a short warm-up that isn't counted, then the load. */
    private Side side(Request q, List<String> addresses, AppStarter.Started s, boolean fix, boolean load, boolean look, TestLogin account, Look opened) throws Refused, AngioException {
        String base = account == null ? q.baseUrl() : account.baseUrl();
        Set<String> ignored = AnswerCheck.ignoredFromEnv(env);
        List<AnswerCheck.Answers> answers = new ArrayList<>();
        for (String a : addresses) {
            String closed = account == null ? null : opens(account, a);
            if (!fix && closed != null) throw new Refused(a + " on your current code: " + closed);
            AnswerCheck.Answers got = AnswerCheck.settled(base, "GET", a, null, ignored, answers.isEmpty() ? AnswerCheck.SETTLE : Duration.ofSeconds(5),
                    account == null ? null : account.visit(a));
            if (!fix && account == null && LoginGate.asksForLogin(base, a)) throw new Refused(LoginGate.ONE);
            if (!fix && !got.working()) {
                throw new Refused(a + " answered " + String.join(", ", got.statuses()) + " on your current code, so there is nothing to compare. "
                        + "Check the address, the login and the data");
            }
            answers.add(got);
        }
        opened.now(); // some code is loaded only when its page is opened
        if (!load || answers.stream().anyMatch(AnswerCheck.Answers::asks)) return new Side(List.of(), answers, null, s.notTraced() == null);
        if (look) {
            if (s.notTraced() != null) return new Side(List.of(), answers, null, false);
            InsideLook inside = InsideLook.on(service.paths(), s.analysis(), s.checkBegins());
            service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(base, "GET", addresses.get(0), null, List.of(1), LOOK_SECONDS).as(account),
                    null, inside.open("GET", addresses.get(0), null, account));
            return new Side(List.of(), answers, inside.dbCalls(), true);
        }
        PolyglotRepoService.QuickCheckRequest warm = new PolyglotRepoService.QuickCheckRequest(base, "GET", addresses.get(0), null,
                List.of(q.levels().get(0)), WARM_UP_SECONDS).as(account);
        service.runQuickCheck(warm, null);
        InsideLook inside = s.notTraced() != null ? InsideLook.off(s.notTraced()) : InsideLook.on(service.paths(), s.analysis(), s.checkBegins());
        PolyglotRepoService.QuickCheckResult r = service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(base, "GET", addresses.get(0),
                null, q.levels(), q.secondsPerLevel()).as(account), null, inside.open("GET", addresses.get(0), null, account));
        say.accept("Proof: slowest 5% at " + r.levels().stream().map(l -> l.users() + (l.users() == 1 ? " user: " : " users: ") + Math.round(l.p95Ms()) + " ms")
                .reduce((x, y) -> x + ", " + y).orElse("no level: nothing answered") + ".");
        return new Side(r.levels(), answers, inside.dbCalls(), s.notTraced() == null);
    }

    /** Null when the account sees the page, else why not. */
    private static String opens(TestLogin account, String address) throws LoginLostException {
        try {
            String why = account.open(address);
            if (TestLogin.LOST.equals(why)) throw new LoginLostException();
            return why;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LoginLostException();
        }
    }

    /** The tests get the start command's settings; the test command's own come on top. */
    private TestCommand.Result test(List<String> command, CommandWords.WithSettings start, RepoAnalysis app, LinkedInstall linked, Path appDir, Path copy, Path root, Path log) {
        Path dir = copy.resolve(app.appPath()).normalize();
        CommandWords.WithSettings own = CommandWords.settings(command);
        Map<String, String> all = new java.util.HashMap<>(env);
        all.putAll(start.settings());
        all.putAll(own.settings());
        return new TestCommand(words(own.words(), appDir, dir), TEST_LIMIT, linked.env(copy, all), clock).run(dir, root, log);
    }

    /**
     * Two runs of the same code never take exactly as long. A faster or slower fix counts only when even its two runs
     * closest to the old code's show the change; and PROVEN needs answers whose values could be compared.
     */
    static ProofVerdict.Result careful(ProofVerdict.Result v, List<Double> before, List<Double> after, boolean compared) {
        ProofVerdict.Kind kind = v.kind();
        List<String> lines = new ArrayList<>(v.lines());
        boolean faster = kind == ProofVerdict.Kind.PROVEN || kind == ProofVerdict.Kind.IMPROVED;
        if (faster || kind == ProofVerdict.Kind.WORSE) {
            double bLow = before.stream().mapToDouble(x -> x).min().orElse(0);
            double bHigh = before.stream().mapToDouble(x -> x).max().orElse(0);
            double aLow = after.stream().mapToDouble(x -> x).min().orElse(0);
            double aHigh = after.stream().mapToDouble(x -> x).max().orElse(0);
            boolean clear = faster ? aHigh <= bLow * (1 - Thresholds.FIX_MIN_IMPROVEMENT) : aLow >= bHigh * (1 + Thresholds.FIX_MIN_IMPROVEMENT);
            if (!clear) {
                kind = ProofVerdict.Kind.NO_REAL_CHANGE;
                lines.add(1, "The runs differ too much to call this a change: before " + ms(before) + ", after " + ms(after) + ".");
            }
        }
        if (kind == ProofVerdict.Kind.PROVEN && !compared) {
            kind = ProofVerdict.Kind.IMPROVED;
            lines.add(1, "The page's answers are different every time, so DevBuddy can't tell whether they stayed right: not proven.");
        }
        if (kind == v.kind()) return v;
        return new ProofVerdict.Result(kind, v.users(), v.beforeP95(), v.afterP95(), v.beforeRunId(), v.afterRunId(), v.broke(),
                v.headline().replace(": " + v.kind().label, ": " + kind.label), lines);
    }

    private static String ms(List<Double> runs) {
        List<String> all = runs.stream().map(r -> Math.round(r) + " ms").toList();
        return all.size() < 3 ? String.join(" and ", all) : String.join(", ", all.subList(0, all.size() - 1)) + " and " + all.get(all.size() - 1);
    }

    private static List<Double> p95s(List<Side> sides, int users) {
        return sides.stream().flatMap(s -> s.levels().stream()).filter(l -> l.users() == users).map(PolyglotRepoService.LevelSummary::p95Ms).toList();
    }

    /** Both runs of a copy as one: counts added, times averaged. A level one run didn't reach is left out. */
    private static List<Map<String, Object>> levels(List<Side> sides) {
        Map<Integer, List<PolyglotRepoService.LevelSummary>> by = new TreeMap<>();
        for (Side s : sides) for (PolyglotRepoService.LevelSummary l : s.levels()) by.computeIfAbsent(l.users(), k -> new ArrayList<>()).add(l);
        List<Map<String, Object>> out = new ArrayList<>();
        by.forEach((users, runs) -> {
            if (runs.size() < sides.size()) return;
            long requests = runs.stream().mapToLong(PolyglotRepoService.LevelSummary::requests).sum();
            long limited = runs.stream().mapToLong(PolyglotRepoService.LevelSummary::rateLimited).sum();
            long errors = runs.stream().mapToLong(PolyglotRepoService.LevelSummary::errors).sum();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("users", users);
            m.put("requests", requests);
            m.put("avgMs", mean(runs.stream().mapToDouble(PolyglotRepoService.LevelSummary::avgMs)));
            m.put("p95Ms", mean(runs.stream().mapToDouble(PolyglotRepoService.LevelSummary::p95Ms)));
            m.put("errors", errors);
            m.put("errorShare", requests == limited ? 0.0 : (double) errors / (requests - limited));
            m.put("rateLimited", limited);
            out.add(m);
        });
        return out;
    }

    private static double mean(java.util.stream.DoubleStream values) {
        return Math.round(values.average().orElse(0) * 100) / 100.0;
    }

    private static Double calls(List<Side> sides) {
        if (sides.isEmpty() || sides.stream().anyMatch(s -> s.dbCalls() == null)) return null;
        return sides.stream().mapToDouble(Side::dbCalls).average().orElse(0);
    }

    private static List<Set<String>> clocks(List<AnswerCheck.Answers> a, List<AnswerCheck.Answers> b) {
        List<Set<String>> out = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) out.add(AnswerCheck.clockOnly(a.get(i), b.get(i)));
        return out;
    }

    private static List<AnswerCheck.Answers> without(List<AnswerCheck.Answers> answers, List<Set<String>> paths) {
        List<AnswerCheck.Answers> out = new ArrayList<>();
        for (int i = 0; i < answers.size(); i++) out.add(answers.get(i).without(paths.get(i)));
        return out;
    }

    /** All addresses as one comparison; the first that changed is named. */
    static AnswerCheck.Diff answersDiff(List<String> addresses, List<AnswerCheck.Answers> before, List<AnswerCheck.Answers> after) {
        AnswerCheck.Diff first = null;
        int changed = 0;
        String where = null;
        for (int i = 0; i < addresses.size(); i++) {
            AnswerCheck.Diff d = AnswerCheck.compare(before.get(i), after.get(i));
            if (first == null || first.same() && !d.same()) {
                first = d;
                where = addresses.get(i);
            }
            if (!d.same()) changed++;
        }
        if (addresses.size() == 1) return first;
        if (changed == 0) return new AnswerCheck.Diff(true, first.line() + " (" + addresses.size() + " addresses compared)", List.of(), List.of());
        return new AnswerCheck.Diff(false, first.line() + " (at " + where + "; " + changed + " of " + addresses.size() + " addresses changed)",
                first.missing(), first.added(), first.rowCountChanged(), first.orderChanged(), first.valuesChanged());
    }

    /** The addresses to compare, each one of the page that was asked for. */
    static List<String> addresses(RepoAnalysis app, Request q) throws Refused {
        List<String> out = new ArrayList<>();
        for (String a : q.addresses()) if (!a.isBlank() && !out.contains(a.strip())) out.add(a.strip());
        if (out.isEmpty()) out.add(PolyglotRepoService.sanitizePathParams(q.page()));
        if (out.size() > MAX_ADDRESSES) throw new Refused("give at most " + MAX_ADDRESSES + " addresses to compare");
        PolyglotEndpoint page = null;
        for (String a : out) {
            boolean plain = a.length() <= 300 && a.startsWith("/") && !a.startsWith("//") && a.chars().allMatch(c -> c > ' ' && c < 127 && "<>{}\"\\^`|".indexOf(c) < 0);
            if (plain) {
                try {
                    URI.create(a);
                } catch (IllegalArgumentException e) {
                    plain = false;
                }
            }
            if (!plain) throw new Refused("\"" + a + "\" is not an address like /users/1");
            PolyglotEndpoint p = TracedCheck.page(app.endpoints(), "GET", a);
            if (p == null) throw new Refused(a + " doesn't belong to exactly one GET page of the page list");
            if (page != null && !p.path().equals(page.path())) throw new Refused("the addresses belong to different pages: " + page.path() + " and " + p.path());
            page = p;
        }
        return out;
    }

    /** Changes a copy can't show fairly or safely. */
    static void refuseChange(String nameStatus, boolean python) throws Refused {
        for (String line : nameStatus.split("\\R")) {
            String[] parts = line.split("\t");
            if (parts.length < 2) continue;
            String path = parts[parts.length - 1].strip();
            String low = path.toLowerCase(Locale.ROOT);
            String name = low.substring(low.lastIndexOf('/') + 1);
            if (("/" + low).matches(".*/(migrations?|alembic/versions)/.*") && !name.equals("__init__.py")) {
                throw new Refused("the fix changes the database (" + path + "). DevBuddy doesn't run migrations, because that would change your "
                        + "real database. Prove the code change without the migration, or on a test database that already has it");
            }
            if (python && (PYTHON_PACKAGES.contains(name) || name.matches("(.*[-_.])?requirements([-_.].*)?\\.(txt|in)") || low.matches("(.*/)?requirements/.*\\.(txt|in)"))) {
                throw new Refused("the fix changes the app's packages (" + path + "), but both copies use the packages installed now, so the "
                        + "result could be wrong. Prove the code change on a branch without it");
            }
        }
    }

    private static List<String> split(String command, String what) throws Refused {
        try {
            return CommandWords.split(command);
        } catch (CommandWords.CommandException e) {
            throw new Refused("the " + what + " command can't be read" + (command.isBlank() ? ": it is empty" : ""));
        }
    }

    /**
     * The command for a copy: a program git leaves out (the app's own .venv) is taken from the person's folder, everything
     * else from the copy.
     */
    static List<String> words(List<String> command, Path appDir, Path copyDir) {
        List<String> here = CommandWords.resolveIn(command, copyDir);
        return here.equals(command) ? CommandWords.resolveIn(command, appDir) : here;
    }

    private static RepoAnalysis in(RepoAnalysis a, Path copy, Path appDir, List<String> start) {
        List<String> known = words(start, appDir, copy.resolve(a.appPath()).normalize());
        return new RepoAnalysis(a.repoName(), copy, a.primaryLanguage(), a.primaryFramework(), a.runtime(), a.defaultPort(), a.suggestedBaseUrl(),
                a.healthPath(), a.installCommand(), known, AppStarter.line(known), a.stacks(), a.endpoints(), a.totalFilesScanned(),
                a.hasJavaCodeMapSupport(), a.warnings(), a.appPath(), a.database(), a.testCommand(), a.pagesFrom());
    }

    /** The evidence packet for the other tools; a write failure never changes the verdict. */
    private void evidence(Map<String, Object> out, Request q, String id) {
        try {
            Instant now = clock.instant();
            Map<String, Object> packet = EvidencePacket.fromProof(out, q.method() + " " + q.page(), q.targetP95Ms(), id, now);
            out.put("evidenceFile", EvidencePacket.write(EvidencePacket.dir(env, service.paths().root()), packet).toString());
        } catch (IOException | RuntimeException e) {
            out.put("evidenceFile", "not written");
        }
    }
}
