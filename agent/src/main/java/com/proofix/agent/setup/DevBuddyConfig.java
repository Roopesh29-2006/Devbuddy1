package com.proofix.agent.setup;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code devbuddy.yml}: what {@code devbuddy init} wrote and the person reviewed. Read with a safe YAML
 * loader (plain maps, lists and scalars only); unknown keys are refused so a typo is not silently ignored.
 * Credentials never appear here: only the names of environment variables ({@code ${env:NAME}}).
 * Every error message names the field and never repeats a value.
 */
public record DevBuddyConfig(Target target, Start start, Ready ready, Test test, Load load, Auth auth, Pages pages) {

    public static final String FILE = "devbuddy.yml";

    public enum Mode { LOCAL, ATTACH, REMOTE }

    /** {@code appDir}: the app's repository folder (local mode builds, starts and tests it there). */
    public record Target(Mode mode, String appDir, int port, String url, Integer managementPort) {
        /** scheme://host:port of the app. */
        public String baseUrl() {
            return url != null ? url : "http://localhost:" + port;
        }

        /** scheme://host:port of the management endpoints (health, metrics). */
        public String managementBaseUrl() {
            if (managementPort == null) return baseUrl();
            java.net.URI u = java.net.URI.create(baseUrl());
            return u.getScheme() + "://" + u.getHost() + ":" + managementPort;
        }
    }

    /**
     * How local mode starts the app: {@code build} once, then {@code java <DevBuddy flags> <javaArgs> -jar <jar> <DevBuddy args> <appArgs>};
     * or {@code command} as written (DevBuddy then adds no flags unless it holds {jvmFlags} / {appFlags}).
     */
    public record Start(String build, String jar, String javaArgs, String appArgs, String command, boolean jfr,
                        boolean tracing, boolean exposeMetrics, List<String> passEnv) {
        @Override
        public String toString() {
            return "Start[set]"; // commands are never printed
        }
    }

    public record Ready(String healthUrl, String logLine, int timeoutSeconds) {}

    public record Test(String command, int timeoutSeconds) {
        @Override
        public String toString() {
            return "Test[command " + (command == null ? "none" : "set") + "]";
        }
    }

    /** Rate-based load: levels are requests per second; caps bound every run. */
    public record Load(int targetUsers, double secondsBetweenClicks, int startRate, int secondsPerLevel,
                       int maxRequestsPerSecond, int maxSecondsPerLevel, int maxTotalMinutes, double stopErrorRate,
                       int stopErrorSeconds, int targetP95Ms) {
        /** The plain-words explanation of the target rate. */
        public String explain() {
            return String.format(java.util.Locale.ROOT, "%,d people, each clicking every %s seconds, send about %,d requests per second "
                    + "(%,d / %s).", targetUsers, num(secondsBetweenClicks), targetRate(), targetUsers, num(secondsBetweenClicks));
        }

        private static String num(double d) {
            return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
        }

        /** Where the response-time goal came from, for the report: the default, or the person's own value. */
        public String goalSource() {
            return targetP95Ms == DEFAULT_TARGET_P95_MS ? "default; change load.targetP95Ms in devbuddy.yml" : "from devbuddy.yml";
        }

        /** targetUsers / secondsBetweenClicks, rounded up. */
        public int targetRate() {
            return (int) Math.ceil(targetUsers / secondsBetweenClicks);
        }
    }

    public enum AuthType { NONE, HEADER, LOGIN_REQUEST }

    public enum TokenFrom { COOKIE, JSON, HEADER }

    /**
     * {@code header}: {@code headerName: <prefix><value of headerValueEnv>}. {@code login}: one login request per run.
     */
    public record Auth(AuthType type, String headerName, String headerValueEnv, String headerPrefix, Login login) {}

    /**
     * {@code body} may hold {@code ${env:NAME}} placeholders (filled at run time, never saved). The token is taken
     * from the response's cookies ({@code COOKIE}: every Set-Cookie is kept), a JSON field ({@code JSON}:
     * {@code tokenField}, sent as {@code sendHeader: <sendPrefix><token>}) or a response header ({@code HEADER}).
     */
    public record Login(String method, String path, String contentType, String body, TokenFrom tokenFrom,
                        String tokenField, String sendHeader, String sendPrefix) {}

    /**
     * {@code include}: pages to test (empty: every GET page the scan found). {@code allowWrite}: non-GET pages
     * that may run. {@code samples}: path variable name, or "METHOD /path" + " " + name, to a value.
     * {@code bodies}: "METHOD /path" to a request body file.
     */
    public record Pages(List<String> include, List<String> exclude, List<String> allowWrite, Map<String, String> samples,
                        Map<String, String> bodies, boolean discoverIds) {
        public Pages(List<String> include, List<String> exclude, List<String> allowWrite, Map<String, String> samples,
                     Map<String, String> bodies) {
            this(include, exclude, allowWrite, samples, bodies, true);
        }
    }

    /** A wrong or missing field; the message names it and is safe to print. */
    public static final class ConfigException extends Exception {
        public ConfigException(String message) {
            super(message);
        }
    }

    // --- defaults and limits ---------------------------------------------------------------------
    public static final int DEFAULT_START_RATE = 25;
    public static final int DEFAULT_SECONDS_PER_LEVEL = 30;
    public static final int DEFAULT_MAX_RATE = 2000;
    public static final int HARD_MAX_RATE = 20_000;
    public static final int DEFAULT_MAX_SECONDS_PER_LEVEL = 120;
    public static final int DEFAULT_MAX_TOTAL_MINUTES = 15;
    public static final double DEFAULT_STOP_ERROR_RATE = 0.20;
    public static final int DEFAULT_STOP_ERROR_SECONDS = 5;
    public static final int DEFAULT_READY_TIMEOUT_S = 180;
    public static final int DEFAULT_TARGET_P95_MS = 1000;
    public static final int DEFAULT_TEST_TIMEOUT_S = 600;
    public static final String TOKEN_ENV = "DEVBUDDY_AUTH_TOKEN";

    static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{env:([^}]*)}");
    static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}");
    static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    // --- reading -----------------------------------------------------------------------------------

    public static DevBuddyConfig read(Path file) throws ConfigException {
        String text;
        try {
            if (Files.size(file) > 256 * 1024) throw new ConfigException(file.getFileName() + " is larger than 256 KB");
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ConfigException(file.getFileName() + " could not be read");
        }
        return parse(text);
    }

    public static DevBuddyConfig parse(String yaml) throws ConfigException {
        LoaderOptions o = new LoaderOptions();
        o.setAllowDuplicateKeys(false);
        o.setMaxAliasesForCollections(10);
        o.setCodePointLimit(256 * 1024);
        Object root;
        try {
            root = new Yaml(new SafeConstructor(o)).load(yaml);
        } catch (YAMLException e) {
            throw new ConfigException("devbuddy.yml is not valid YAML (check the indentation near the line it names: "
                    + firstLine(e.getMessage()) + ")");
        }
        Node n = new Node("", root == null ? Map.of() : root);
        n.only("target", "start", "ready", "test", "load", "auth", "pages");

        Node t = n.child("target");
        t.only("mode", "appDir", "port", "url", "managementPort");
        Mode mode = t.enumOf("mode", Mode.class, Mode.LOCAL);
        int port = t.integer("port", 8080, 1, 65535);
        String url = t.string("url", null);
        Integer mgmt = t.has("managementPort") ? t.integer("managementPort", 0, 1, 65535) : null;
        String appDir = t.string("appDir", null);
        if (mode == Mode.LOCAL && appDir == null) throw new ConfigException("target.appDir is required in local mode (the app's folder)");
        if (mode == Mode.REMOTE) {
            if (url == null || !url.toLowerCase(Locale.ROOT).startsWith("https://")) {
                throw new ConfigException("target.url must be the https:// address of the staging server in remote mode");
            }
        } else if (url != null) {
            throw new ConfigException("target.url is only for remote mode; local and attach use target.port on localhost");
        }
        if (url != null) url = stripSlash(url);

        Node s = n.child("start");
        s.only("build", "jar", "javaArgs", "appArgs", "command", "jfr", "tracing", "exposeMetrics", "passEnv");
        List<String> passEnv = s.stringList("passEnv");
        for (String e : passEnv) {
            if (!ENV_NAME.matcher(e).matches()) throw new ConfigException("start.passEnv lists environment variable names only");
        }
        Start start = new Start(s.string("build", null), s.string("jar", null), s.string("javaArgs", ""), s.string("appArgs", ""),
                s.string("command", null), s.bool("jfr", true), s.bool("tracing", true), s.bool("exposeMetrics", true),
                List.copyOf(passEnv));
        if (mode == Mode.LOCAL && start.command() == null && start.jar() == null) {
            throw new ConfigException("start.jar (or start.command) is required in local mode");
        }

        Node r = n.child("ready");
        r.only("healthUrl", "logLine", "timeoutSeconds");
        String health = r.string("healthUrl", null);
        if (health == null) throw new ConfigException("ready.healthUrl is required (a path like /actuator/health that answers 2xx when the app is up)");
        if (!health.startsWith("/") || health.chars().anyMatch(c -> c <= ' ' || c > '~')) {
            throw new ConfigException("ready.healthUrl must be a path like /actuator/health");
        }
        Ready ready = new Ready(health, r.string("logLine", null), r.integer("timeoutSeconds", DEFAULT_READY_TIMEOUT_S, 5, 1800));

        Node te = n.child("test");
        te.only("command", "timeoutSeconds");
        Test test = new Test(te.string("command", null), te.integer("timeoutSeconds", DEFAULT_TEST_TIMEOUT_S, 30, 3600));

        Node l = n.child("load");
        l.only("targetUsers", "secondsBetweenClicks", "startRate", "secondsPerLevel", "maxRequestsPerSecond",
                "maxSecondsPerLevel", "maxTotalMinutes", "stopErrorRate", "stopErrorSeconds", "targetP95Ms");
        int maxRate = l.integer("maxRequestsPerSecond", DEFAULT_MAX_RATE, 1, HARD_MAX_RATE);
        int maxLevel = l.integer("maxSecondsPerLevel", DEFAULT_MAX_SECONDS_PER_LEVEL, 5, 600);
        Load load = new Load(l.integer("targetUsers", 100, 1, 10_000_000), l.decimal("secondsBetweenClicks", 10, 0.1, 3600),
                l.integer("startRate", DEFAULT_START_RATE, 1, maxRate), l.integer("secondsPerLevel", DEFAULT_SECONDS_PER_LEVEL, 5, maxLevel),
                maxRate, maxLevel, l.integer("maxTotalMinutes", DEFAULT_MAX_TOTAL_MINUTES, 1, 120),
                l.decimal("stopErrorRate", DEFAULT_STOP_ERROR_RATE, 0.01, 1), l.integer("stopErrorSeconds", DEFAULT_STOP_ERROR_SECONDS, 1, 60),
                l.integer("targetP95Ms", DEFAULT_TARGET_P95_MS, 50, 60_000));

        Auth auth = auth(n.child("auth"));

        Node p = n.child("pages");
        p.only("include", "exclude", "allowWrite", "samples", "bodies", "discoverIds");
        List<String> include = pageList(p, "include");
        List<String> exclude = pageList(p, "exclude");
        List<String> allowWrite = pageList(p, "allowWrite");
        for (String w : allowWrite) {
            if (!WRITE_METHODS.contains(w.substring(0, w.indexOf(' ')))) {
                throw new ConfigException("pages.allowWrite lists only POST, PUT, PATCH or DELETE pages");
            }
        }
        Pages pages = new Pages(include, exclude, allowWrite, p.stringMap("samples"), p.stringMap("bodies"), p.bool("discoverIds", true));
        return new DevBuddyConfig(new Target(mode, appDir, port, url, mgmt), start, ready, test, load, auth, pages);
    }

    private static Auth auth(Node a) throws ConfigException {
        a.only("type", "headerName", "headerValueEnv", "headerPrefix", "login");
        AuthType type = a.enumOf("type", AuthType.class, AuthType.NONE);
        String headerName = a.string("headerName", "Authorization");
        if (!HEADER_NAME.matcher(headerName).matches()) throw new ConfigException("auth.headerName is not a valid header name");
        String env = a.string("headerValueEnv", TOKEN_ENV);
        if (!ENV_NAME.matcher(env).matches()) throw new ConfigException("auth.headerValueEnv must be an environment variable name");
        Login login = null;
        if (type == AuthType.LOGIN_REQUEST) {
            Node l = a.child("login");
            l.only("method", "path", "contentType", "body", "tokenFrom", "tokenField", "sendHeader", "sendPrefix");
            String method = l.string("method", "POST").toUpperCase(Locale.ROOT);
            if (!Set.of("POST", "PUT", "GET").contains(method)) throw new ConfigException("auth.login.method must be POST, PUT or GET");
            String path = l.string("path", null);
            if (path == null || !path.startsWith("/")) throw new ConfigException("auth.login.path must be a path like /login");
            String body = l.string("body", null);
            if (body != null) checkPlaceholders(body, "auth.login.body");
            String send = l.string("sendHeader", "Authorization");
            if (!HEADER_NAME.matcher(send).matches()) throw new ConfigException("auth.login.sendHeader is not a valid header name");
            login = new Login(method, path, l.string("contentType", "application/json"), body,
                    l.enumOf("tokenFrom", TokenFrom.class, TokenFrom.COOKIE), l.string("tokenField", "token"), send,
                    l.string("sendPrefix", "Bearer "));
        } else if (a.has("login")) {
            throw new ConfigException("auth.login is only used with auth.type: login-request");
        }
        return new Auth(type, headerName, env, a.string("headerPrefix", ""), login);
    }

    /** Every ${env:NAME} must name a valid variable; values are filled only at run time. */
    static void checkPlaceholders(String text, String field) throws ConfigException {
        var m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            if (!ENV_NAME.matcher(m.group(1)).matches()) throw new ConfigException(field + " has a ${env:...} placeholder with an invalid name");
        }
    }

    private static List<String> pageList(Node p, String key) throws ConfigException {
        List<String> out = new ArrayList<>();
        for (String s : p.stringList(key)) out.add(page(s, "pages." + key));
        return List.copyOf(out);
    }

    /** "get /x" -> "GET /x"; refuses anything else. */
    public static String page(String s, String field) throws ConfigException {
        String[] parts = s.strip().split("\\s+");
        if (parts.length != 2 || !parts[1].startsWith("/")) throw new ConfigException(field + " entries look like \"GET /path\"");
        String m = parts[0].toUpperCase(Locale.ROOT);
        if (!m.equals("GET") && !WRITE_METHODS.contains(m)) throw new ConfigException(field + " has an unknown HTTP method");
        return m + " " + parts[1];
    }

    private static String stripSlash(String u) {
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String l = i < 0 ? s : s.substring(0, i);
        return l.length() > 120 ? l.substring(0, 120) : l;
    }

    /** One mapping in the file, with its dotted path for messages. */
    private record Node(String path, Object value) {
        Map<?, ?> map() throws ConfigException {
            if (value instanceof Map<?, ?> m) return m;
            throw new ConfigException((path.isEmpty() ? "devbuddy.yml" : path) + " must be a section of fields");
        }

        String at(String k) {
            return path.isEmpty() ? k : path + "." + k;
        }

        void only(String... keys) throws ConfigException {
            Set<String> ok = Set.of(keys);
            for (Object k : map().keySet()) {
                if (!ok.contains(String.valueOf(k))) {
                    throw new ConfigException("unknown field " + at(String.valueOf(k)) + " (allowed: " + String.join(", ", keys) + ")");
                }
            }
        }

        boolean has(String k) throws ConfigException {
            return map().get(k) != null;
        }

        Node child(String k) throws ConfigException {
            Object v = map().get(k);
            return new Node(at(k), v == null ? Map.of() : v);
        }

        String string(String k, String def) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return def;
            if (v instanceof Map || v instanceof List) throw new ConfigException(at(k) + " must be a single value");
            String s = String.valueOf(v);
            return s.isBlank() ? def : s;
        }

        boolean bool(String k, boolean def) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return def;
            if (v instanceof Boolean b) return b;
            throw new ConfigException(at(k) + " must be true or false");
        }

        int integer(String k, int def, int min, int max) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return def;
            if (!(v instanceof Integer i) || i < min || i > max) {
                throw new ConfigException(at(k) + " must be a whole number from " + min + " to " + max);
            }
            return i;
        }

        double decimal(String k, double def, double min, double max) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return def;
            if (!(v instanceof Number num) || num.doubleValue() < min || num.doubleValue() > max) {
                throw new ConfigException(at(k) + " must be a number from " + min + " to " + max);
            }
            return num.doubleValue();
        }

        <E extends Enum<E>> E enumOf(String k, Class<E> type, E def) throws ConfigException {
            String s = string(k, null);
            if (s == null) return def;
            try {
                return Enum.valueOf(type, s.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException e) {
                List<String> names = new ArrayList<>();
                for (E c : type.getEnumConstants()) names.add(c.name().toLowerCase(Locale.ROOT).replace('_', '-'));
                throw new ConfigException(at(k) + " must be one of " + String.join(", ", names));
            }
        }

        List<String> stringList(String k) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return List.of();
            if (!(v instanceof List<?> l)) throw new ConfigException(at(k) + " must be a list");
            List<String> out = new ArrayList<>();
            for (Object o : l) {
                if (o == null || o instanceof Map || o instanceof List) throw new ConfigException(at(k) + " must be a list of single values");
                out.add(String.valueOf(o));
            }
            return out;
        }

        Map<String, String> stringMap(String k) throws ConfigException {
            Object v = map().get(k);
            if (v == null) return Map.of();
            if (!(v instanceof Map<?, ?> m)) throw new ConfigException(at(k) + " must be a section of name: value lines");
            Map<String, String> out = new LinkedHashMap<>();
            for (var e : m.entrySet()) {
                if (e.getValue() == null || e.getValue() instanceof Map || e.getValue() instanceof List) {
                    throw new ConfigException(at(k) + " values must be single values");
                }
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
            return Map.copyOf(out);
        }
    }
}
