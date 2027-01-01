package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.consistency.DatabaseReset;
import com.proofix.agent.consistency.PostgresReset;
import com.proofix.agent.consistency.PostgresSetup;
import com.proofix.agent.consistency.PrivatePostgres;
import com.proofix.agent.proof.Copies;
import com.proofix.agent.proof.Git;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * One running copy of a Flask or Django app that may be written to: a git worktree of the current commit, with copies of the
 * local files git leaves out. Unlike the copies of {@link RepoProof}, which share the app's database server, this one is kept
 * away from everything real by {@code devbuddy_isolation.py}: SQLite databases inside the copy only, no other program or
 * computer, no file outside. {@link #check} is what allows a request that changes data; in any doubt it refuses.
 *
 * <p>The person's folder is never changed and their own app may keep running. {@link #close} removes everything, also on Ctrl+C.
 */
public final class IsolatedCopy implements AutoCloseable {

    /** Empty {@code startCommand} or {@code healthPath}: what the analysis suggests. {@code reads}: tell which SQLite tables are read, too. */
    public record Request(String startCommand, String healthPath, PostgresSetup postgres, boolean reads) {
        public Request(String startCommand, String healthPath, PostgresSetup postgres) {
            this(startCommand, healthPath, postgres, false);
        }

        /** With the app's own SQLite database. */
        public Request(String startCommand, String healthPath) {
            this(startCommand, healthPath, null);
        }
    }

    /** The question before anything is made. */
    public record Proposal(String commit, List<String> files, List<String> commands) implements Approver.Ask {
        @Override
        public Map<String, Object> about() {
            return Map.of("kind", "copy", "commit", commit, "files", files, "postgres", !commands.isEmpty());
        }

        @Override
        public String question() {
            return "Make a temporary copy of your current code (" + commit + ") and start it? "
                    + (files.isEmpty() ? "" : "These local files are not in git, so DevBuddy copies them too: " + String.join(", ", files) + ". ")
                    + (commands.isEmpty() ? "The copy can use only its own SQLite database: no database server, no mail, no other program or computer. "
                    : "DevBuddy starts a private PostgreSQL server for it, empty and only for this check, and runs these commands of yours in the copy to fill it: " + String.join("; ", commands)
                    + ". The copy can use only this server: not your own PostgreSQL, no mail, no other program or computer. ")
                    + "Your folder and your database are not changed, and the copy is deleted afterwards. [y/n] ";
        }
    }

    /** Why there is no safe copy, in words for the person. */
    public static final class Refused extends Exception {
        private final String safe;

        Refused(String why) {
            this(why, "");
        }

        /** {@code detail}: words of the app itself, which may hold its data: for the person only. */
        Refused(String why, String detail) {
            super(why + detail);
            this.safe = why;
        }

        /** Without the app's own words, for everyone else than the person. */
        public String safe() {
            return safe;
        }
    }

    static final String NOT_WATCHED = "DevBuddy couldn't confirm that the copy is kept away from your real data, so nothing was sent to it. "
            + "Start the app with its own Python and without the options -E, -I and -S";
    static final String NO_DATABASE = "The copy hasn't opened a SQLite database, so DevBuddy can't tell where its data goes. Only SQLite works for now.";
    private static final int COPY_TRIES = 3;
    private static final List<String> CONFLICTS = List.of("deadlock detected", "could not serialize access", "could not obtain lock", "canceling statement due to lock timeout");
    private static final int COMMAND_MINUTES = 10;
    private static final Set<String> FRAMEWORKS = Set.of("flask", "django");

    private final PolyglotRepoService service;
    private final Consumer<String> say;
    private final Git git;
    private final Path root;
    private final Path boot;
    private final Path said;
    /** In the copy, what the person's folder is in the repository. */
    private Path folder;
    private final List<Path> made = new ArrayList<>();
    private Thread hook;
    /** Starts the copy, again too. */
    private interface Start {
        void go() throws IOException, RepoProof.Refused, Refused;
    }

    private Start start;
    /** Null: the copy uses SQLite. */
    private PrivatePostgres server;
    private Map<String, String> serverEnv = Map.of();
    private final AtomicLong locked = new AtomicLong();
    /** Every saved state has a folder of its own. */
    private final AtomicLong saves = new AtomicLong();
    /** Logged in to this copy: only what must not reach its log is still known. */
    private final List<TestLogin> accounts = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Shorter is no secret, and blanking it would spoil ordinary words. */
    private static final int SECRET = 6;
    /** What the copy gave a test customer and a request sends back, and how to find each in a line of the log. */
    private final java.util.Set<String> hidden = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final List<Pattern> tokens = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean loggedIn;
    private String commit;
    private boolean reads;
    private String baseUrl;
    private RepoAnalysis running;
    private boolean closed;

    private IsolatedCopy(PolyglotRepoService service, Consumer<String> say, Git git, Path root, Path checks) {
        this.service = service;
        this.say = say;
        this.git = git;
        this.root = root;
        this.boot = checks.resolve("boot");
        this.said = checks.resolve("said");
    }

    private static final Pattern SETUP = Pattern.compile("(\\.mcp\\.json|CLAUDE\\.md|devbuddy\\.yml|\\.claude/.*|\\.perf/.*)");

    /** A file that sets up Claude Code or DevBuddy, in the app's folder or at the top of the repository: no code of the app. */
    static boolean setup(String changed, String inRepo) {
        if (changed.contains(" -> ")) return false; // renamed: one of the two may be the app's
        String name = changed.replaceAll("^\"|\"$", "");
        return SETUP.matcher(name).matches() || !inRepo.isEmpty() && name.startsWith(inRepo + "/") && SETUP.matcher(name.substring(inRepo.length() + 1)).matches();
    }

    /** Asks, makes the copy, starts it and {@linkplain #check checks} it. */
    public static IsolatedCopy open(PolyglotRepoService service, RepoAnalysis app, Request q, Approver approver, Consumer<String> say,
                                    Map<String, String> env) throws Refused {
        if (!app.primaryLanguage().equals("python") || !FRAMEWORKS.contains(app.primaryFramework())) {
            throw new Refused("consistency checks cover Flask and Django apps with SQLite for now");
        }
        try {
            Path folder = app.repoPath();
            Path data = service.paths().root();
            Git git = new Git(folder, data.resolve("worktrees").resolve(".no-hooks"), env);
            Path top = git.toplevel();
            if (top == null) {
                throw new Refused(git.ownedByAnother() ? "git refuses this folder, because another user of this computer owns it. If you trust it, run this yourself: git config --global --add safe.directory \""
                        + folder.toString().replace('\\', '/') + "\"" : Copies.NOT_A_REPO);
            }
            String inRepo = top.toRealPath().relativize(folder.toRealPath()).toString().replace('\\', '/');
            List<String> changed = Copies.changed(git, top).stream().filter(name -> !setup(name, inRepo)).toList();
            if (!changed.isEmpty()) {
                throw new Refused("Your folder has uncommitted changes; commit or stash them first, so the copy is exactly your code. Changed: "
                        + String.join(", ", changed.subList(0, Math.min(3, changed.size()))) + (changed.size() > 3 ? " and " + (changed.size() - 3) + " more" : ""));
            }
            String commit = git.commit("HEAD");
            if (commit == null) throw new Refused("Your repository has no commit yet.");

            CommandWords.WithSettings given = CommandWords.settings(CommandWords.split(q.startCommand().isBlank() ? app.startCommandDisplay() : q.startCommand()));
            if (given.words().isEmpty()) throw new Refused("the start command has only settings, no program");
            if (skipsGuard(given.words())) throw new Refused(NOT_WATCHED);
            int port = freePort();
            List<String> start = onPort(given.words(), port);
            if (start == null) {
                throw new Refused("DevBuddy starts the copy on its own port, which works for \"flask run\" and \"manage.py runserver\" for now. "
                        + "Give a start command of one of these kinds");
            }
            Path appDir = folder.resolve(app.appPath()).normalize();
            LinkedInstall linked = LinkedInstall.find(CommandWords.resolveIn(start, appDir).get(0), top);
            List<String> files = LocalFiles.find(folder, git.ignored());
            if (files.size() > LocalFiles.MAX_FILES || LocalFiles.bytes(folder, files) > LocalFiles.MAX_BYTES) {
                throw new Refused("the app's local files (.env and SQLite databases) are too many or too big to copy");
            }
            List<List<String>> commands = new ArrayList<>();
            if (q.postgres() != null) for (String line : q.postgres().commands()) {
                List<String> words = CommandWords.split(line);
                if (words.isEmpty() || !SafeStart.program(words).startsWith("py") || skipsGuard(words)) {
                    throw new Refused("DevBuddy can keep only Python commands away from your real data, such as \"python manage.py migrate\", without the options -E, -I and -S");
                }
                commands.add(words);
            }
            if (approver == null || !approver.approve(new Proposal(commit.substring(0, 7), files, q.postgres() == null ? List.of() : q.postgres().commands()))) throw new Refused("you said no to the copy");

            String id = "check-" + UUID.randomUUID().toString().substring(0, 8);
            IsolatedCopy copy = new IsolatedCopy(service, say, git, data.resolve("worktrees").resolve(id), data.resolve("isolation").resolve(id));
            copy.commit = commit;
            copy.reads = q.reads();
            copy.hook = new Thread(copy::close, "devbuddy-remove-isolated-copy");
            Runtime.getRuntime().addShutdownHook(copy.hook);
            boolean up = false;
            try {
                copy.make(commit, folder, top, files);
                if (q.postgres() != null) copy.fill(q.postgres(), commands, app, top, appDir, linked);
                copy.start = () -> copy.start(app, given, start, port, q.healthPath(), top, appDir, linked);
                copy.start.go();
                copy.check();
                up = true;
                return copy;
            } finally {
                if (!up) copy.close();
            }
        } catch (RepoProof.Refused e) {
            throw new Refused(e.getMessage());
        } catch (CommandWords.CommandException e) {
            throw new Refused("the start command can't be read");
        } catch (Git.GitException e) {
            throw new Refused("DevBuddy could not read your repository: " + e.getMessage());
        } catch (IOException e) {
            throw new Refused("the copy could not be made (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Starts the private server and lets the person's commands fill it, watched like the app itself. */
    private void fill(PostgresSetup setup, List<List<String>> commands, RepoAnalysis app, Path top, Path appDir, LinkedInstall linked) throws IOException, RepoProof.Refused, Refused {
        say.accept("Starting a private PostgreSQL server for the copy...");
        try {
            server = PrivatePostgres.start(service.paths().root().resolve("postgres"));
        } catch (PrivatePostgres.Unavailable e) {
            throw new Refused(e.getMessage());
        }
        serverEnv = server.fill(setup.env());
        Path dir = folder.resolve(app.appPath()).normalize();
        linked.check(root, dir, System.getenv());
        guard();
        Path prepared = Files.createDirectories(boot.resolveSibling("prepared"));
        Path log = boot.resolveSibling("prepared.log");
        for (List<String> words : commands) {
            say.accept("Running in the copy: " + String.join(" ", words));
            try (Stream<Path> old = Files.list(prepared)) {
                for (Path f : old.toList()) Files.delete(f);
            }
            Map<String, String> env = guarded(prepared, top);
            String first = linked.first(root);
            env.put("PYTHONPATH", boot + (first.isEmpty() ? "" : File.pathSeparator + first));
            ProcessBuilder b = new ProcessBuilder(RepoProof.words(words, appDir, dir)).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
            b.redirectInput(ProcessBuilder.Redirect.from(new File(File.separatorChar == '\\' ? "NUL" : "/dev/null")));
            Map<String, String> all = AppEnv.forApp(System.getenv(), env);
            b.environment().clear();
            b.environment().putAll(all);
            Process p;
            try {
                p = b.start();
            } catch (IOException e) {
                throw new Refused("the program of the command \"" + String.join(" ", words) + "\" was not found. It runs in the app's folder" + (app.appPath().equals(".") ? "" : ", " + app.appPath()));
            }
            boolean ended = false;
            try {
                ended = p.waitFor(COMMAND_MINUTES, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Refused("it was stopped");
            } finally {
                if (!ended) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            }
            Seen seen = seen(prepared);
            if (outside(seen) != null) throw new Refused(outside(seen));
            if (seen.old() != null) throw new Refused("The app uses Python " + seen.old() + "; keeping a copy away from real data needs Python 3.11 or newer");
            if (seen.watched().isEmpty()) throw new Refused(NOT_WATCHED);
            if (!ended || p.exitValue() != 0) {
                String last = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).strip().lines().reduce((x, y) -> y).orElse("no output");
                throw new Refused("the command \"" + String.join(" ", words) + "\" " + (ended ? "failed" : "took longer than " + COMMAND_MINUTES + " minutes") + more(seen), ": "
                        + server.clean(last.substring(0, Math.min(300, last.length()))));
            }
        }
        try {
            if (!server.hasTables()) throw new Refused("the commands made no table in the private PostgreSQL server. Do the variables you named set the app's database?");
        } catch (SQLException e) {
            throw new Refused("the private PostgreSQL server doesn't answer");
        }
    }

    private void guard() throws IOException {
        Files.createDirectories(boot);
        Files.createDirectories(said);
        try (InputStream in = IsolatedCopy.class.getResourceAsStream("/python/devbuddy_isolation.py")) {
            if (in == null) throw new IOException("missing from this build: devbuddy_isolation.py");
            Files.copy(in, boot.resolve("sitecustomize.py"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** What the guard needs to know, and what the app needs to find its private server. */
    private Map<String, String> guarded(Path tellsIn, Path top) throws IOException {
        Map<String, String> env = new HashMap<>(serverEnv);
        env.put("PYTHONDONTWRITEBYTECODE", "1"); // the app's own .venv is in the person's folder
        env.put("DEVBUDDY_ISOLATION", tellsIn.toString());
        env.put("DEVBUDDY_ISOLATION_COPY", root.toRealPath().toString());
        env.put("DEVBUDDY_ISOLATION_HOME", top.toRealPath().toString());
        env.put("DEVBUDDY_ISOLATION_WRITES", String.join(File.pathSeparator, System.getProperty("java.io.tmpdir"),
                service.paths().root().resolve("tools").toString(), service.paths().root().resolve("code-check").toString()));
        if (reads) env.put("DEVBUDDY_ISOLATION_READS", "1");
        if (server != null) env.put("DEVBUDDY_ISOLATION_POSTGRES", String.valueOf(server.port()));
        return env;
    }

    private void make(String commit, Path person, Path top, List<String> files) throws IOException, Git.GitException, Refused {
        Files.createDirectories(root.getParent());
        git.addWorktree(root, commit);
        folder = root.resolve(top.toRealPath().relativize(person.toRealPath())).normalize();
        for (int i = 1; ; i++) {
            List<String> before = stamps(person, files);
            synchronized (made) {
                made.addAll(LocalFiles.copy(person, files, folder));
            }
            boolean whole = before.equals(stamps(person, files));
            for (String f : files) whole = whole && (!sqlite(folder.resolve(f)) || DatabaseReset.whole(folder.resolve(f)));
            if (whole) break;
            synchronized (made) {
                if (!LocalFiles.delete(made)) throw new IOException("a half copied file could not be deleted");
                made.clear();
            }
            if (i == COPY_TRIES) throw new Refused("your app was writing to its database while DevBuddy copied it. Stop your app and try again");
        }
        say.accept("Made a temporary copy of your code" + (files.isEmpty() ? "." : " and of " + String.join(", ", files) + "."));
    }

    private static List<String> stamps(Path folder, List<String> files) throws IOException {
        List<String> out = new ArrayList<>();
        for (String f : files) {
            for (String end : List.of("", "-wal", "-journal")) {
                Path p = folder.resolve(f + end);
                out.add(Files.isRegularFile(p) ? Files.size(p) + " " + Files.getLastModifiedTime(p) : "none");
            }
        }
        return out;
    }

    private static boolean sqlite(Path f) throws IOException {
        if (!Files.isRegularFile(f)) return false;
        try (InputStream in = Files.newInputStream(f)) {
            return new String(in.readNBytes(15), StandardCharsets.US_ASCII).equals("SQLite format 3");
        }
    }

    private void start(RepoAnalysis app, CommandWords.WithSettings given, List<String> start, int port, String healthPath, Path top, Path appDir,
                       LinkedInstall linked) throws IOException, RepoProof.Refused, Refused {
        Path dir = folder.resolve(app.appPath()).normalize();
        linked.check(root, dir, System.getenv());
        guard();
        String url = "http://127.0.0.1:" + port;
        String health = healthPath.isBlank() ? app.healthPath() : healthPath;
        List<String> known = RepoProof.words(start, appDir, dir);
        RepoAnalysis there = new RepoAnalysis(app.repoName(), folder, app.primaryLanguage(), app.primaryFramework(), app.runtime(), app.defaultPort(), url,
                app.healthPath(), app.installCommand(), known, AppStarter.line(known), app.stacks(), app.endpoints(), app.totalFilesScanned(),
                app.hasJavaCodeMapSupport(), app.warnings(), app.appPath(), app.database(), app.testCommand(), app.pagesFrom());
        say.accept("Starting the copy, kept away from your real data...");
        try (OwnCode code = new OwnCode(service.paths().root(), root, dir)) {
            Map<String, String> env = guarded(said, top);
            env.putAll(code.env(linked.first(root)));
            env.put("PYTHONPATH", boot + File.pathSeparator + env.get("PYTHONPATH"));
            String line = AppStarter.line(Stream.concat(given.prefix().stream(), known.stream()).toList());
            AppStarter.Started s = AppStarter.start(service, there, line, url, health, false, this::line, null, env, false);
            if (s.failure() != null) {
                Seen seen = seen();
                if (seen.old() != null) throw new Refused("The app uses Python " + seen.old() + "; keeping a copy away from real data needs Python 3.11 or newer");
                if (outside(seen) != null) throw new Refused(outside(seen));
                throw new Refused("the copy did not start. A copy has only what is in git, .env files and SQLite databases" + more(seen), " (" + s.failure().lines().findFirst().orElse("").strip() + ")");
            }
            baseUrl = LoopbackGuard.check(url).toString();
            running = s.analysis();
            String why = code.ask(OwnCode.STARTED, x -> say.accept("The copy loaded " + x.module() + " from " + x.file() + "."));
            if (why == null) {
                ReadyCheck.answers(baseUrl + "/"); // many apps open their database, or load code, with the first page only
                why = code.ask(OwnCode.OPENED, x -> say.accept("The copy loaded " + x.module() + " from " + x.file() + "."));
            }
            if (why != null) throw new Refused(why);
        } catch (AngioException e) {
            throw new Refused(e.getMessage());
        }
    }

    private void line(String printed) {
        if (server != null) {
            if (CONFLICTS.stream().anyMatch(printed::contains)) locked.incrementAndGet();
        } else if (printed.contains("database is locked") || printed.contains("database table is locked")) locked.incrementAndGet();
    }

    /** How many lines the copy has printed so far that say its database refused: SQLite is locked, or PostgreSQL ended one of two requests. */
    public long lockedLines() {
        return locked.get();
    }

    /** Stops the copy and starts it again on the same files and address. */
    public void restart() throws Refused {
        service.stopApp();
        cleanSavedLog();
        if (!RepoProof.portFree(baseUrl)) throw new Refused("the copy's address is still in use, so it could not be started again");
        try {
            start.go();
            loggedIn = false;
            check();
            cleanLog();
        } catch (RepoProof.Refused e) {
            throw new Refused(e.getMessage());
        } catch (IOException e) {
            throw new Refused("the copy could not be started again (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** From now on this value is not in the log of what the copy prints; lines from before are cleaned when the copy stops. */
    public void hide(String secret) {
        if (secret.length() < SECRET || !hidden.add(secret)) return;
        tokens.add(BlankOut.of(List.of(secret)));
        if (tokens.size() == 1) cleanLog();
    }

    private String withoutTokens(String line) {
        for (Pattern p : tokens) line = BlankOut.clean(p, line);
        return line;
    }

    /** The app may have printed a value before DevBuddy read it on the page. */
    private void cleanSavedLog() {
        if (tokens.isEmpty()) return;
        service.awaitLogEnd();
        if (!service.cleanSavedLog(this::withoutTokens)) say.accept("DevBuddy could not clean the log of what the copy printed. It may hold a token of a test customer.");
    }

    private void cleanLog() {
        if (accounts.isEmpty() && tokens.isEmpty()) return;
        service.cleanLog(l -> {
            for (TestLogin a : accounts) l = a.clean(l);
            return withoutTokens(l);
        }, () -> { });
        service.goLog();
    }

    /**
     * Logs a test account in, at most once after every start, and gives its cookies. {@code members}: a page that only opens
     * after a login. The password is forgotten right away.
     */
    public Map<String, String> logIn(String user, String password, String page, String members) throws Refused {
        if (loggedIn) throw new IllegalStateException("one login for each start");
        check();
        loggedIn = true;
        try {
            TestLogin account = new TestLogin(baseUrl, user, password);
            accounts.add(account);
            cleanLog();
            String why = account.logIn(List.of(page), List.of(members));
            if (why != null) throw new Refused("DevBuddy couldn't log in to the copy: " + why);
            URI at = URI.create(baseUrl + members);
            HttpRequest.Builder b = HttpRequest.newBuilder(at);
            account.apply(b, at);
            Map<String, String> out = new java.util.LinkedHashMap<>();
            for (String c : b.build().headers().firstValue("Cookie").orElse("").split("; ")) {
                int is = c.indexOf('=');
                if (is > 0) out.put(c.substring(0, is), c.substring(is + 1));
            }
            account.end();
            return out;
        } catch (AngioException e) {
            throw new Refused(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("it was stopped");
        }
    }

    /** What the copy's programs said so far. {@code watched}: their process ids. */
    record Seen(Set<Long> watched, Set<Path> databases, Set<String> blocked, Set<String> outside, String old, boolean postgres) {}

    private Seen seen() throws IOException {
        return seen(said);
    }

    private static Seen seen(Path said) throws IOException {
        Seen seen = new Seen(new TreeSet<>(), new TreeSet<>(), new TreeSet<>(), new TreeSet<>(), null, false);
        String old = null;
        boolean postgres = false;
        if (Files.isDirectory(said)) try (Stream<Path> all = Files.list(said)) {
            for (Path f : all.toList()) {
                for (String line : new String(Files.readAllBytes(f), StandardCharsets.UTF_8).split("\\R")) {
                    String[] w = line.split("\t");
                    switch (w[0]) {
                        case "on" -> seen.watched().add(Long.parseLong(f.getFileName().toString().replace(".txt", "")));
                        case "old" -> old = w[1];
                        case "postgres" -> postgres = true;
                        case "database" -> {
                            try {
                                seen.databases().add(Path.of(w[1]));
                            } catch (InvalidPathException e) {
                                seen.outside().add(w[1]);
                            }
                        }
                        case "blocked" -> {
                            seen.blocked().add(w[1] + ": " + w[2]);
                            if (w[1].equals("database")) seen.outside().add(w[2]);
                        }
                        default -> { }
                    }
                }
            }
        }
        return new Seen(seen.watched(), seen.databases(), seen.blocked(), seen.outside(), old, postgres);
    }

    /** Every time a SQLite table was read so far: the program and the moment, a tab, and the table. Only when it was asked for. */
    public Set<String> reads() throws IOException {
        Set<String> out = new TreeSet<>();
        try (Stream<Path> all = Files.list(said)) {
            for (Path f : all.toList()) {
                for (String line : new String(Files.readAllBytes(f), StandardCharsets.UTF_8).split("\\R")) {
                    String[] w = line.split("\t");
                    if (w[0].equals("read")) out.add(f.getFileName() + " " + w[1] + "\t" + w[2]);
                }
            }
        }
        return out;
    }

    private static String outside(Seen s) {
        for (String b : s.blocked()) {
            if (b.startsWith("server: ")) return "The copy tried to use another PostgreSQL server (" + b.substring(8) + "), and DevBuddy stopped it. The variables you named must set the app's whole database address";
        }
        return s.outside().isEmpty() ? null : "The copy tried to open a database outside itself (" + s.outside().iterator().next()
                + "), and DevBuddy stopped it. The app's settings name that file with its full path; a check needs a setting that is relative to the app's folder";
    }

    private static String more(Seen s) {
        return s.blocked().isEmpty() ? "" : ". DevBuddy did not let it use " + String.join("; ", s.blocked());
    }

    /**
     * Refuses unless every program that answers at the copy's address is watched, and every database it opened is a SQLite
     * file inside the copy. Asked before the first request that changes data, and again after them.
     */
    public void check() throws Refused {
        try {
            LoopbackGuard.check(baseUrl);
            List<ProcessHandle> answering = OwnApps.answering(URI.create(baseUrl).getPort());
            Seen seen = seen();
            if (answering.isEmpty() || !answering.stream().allMatch(p -> seen.watched().contains(p.pid()))) throw new Refused(NOT_WATCHED);
            if (outside(seen) != null) throw new Refused(outside(seen));
            if (server != null) {
                if (!seen.postgres()) throw new Refused("The copy hasn't used its private PostgreSQL server, so DevBuddy can't tell where its data goes. Do the variables you named set the app's database?" + more(seen));
                if (!databases().isEmpty()) throw new Refused("The copy uses a SQLite database too, which a reset of PostgreSQL would not bring back");
                return;
            }
            if (databases().isEmpty()) throw new Refused(NO_DATABASE + more(seen));
            Path top = root.toRealPath();
            for (Path d : databases()) if (!d.toRealPath().startsWith(top)) throw new Refused(NOT_WATCHED);
        } catch (AngioException e) {
            throw new Refused(e.getMessage());
        } catch (IOException e) {
            throw new Refused(NOT_WATCHED);
        }
    }

    /** The SQLite databases the copy has opened so far, all inside it. */
    public List<Path> databases() throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path d : seen().databases()) if (sqlite(d)) out.add(d);
        return out;
    }

    /** What the copy wanted to use and was not given, such as "network: this computer, port 6379"; for the person. */
    public List<String> blocked() throws IOException {
        return List.copyOf(seen().blocked());
    }

    public String baseUrl() {
        return baseUrl;
    }

    /** Which commit of the app this is a copy of. */
    public String commit() {
        return commit;
    }

    /** The app as it runs in the copy, with its page list. */
    public RepoAnalysis app() {
        return running;
    }

    /** Saves the state of the copy's databases; it lies inside the copy and goes with it. */
    public DatabaseReset save() throws Refused, DatabaseReset.ResetFailed {
        check();
        try {
            return DatabaseReset.take(root, databases(), root.resolve(".devbuddy-state").resolve(String.valueOf(saves.incrementAndGet())));
        } catch (IOException e) {
            throw new Refused(NOT_WATCHED);
        }
    }

    /** The copy's private PostgreSQL server; null when it uses SQLite. */
    public PrivatePostgres postgres() {
        return server;
    }

    /** Saves the state of the copy's private PostgreSQL database. */
    public PostgresReset savePostgres() throws Refused, DatabaseReset.ResetFailed {
        if (server == null) throw new IllegalStateException("this copy uses SQLite");
        check();
        return PostgresReset.take(server);
    }

    /** The folder of the copy. */
    public Path root() {
        return root;
    }

    /** A folder outside the copy, which goes with it. */
    public Path beside() {
        return boot.getParent();
    }

    /** Stops the copy and deletes it with everything in it. */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        service.stopApp();
        if (!accounts.isEmpty()) service.awaitLogEnd();
        cleanSavedLog();
        tokens.clear();
        hidden.clear();
        accounts.forEach(TestLogin::forget);
        if (server != null) {
            server.close();
            if (Files.exists(server.folder())) say.accept("DevBuddy could not delete its private PostgreSQL server. Please delete " + server.folder() + ".");
        }
        boolean all;
        synchronized (made) {
            all = LocalFiles.delete(made); // first: they may hold passwords
        }
        for (int i = 0; i < 25 && Files.exists(root); i++) { // Windows: a program that just ended may still hold a file
            if (i > 0) pause();
            git.removeWorktree(root);
        }
        git.prune();
        all &= gone(boot.getParent());
        if (!all || Files.exists(root)) say.accept("DevBuddy could not delete the whole temporary copy. Please delete " + root + ": it may hold your local files.");
        try {
            if (hook != null) Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            // DevBuddy is ending; this is the hook
        }
    }

    private static boolean gone(Path folder) {
        for (int i = 0; i < 25 && Files.exists(folder); i++) {
            if (i > 0) pause();
            try (Stream<Path> all = Files.walk(folder)) {
                for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
            } catch (IOException | java.io.UncheckedIOException e) {
                // once more
            }
        }
        return !Files.exists(folder);
    }

    private static void pause() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    /** Python's options that leave out PYTHONPATH or sitecustomize, and so the guard. */
    static boolean skipsGuard(List<String> words) {
        if (!SafeStart.program(words).startsWith("py")) return false;
        for (String w : words.subList(1, words.size())) {
            if (!w.startsWith("-") || w.startsWith("-c") || w.startsWith("-m")) return false;
            if (!w.startsWith("--") && w.matches("-[A-Za-z]*[EIS].*")) return true;
        }
        return false;
    }

    /** The command on 127.0.0.1 and {@code port}; null for one that isn't "flask run" or "manage.py runserver". */
    static List<String> onPort(List<String> words, int port) {
        String framework = SafeStart.framework(words, "");
        boolean django = framework.equals("django");
        int run = words.indexOf(django ? "runserver" : "run");
        if (framework.isEmpty() || run < 0) return null;
        List<String> out = new ArrayList<>(words.subList(0, run + 1));
        List<String> rest = words.subList(run + 1, words.size());
        for (int i = 0; i < rest.size(); i++) {
            String w = rest.get(i);
            if (django) {
                if (!w.matches("(\\S+:)?\\d{1,5}")) out.add(w);
            } else if (Set.of("--port", "-p", "--host", "-h").contains(w)) {
                i++;
            } else if (!w.startsWith("--port=") && !w.startsWith("--host=")) {
                out.add(w);
            }
        }
        out.addAll(run + 1, django ? List.of("127.0.0.1:" + port) : List.of("--host", "127.0.0.1", "--port", String.valueOf(port)));
        return List.copyOf(out);
    }
}
