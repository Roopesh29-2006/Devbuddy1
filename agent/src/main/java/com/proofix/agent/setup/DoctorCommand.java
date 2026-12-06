package com.proofix.agent.setup;

import com.proofix.agent.app.LocalApp;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.app.TracingAgent;
import com.proofix.runner.angio.AngioPaths;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code devbuddy doctor [--config devbuddy.yml]}: checks this machine and the config before a test, and says what
 * to fix. Starts nothing, sends no load, writes only a temporary file in DevBuddy's data folder. Environment
 * variables are checked by name only; their values are never printed.
 */
public final class DoctorCommand {
    private DoctorCommand() {}

    public enum Level { OK, WARN, FAIL }

    public record Check(Level level, String what, String detail) {
        @Override
        public String toString() {
            return String.format("%-5s %s: %s", level, what, detail);
        }
    }

    /**
     * What the checks read, so tests can fake it: the Java version and home, cores, environment, the tracing agent
     * finder, whether a port is busy and whether a health address answers 2xx.
     */
    public record Env(Path cwd, AngioPaths paths, int javaFeature, Path javaHome, int cores, Map<String, String> environment,
                      Function<AngioPaths, Path> agent, Predicate<String> portBusy, Predicate<String> healthy) {
        public static Env real(Path cwd, AngioPaths paths) {
            return new Env(cwd, paths, Runtime.version().feature(), Path.of(System.getProperty("java.home")),
                    Runtime.getRuntime().availableProcessors(), System.getenv(), TracingAgent::find, ReadyCheck::portBusy, ReadyCheck::healthy);
        }
    }

    public static final int MIN_JAVA = 21;
    /** Below this many cores, local mode (app and load on one machine) is tight. */
    public static final int FEW_CORES = 4;
    static final Pattern ENV_REF = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}");

    public static int run(String[] args, Env env, PrintStream out, PrintStream err) {
        String cfgArg = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--config") && i + 1 < args.length) cfgArg = args[++i];
            else {
                err.println("doctor: unexpected argument " + args[i]);
                err.println("usage: devbuddy doctor [--config devbuddy.yml]");
                return 2;
            }
        }
        List<Check> checks = checks(env, cfgArg);
        out.println("DevBuddy doctor");
        for (Check c : checks) out.println("  " + c);
        long fails = checks.stream().filter(c -> c.level() == Level.FAIL).count();
        long warns = checks.stream().filter(c -> c.level() == Level.WARN).count();
        out.println(fails > 0 ? "Fix the FAIL lines before running a test."
                : warns > 0 ? "Ready to test; the WARN lines limit what the report can say." : "Ready to test.");
        return fails > 0 ? 2 : 0;
    }

    public static List<Check> checks(Env env, String cfgArg) {
        List<Check> out = new ArrayList<>();
        out.add(env.javaFeature() >= MIN_JAVA ? new Check(Level.OK, "Java", "version " + env.javaFeature())
                : new Check(Level.FAIL, "Java", "version " + env.javaFeature() + "; DevBuddy needs Java " + MIN_JAVA + " or newer"));
        boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        out.add(Files.isRegularFile(env.javaHome().resolve("bin").resolve(win ? "jcmd.exe" : "jcmd"))
                ? new Check(Level.OK, "jcmd", "found (saves the flight recording before the app stops)")
                : new Check(Level.WARN, "jcmd", "not found in this Java; use a full JDK, or the flight recording summary may be missing"));
        out.add(dataFolder(env.paths()));
        Path agent = env.agent().apply(env.paths());
        out.add(agent != null ? new Check(Level.OK, "Tracing agent", "found and verified (database calls per request are counted)")
                : new Check(Level.WARN, "Tracing agent", "not found or failed its check; database time will be \"not checked\". "
                + "It ships in the package's lib folder (or run tools/angio/fetch-agent)"));
        out.add(env.cores() >= FEW_CORES ? new Check(Level.OK, "CPU", env.cores() + " cores (in local mode your app and DevBuddy share them)")
                : new Check(Level.WARN, "CPU", env.cores() + " cores: in local mode your app and DevBuddy share them, so results at high "
                + "rates are less reliable; remote mode (the app on another machine) gives better numbers"));

        Path cfgFile = env.cwd().resolve(cfgArg == null ? DevBuddyConfig.FILE : cfgArg).toAbsolutePath().normalize();
        if (!Files.isRegularFile(cfgFile)) {
            out.add(new Check(cfgArg == null ? Level.WARN : Level.FAIL, "Config", (cfgArg == null ? DevBuddyConfig.FILE + " not found here" : "file not found")
                    + "; make one with: devbuddy init <path-to-app> --out devbuddy.yml"));
            return out;
        }
        DevBuddyConfig c;
        try {
            c = DevBuddyConfig.read(cfgFile);
        } catch (DevBuddyConfig.ConfigException e) {
            out.add(new Check(Level.FAIL, "Config", e.getMessage()));
            return out;
        }
        out.add(new Check(Level.OK, "Config", "read; " + c.target().mode().name().toLowerCase(java.util.Locale.ROOT) + " mode, target "
                + c.load().targetRate() + " requests per second (" + c.load().explain().replaceAll("\\.$", "") + ")"));
        Path cfgDir = cfgFile.getParent();
        String base = "http://127.0.0.1:" + c.target().port();
        switch (c.target().mode()) {
            case LOCAL -> {
                Path appDir = c.target().appDir() == null ? null : cfgDir.resolve(c.target().appDir()).normalize();
                if (appDir == null || !Files.isDirectory(appDir)) {
                    out.add(new Check(Level.FAIL, "App folder", "target.appDir does not point to a folder"));
                } else {
                    out.add(new Check(Level.OK, "App folder", "found"));
                    out.add(jar(c, appDir));
                }
                out.add(env.portBusy().test(base) ? new Check(Level.FAIL, "Port", c.target().port() + " is in use; stop that process (DevBuddy starts the app there)")
                        : new Check(Level.OK, "Port", c.target().port() + " is free"));
            }
            case ATTACH -> {
                String health = base + c.ready().healthUrl();
                out.add(env.healthy().test(health) ? new Check(Level.OK, "App", "answers at its health page (ready.healthUrl)")
                        : new Check(Level.FAIL, "App", "the health page (ready.healthUrl) did not answer 2xx; start the app first (attach mode uses a running app)"));
            }
            case REMOTE -> out.add(new Check(Level.WARN, "Remote host", "remote mode tests only a host you proved you own: run "
                    + "devbuddy verify-host <https-url>, then devbuddy test --config ... --i-own-this-host"));
        }
        out.addAll(auth(c, env.environment()));
        if (c.load().targetRate() > c.load().maxRequestsPerSecond()) {
            out.add(new Check(Level.WARN, "Load", "the target (" + c.load().targetRate() + " per second) is above load.maxRequestsPerSecond ("
                    + c.load().maxRequestsPerSecond() + "): DevBuddy measures up to the cap and predicts the rest"));
        }
        if (c.start().tracing() && agent == null && c.target().mode() == DevBuddyConfig.Mode.LOCAL) {
            out.add(new Check(Level.WARN, "Tracing", "start.tracing is on, but the agent is missing (see above)"));
        }
        return out;
    }

    static Check dataFolder(AngioPaths paths) {
        try {
            Files.createDirectories(paths.root());
            Path probe = Files.createTempFile(paths.root(), "doctor-", ".tmp");
            Files.delete(probe);
            return new Check(Level.OK, "Data folder", "writable");
        } catch (IOException | RuntimeException e) {
            return new Check(Level.FAIL, "Data folder", "DevBuddy's data folder cannot be written (" + e.getClass().getSimpleName() + ")");
        }
    }

    static Check jar(DevBuddyConfig c, Path appDir) {
        if (c.start().command() != null) return new Check(Level.OK, "Start", "start.command is set");
        try {
            LocalApp.findJar(appDir, c.start().jar());
            return new Check(Level.OK, "App jar", "found" + (c.start().build() == null ? "" : "; DevBuddy rebuilds it first (start.build)"));
        } catch (IOException e) {
            return c.start().build() != null ? new Check(Level.OK, "App jar", "not built yet; DevBuddy builds it first (start.build)")
                    : new Check(Level.FAIL, "App jar", e.getMessage());
        }
    }

    /** The environment variables the auth section needs, by name; a value is never read out. */
    static List<Check> auth(DevBuddyConfig c, Map<String, String> environment) {
        Set<String> names = new LinkedHashSet<>();
        DevBuddyConfig.Auth a = c.auth();
        if (a.type() == DevBuddyConfig.AuthType.HEADER) names.add(a.headerValueEnv());
        if (a.type() == DevBuddyConfig.AuthType.LOGIN_REQUEST && a.login() != null && a.login().body() != null) {
            Matcher m = ENV_REF.matcher(a.login().body());
            while (m.find()) names.add(m.group(1));
        }
        List<Check> out = new ArrayList<>();
        for (String n : names) {
            String v = environment.get(n);
            out.add(v != null && !v.isEmpty() ? new Check(Level.OK, "Auth", "environment variable " + n + " is set")
                    : new Check(Level.FAIL, "Auth", "environment variable " + n + " is not set (auth needs it)"));
        }
        if (names.isEmpty()) out.add(new Check(Level.OK, "Auth", a.type() == DevBuddyConfig.AuthType.NONE ? "none" : "no environment variable needed"));
        return out;
    }
}
