package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.TracingAgent;
import com.proofix.agent.approval.Approver;
import com.proofix.runner.angio.AgentConfig;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * [SEC] Tracing for Python, Node and Java apps, switched on only through the environment of one start: the person's
 * project, packages and virtualenv are never changed. The OpenTelemetry packages are pinned by version and
 * checksum in this build and go, after the person's yes, into DevBuddy's own folder
 * ({@code tracers/<language>/<version>}). The app then appends its traces to the file the Java agent writes.
 * Whatever goes wrong ends in {@link Setup#why} and a start without tracing, never in a guess.
 */
public final class Tracers {

    public static final String PYTHON = "python";
    public static final String NODE = "node";
    public static final String JAVA = "java";
    /** Java's agent has no "first 20 requests of a check", so it traces more of them: a slow page answers few in a check. */
    static final double JAVA_SAMPLE = 0.2;

    private static final Duration ASK_VERSION = Duration.ofSeconds(20);
    private static final Duration INSTALL = Duration.ofMinutes(5);
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)");
    private static final Pattern PINNED = Pattern.compile("(?m)^([a-z0-9-]+)==(\\S+)");
    private static final Pattern NODE_DIRECT = Pattern.compile("\"(@opentelemetry/[a-z0-9-]+)\"\\s*:\\s*\"([0-9.]+)\"");

    /** The extra environment of the start; {@code why}: null, or the plain reason there is no tracing. */
    public record Setup(Map<String, String> env, Path status, String why, List<String> words) {
        Setup(Map<String, String> env, Path status, String why) {
            this(env, status, why, List.of());
        }

        static Setup off(String why) {
            return new Setup(Map.of(), null, why);
        }

        public boolean on() {
            return why == null;
        }

        /** Touched when a check begins: the app then traces the first 20 requests of every page. */
        Path round() {
            return beside("DEVBUDDY_TRACE_ROUND");
        }

        /** Where a Node app writes its page list. */
        Path pages() {
            return beside("DEVBUDDY_TRACE_PAGES");
        }

        private Path beside(String name) {
            return env.containsKey(name) ? Path.of(env.get(name)) : null;
        }
    }

    record Out(int exit, String text) {}

    /** Runs a program and waits for it; tests script it. */
    interface Commands {
        Out run(List<String> command, Path dir, Map<String, String> env, Duration limit) throws IOException, InterruptedException;
    }

    private final AngioPaths paths;
    private final Commands commands;

    public Tracers(AngioPaths paths) {
        this(paths, Tracers::execute);
    }

    Tracers(AngioPaths paths, Commands commands) {
        this.paths = paths;
        this.commands = commands;
    }

    /** The language a start command runs, from its program: {@link #PYTHON}, {@link #NODE} or null. */
    public static String languageOf(List<String> words) {
        if (words.isEmpty()) return null;
        String p = SafeStart.program(words).replaceFirst("\\.cmd$", "");
        if (p.startsWith("python") || List.of("py", "flask", "django-admin", "gunicorn", "waitress-serve").contains(p)) return PYTHON;
        return List.of("node", "npm", "npx", "yarn", "pnpm").contains(p) ? NODE : null;
    }

    /** The Python a start command uses: its own first word, the one beside its program, else {@code fallback}. */
    static List<String> python(List<String> words, String fallback) {
        String p = SafeStart.program(words);
        if (p.equals("py") && words.size() > 1 && words.get(1).matches("-\\d[\\d.]*")) return words.subList(0, 2);
        if (p.startsWith("python") || p.equals("py")) return words.subList(0, 1);
        Path beside = Path.of(words.get(0)).getParent();
        if (beside != null) {
            for (String name : List.of("python.exe", "python")) {
                if (Files.isRegularFile(beside.resolve(name))) return List.of(beside.resolve(name).toString());
            }
        }
        return List.of(fallback);
    }

    /**
     * What {@code words} needs to be traced. Installs the packages when they are missing and {@code approver}
     * says yes; {@code approver} null: nothing is installed.
     */
    public Setup prepare(String language, List<String> words, String fallbackPython, Map<String, String> inherited,
                         Approver approver, Consumer<String> say) {
        try {
            Map<String, String> env = AppEnv.forApp(inherited, Map.of());
            Files.createDirectories(home());
            if (language.equals(JAVA)) return java(env, SafeStart.program(words).startsWith("gradle"));
            return language.equals(PYTHON) ? python(python(words, fallbackPython), env, approver, say) : node(words, env, approver, say);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Setup.off("setting up tracing was interrupted");
        } catch (IOException | RuntimeException e) {
            return Setup.off("tracing couldn't be set up (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * {@code inherited} plus tracing when {@code words} start a Python or Node app; other commands (Java, Go) get
     * {@code inherited} itself. Without tracing {@code say} hears why.
     */
    public Map<String, String> traced(List<String> words, Map<String, String> inherited, Approver approver, Consumer<String> say) {
        return traced(languageOf(words), words, inherited, approver, say);
    }

    /** The same for a start whose language is known; {@code language} null: {@code inherited} itself. */
    public Map<String, String> traced(String language, List<String> words, Map<String, String> inherited, Approver approver, Consumer<String> say) {
        if (language == null) return inherited;
        Setup s = prepare(language, words, "python", inherited, approver, say);
        if (!s.on()) {
            say.accept(TracedCheck.timingOnly(s.why()));
            return inherited;
        }
        Map<String, String> out = new LinkedHashMap<>(inherited);
        out.putAll(s.env());
        return out;
    }

    /**
     * The verified OpenTelemetry agent that comes with DevBuddy, through {@code JAVA_TOOL_OPTIONS}: a wrapper (mvnw, gradlew)
     * hands it on to the app. Its settings write traces to DevBuddy's local file only. Gradle builds the app first, and an agent
     * inside the build can break it (Spring's AOT step then writes the agent's own classes into the app): there a script given
     * with the command ({@link Setup#words}) hands the agent to the task that runs the app, and to nothing else.
     */
    private Setup java(Map<String, String> env, boolean gradle) throws IOException {
        String own = env.get("JAVA_TOOL_OPTIONS");
        if (own != null && own.contains("-javaagent")) return Setup.off("the app already gets a Java agent through JAVA_TOOL_OPTIONS, and DevBuddy leaves that alone");
        Path agent = TracingAgent.find(paths);
        if (agent == null) return Setup.off("DevBuddy's tracing file for Java is missing or failed its check (tools\\angio\\fetch-agent.ps1 gets it)");
        Files.createDirectories(paths.live());
        trim(paths.liveTraces());
        Path settings = Files.createDirectories(home().resolve(JAVA)).resolve("otel.yaml");
        try {
            Files.writeString(settings, AgentConfig.rateYaml(paths.liveTraces(), JAVA_SAMPLE));
        } catch (AngioException e) {
            return Setup.off(e.getMessage());
        }
        if (gradle) {
            Path script = settings.resolveSibling("devbuddy.init.gradle");
            Files.writeString(script, GRADLE.formatted(groovy("-javaagent:" + agent.toAbsolutePath()), groovy("-Dotel.config.file=" + settings.toAbsolutePath())));
            return new Setup(Map.of(), null, null, List.of("--init-script", script.toAbsolutePath().toString()));
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("JAVA_TOOL_OPTIONS", (own == null || own.isBlank() ? "" : own + " ") + quoted("-javaagent:" + agent.toAbsolutePath())
                + " " + quoted("-Dotel.config.file=" + settings.toAbsolutePath()));
        return new Setup(out, null, null);
    }

    private static final String GRADLE = """
            // Written by DevBuddy for one start: traces the task that runs the app, never the build.
            class DevBuddyTracing implements org.gradle.process.CommandLineArgumentProvider {
                @org.gradle.api.tasks.Input
                List<String> words
                Iterable<String> asArguments() { words }
            }
            allprojects {
                tasks.withType(JavaExec).configureEach { task ->
                    if (task.name in ['bootRun', 'run']) task.jvmArgumentProviders.add(new DevBuddyTracing(words: [%s, %s]))
                }
            }
            """;

    private static String groovy(String word) {
        return "'" + word.replace('\\', '/').replace("'", "\\'") + "'";
    }

    private static final long MOST_TRACES = 200L * 1024 * 1024;

    /** The trace file only matters during a check, which keeps its own copy: before an app starts, a big one is emptied. */
    static void trim(Path traces) {
        try {
            if (!Files.isRegularFile(traces) || Files.size(traces) <= MOST_TRACES) return;
            try (java.nio.channels.FileChannel c = java.nio.channels.FileChannel.open(traces, java.nio.file.StandardOpenOption.WRITE)) {
                c.truncate(0);
            }
        } catch (IOException e) {
            // next time
        }
    }

    private static String quoted(String word) {
        return word.contains(" ") ? "\"" + word + "\"" : word;
    }

    private Setup python(List<String> python, Map<String, String> env, Approver approver, Consumer<String> say)
            throws IOException, InterruptedException {
        int[] v = version(with(python, "-I", "-c", "import sys; print('%d.%d' % sys.version_info[:2])"), env);
        if (v == null) return Setup.off("the app's Python couldn't be asked for its version");
        String name = v[0] + "." + v[1];
        if (v[0] != 3 || v[1] < 10) return Setup.off("the tracing packages need Python 3.10 or newer, and the app uses " + name);
        String pins = resource("python/requirements.txt");
        List<String> packages = new ArrayList<>();
        Matcher m = PINNED.matcher(pins);
        while (m.find()) packages.add(m.group(1) + " " + m.group(2));
        Path at = home().resolve(PYTHON).resolve(name + "-" + id(pins));
        String why = install(at, new Approver.InstallProposal("Python " + name, packages.size(), packages, "pypi.org", "8 MB", at.toString()),
                approver, say, staging -> {
                    Files.writeString(staging.resolve("requirements.txt"), pins);
                    Out out = commands.run(pip(python, staging), staging, env, INSTALL);
                    if (!out.text().contains(NO_PIP)) return out;
                    // uv makes environments without pip; the Python they were made from is the same version and usually has it
                    Out base = commands.run(with(python, "-I", "-c", "import sys; print(getattr(sys, '_base_executable', None) or '')"), staging, env, ASK_VERSION);
                    String made = base.text().strip();
                    if (base.exit() != 0 || made.isEmpty() || made.contains("\n") || !Path.of(made).isAbsolute()) return out;
                    return commands.run(pip(List.of(made), staging), staging, env, INSTALL);
                });
        if (why != null) return Setup.off(why);
        Path boot = at.resolve("boot");
        Files.createDirectories(boot);
        put("/tracing/python/sitecustomize.py", boot.resolve("sitecustomize.py"));
        put("/tracing/python/devbuddy_calls.py", boot.resolve("devbuddy_calls.py"));
        put("/python/devbuddy_pages.py", boot.resolve("devbuddy_pages.py"));
        Map<String, String> out = common();
        out.put("DEVBUDDY_TRACE_LIB", at.resolve("lib").toString());
        String own = env.get("PYTHONPATH");
        out.put("PYTHONPATH", boot + (own == null || own.isBlank() ? "" : File.pathSeparator + own));
        return new Setup(out, Path.of(out.get("DEVBUDDY_TRACE_STATUS")), null);
    }

    private Setup node(List<String> words, Map<String, String> env, Approver approver, Consumer<String> say)
            throws IOException, InterruptedException {
        String node = SafeStart.program(words).equals("node") ? words.get(0) : "node";
        int[] v = version(List.of(node, "--version"), env);
        if (v == null) return Setup.off("Node couldn't be asked for its version");
        if (!(v[0] == 18 && v[1] >= 19 || v[0] == 20 && v[1] >= 6 || v[0] > 20)) {
            return Setup.off("the tracing packages need Node 18.19, 20.6 or newer, and the app uses " + v[0] + "." + v[1]);
        }
        String pins = resource("node/package.json");
        String lock = resource("node/package-lock.json");
        List<String> packages = new ArrayList<>();
        Matcher m = NODE_DIRECT.matcher(pins);
        while (m.find()) packages.add(m.group(1) + " " + m.group(2));
        int all = lock.split("\"integrity\"", -1).length - 1;
        Path at = home().resolve(NODE).resolve(v[0] + "-" + id(lock));
        boolean windows = File.separatorChar == '\\';
        String why = install(at, new Approver.InstallProposal("Node " + v[0], all, packages, "registry.npmjs.org", "19 MB", at.toString()),
                approver, say, staging -> {
                    Files.writeString(staging.resolve("package.json"), pins);
                    Files.writeString(staging.resolve("package-lock.json"), lock);
                    return commands.run(List.of(windows ? "npm.cmd" : "npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund",
                            "--registry", "https://registry.npmjs.org/"), staging, env, INSTALL);
                });
        if (why != null) return Setup.off(why);
        put("/tracing/node/devbuddy-calls.cjs", at.resolve("devbuddy-calls.cjs"));
        put("/tracing/node/register.cjs", at.resolve("register.cjs"));
        Map<String, String> out = common();
        out.put("DEVBUDDY_TRACE_PAGES", out.get("DEVBUDDY_TRACE_STATUS").replaceFirst("txt$", "json"));
        String own = env.get("NODE_OPTIONS");
        out.put("NODE_OPTIONS", (own == null || own.isBlank() ? "" : own + " ")
                + "--require \"" + at.resolve("register.cjs").toString().replace('\\', '/') + "\"");
        return new Setup(out, Path.of(out.get("DEVBUDDY_TRACE_STATUS")), null);
    }

    private static final String NO_PIP = "No module named pip";

    private static List<String> pip(List<String> python, Path staging) {
        return with(python, "-I", "-m", "pip", "--isolated", "--disable-pip-version-check", "install", "--quiet",
                "--no-deps", "--require-hashes", "--only-binary=:all:", "--index-url", "https://pypi.org/simple",
                "--target", staging.resolve("lib").toString(), "-r", "requirements.txt");
    }

    private Map<String, String> common() throws IOException {
        Files.createDirectories(paths.live());
        trim(paths.liveTraces());
        Path states = home().resolve("status");
        Files.createDirectories(states);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("DEVBUDDY_TRACE_FILE", paths.liveTraces().toString());
        String start = UUID.randomUUID().toString();
        out.put("DEVBUDDY_TRACE_STATUS", states.resolve(start + ".txt").toString());
        out.put("DEVBUDDY_TRACE_ROUND", states.resolve(start + ".round").toString());
        out.put("DEVBUDDY_TRACE_SAMPLE", String.valueOf(LiveSettings.read(paths.live()).sampleRatio())); // as for Java
        return out;
    }

    private Path home() {
        return paths.root().resolve("tracers");
    }

    // --- installing ---

    private interface Step {
        Out into(Path staging) throws IOException, InterruptedException;
    }

    /** Null when the packages are in {@code at}, else why not. A half-done install never gets that name. */
    private static String install(Path at, Approver.InstallProposal ask, Approver approver, Consumer<String> say, Step step)
            throws IOException, InterruptedException {
        if (Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) return null;
        if (approver == null) return "DevBuddy's tracing packages for " + ask.what() + " are not installed";
        if (!approver.approve(ask)) return "you said no to installing the tracing packages";
        say.accept("Installing DevBuddy's tracing packages for " + ask.what() + "...");
        Path staging = at.resolveSibling(at.getFileName() + ".partial-" + UUID.randomUUID());
        Files.createDirectories(staging);
        try {
            Out out = step.into(staging);
            if (out.exit() != 0) return "the tracing packages couldn't be installed" + reason(out.text());
            for (int i = 0; ; i++) {
                try {
                    Files.move(staging, at);
                    return null;
                } catch (IOException e) { // a virus scanner may still be reading the new files
                    if (Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) return null; // another DevBuddy was faster
                    if (i == 10) throw e;
                    Thread.sleep(500);
                }
            }
        } finally {
            delete(staging);
        }
    }

    static String reason(String output) {
        if (output.contains(NO_PIP)) return ": the app's Python has no pip";
        if (output.contains("DO NOT MATCH THE HASHES") || output.contains("EINTEGRITY")) {
            return ": a download did not match its checksum, so nothing was kept";
        }
        if (Pattern.compile("getaddrinfo|ENOTFOUND|ETIMEDOUT|ECONNREFUSED|NewConnectionError|Could not find a version|timed out",
                Pattern.CASE_INSENSITIVE).matcher(output).find()) {
            return ": the package site couldn't be reached";
        }
        return "";
    }

    /** Removes a folder this class just made (links are not followed). */
    private static void delete(Path dir) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // a leftover in DevBuddy's own folder, never used
        }
    }

    // --- what the app's start said ---

    /** Null when the started app is traced, else the plain reason. */
    public static String notTraced(Setup setup) {
        if (!setup.on()) return setup.why();
        if (setup.status() == null) return null; // Java: a check without traces says so
        List<String> said = said(setup);
        if (said.contains("own")) return "the app already traces itself with OpenTelemetry, and DevBuddy leaves that alone";
        if (!said.contains("ready")) {
            return said.stream().anyMatch(l -> l.startsWith("failed setup")) ? "the tracing packages didn't load in the app"
                    : "the app's program didn't load DevBuddy's tracing";
        }
        return null;
    }

    /** Libraries of the app that could not be traced, for example because of their version. */
    public static List<String> untraced(Setup setup) {
        return said(setup).stream().filter(l -> l.startsWith("failed ") || l.startsWith("unsupported "))
                .map(l -> l.split(" ")[1]).distinct().toList();
    }

    private static List<String> said(Setup setup) {
        try {
            return setup.status() == null || !Files.isRegularFile(setup.status()) ? List.of() : Files.readAllLines(setup.status());
        } catch (IOException e) {
            return List.of();
        }
    }

    // --- helpers ---

    private int[] version(List<String> command, Map<String, String> env) throws InterruptedException {
        try {
            Out out = commands.run(command, home(), env, ASK_VERSION);
            Matcher m = VERSION.matcher(out.text());
            return out.exit() == 0 && m.find() ? new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static List<String> with(List<String> program, String... args) {
        List<String> out = new ArrayList<>(program);
        out.addAll(List.of(args));
        return out;
    }

    /** Eight characters that change with the pinned set, so a new set gets its own folder. */
    private static String id(String pins) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(pins.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = Tracers.class.getResourceAsStream("/tracing/" + name)) {
            if (in == null) throw new IOException("missing from this build: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    private static void put(String resource, Path to) throws IOException {
        try (InputStream in = Tracers.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("missing from this build: " + resource);
            Files.copy(in, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Out execute(List<String> command, Path dir, Map<String, String> env, Duration limit) throws IOException, InterruptedException {
        Path log = Files.createTempFile("devbuddy-tracer", ".log");
        try {
            ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            Process p = pb.start();
            p.getOutputStream().close();
            boolean done = false;
            try {
                done = p.waitFor(limit.toSeconds(), TimeUnit.SECONDS);
            } finally {
                if (!done) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            }
            return new Out(done ? p.exitValue() : -1, done ? new String(Files.readAllBytes(log), StandardCharsets.UTF_8) : "timed out");
        } finally {
            try {
                Files.deleteIfExists(log);
            } catch (IOException ignored) {
                // still open in a program that was just ended
            }
        }
    }
}
