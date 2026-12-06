package com.proofix.agent.setup;

import com.proofix.agent.setup.InitDetector.BuildTool;
import com.proofix.agent.setup.InitDetector.Detected;
import com.proofix.runner.facts.model.Endpoint;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Writes the {@code devbuddy.yml} that {@code init} proposes: every field with a comment saying what it does,
 * what was detected and what to change. The person reviews and edits it; DevBuddy reads it back with
 * {@link DevBuddyConfig#parse}. No secret ever goes in: only environment variable names.
 */
public final class ConfigWriter {
    private ConfigWriter() {}

    /** {@code appDir}: the folder as the person gave it; {@code windows}: which wrapper script to use. */
    public static String write(Detected d, String appDir, boolean windows) {
        StringBuilder y = new StringBuilder();
        String moduleDir = d.appDir().equals(".") ? "" : d.appDir() + "/";
        boolean maven = d.buildTool() == BuildTool.MAVEN;
        String tool = maven ? (d.wrapper() ? (windows ? "mvnw.cmd" : "./mvnw") : "mvn")
                : (d.wrapper() ? (windows ? "gradlew.bat" : "./gradlew") : "gradle");
        String build = maven ? tool + " -q -DskipTests package" : tool + " -q bootJar -x test";
        String jar = maven ? moduleDir + "target/*.jar" : moduleDir + "build/libs/*.jar";
        String testCmd = maven ? tool + " test" : tool + " test";

        y.append("# devbuddy.yml: written by `devbuddy init`. Review every field, then run `devbuddy test`.\n");
        y.append("# Detected: ").append(maven ? "Maven" : "Gradle").append(d.wrapper() ? " (wrapper)" : " (no wrapper)")
                .append(", Spring Boot ").append(orUnknown(d.bootVersion()))
                .append(", main class ").append(orUnknown(d.mainClass()))
                .append(", Actuator ").append(d.actuator() ? "yes" : "no")
                .append(", datasource ").append(d.hasDatasource() ? String.join(", ", d.datasource().values()) : "none found")
                .append(".\n");
        for (String n : d.notes()) y.append("# Note: ").append(n).append(".\n");
        y.append("# Secrets never go in this file: only the NAMES of environment variables that hold them.\n\n");

        y.append("target:\n");
        y.append("  # local:  DevBuddy builds, starts and stops your app on this machine (experiments allowed).\n");
        y.append("  # attach: your app already runs on this machine; DevBuddy never restarts it (no experiments).\n");
        y.append("  # remote: your app runs on a staging server you own (needs `devbuddy verify-host` and --i-own-this-host).\n");
        y.append("  mode: local\n");
        y.append("  # The app's folder (local mode builds, starts and tests it there).\n");
        y.append("  appDir: ").append(q(appDir)).append('\n');
        y.append("  # The port your app listens on (server.port");
        if (d.ports().isEmpty()) y.append("; not set in the config, so Spring Boot's default 8080");
        else d.ports().forEach((p, v) -> y.append("; ").append(p).append(": ").append(v));
        y.append(").\n");
        y.append("  port: ").append(d.port()).append('\n');
        if (d.managementPort() != null && d.managementPort().matches("\\d{1,5}")) {
            y.append("  # Actuator runs on its own port (management.server.port).\n");
            y.append("  managementPort: ").append(d.managementPort()).append('\n');
        } else {
            y.append("  # managementPort: 8081   # only if Actuator runs on a separate port\n");
        }
        y.append("  # url: https://staging.example.com   # remote mode only\n\n");

        y.append("start:\n");
        y.append("  # Run once before the app starts (local mode). Leave empty if the jar is already built.\n");
        y.append("  build: ").append(q(build)).append('\n');
        y.append("  # The jar to start: java <DevBuddy flags> <javaArgs> -jar <jar> <DevBuddy args> <appArgs>.\n");
        y.append("  # A * picks the newest matching jar (\"-plain\" jars are skipped).\n");
        y.append("  jar: ").append(q(jar)).append('\n');
        y.append("  # Your own JVM flags, e.g. -Xmx1g.\n");
        y.append("  javaArgs: ''\n");
        y.append("  # Your own app arguments, e.g. --spring.profiles.active=").append(firstProfile(d)).append('\n');
        y.append("  appArgs: ''\n");
        y.append("  # DevBuddy hides environment variables whose names contain KEY, SECRET, TOKEN or PASSWORD from your app.\n");
        y.append("  # List here the ones your app needs to start (names only), e.g. [DB_PASSWORD].\n");
        y.append("  passEnv: []\n");
        y.append("  # Instead of build + jar you may give the whole start command; put {jvmFlags} and {appFlags} in it\n");
        y.append("  # where DevBuddy's flags belong, or they are left out.\n");
        y.append("  # command: 'java {jvmFlags} -jar app.jar {appFlags}'\n");
        y.append("  # Added to this start only (local mode); your files are never changed. Each is listed in the report.\n");
        y.append("  #   jfr: a Java Flight Recording of the test (CPU, GC, locks, hot methods).\n");
        y.append("  jfr: true\n");
        y.append("  #   tracing: the OpenTelemetry Java agent from the DevBuddy package's lib folder (database calls per request,\n");
        y.append("  #            a 2% sample, traces to a local file only).\n");
        y.append("  tracing: true\n");
        y.append("  #   exposeMetrics: --management.endpoints.web.exposure.include=health,metrics (needs Actuator).\n");
        y.append("  exposeMetrics: ").append(d.actuator()).append("\n\n");

        y.append("ready:\n");
        y.append("  # The app is up when this answers 2xx.");
        y.append(d.actuator() ? " Actuator is present, so its health page is used.\n"
                : " No Actuator was found: put a page that answers 200 when the app is up.\n");
        y.append("  healthUrl: ").append(q(d.actuator() ? d.healthPath() : (d.contextPath() == null ? "/" : d.contextPath()))).append('\n');
        y.append("  # Optional: also wait for a line of the app's output containing this text.\n");
        y.append("  # logLine: 'Started '\n");
        y.append("  timeoutSeconds: ").append(DevBuddyConfig.DEFAULT_READY_TIMEOUT_S).append("\n\n");

        y.append("test:\n");
        y.append("  # Your tests; DevBuddy runs them only to prove a fix, on a copy of the code.\n");
        y.append("  command: ").append(q(testCmd)).append('\n');
        y.append("  timeoutSeconds: ").append(DevBuddyConfig.DEFAULT_TEST_TIMEOUT_S).append("\n\n");

        y.append("load:\n");
        y.append("  # How many people use the app at the same time, and how many seconds each waits between clicks.\n");
        y.append("  # DevBuddy aims at targetUsers / secondsBetweenClicks requests per second (100 / 10 = 10 per second).\n");
        y.append("  targetUsers: 100\n");
        y.append("  secondsBetweenClicks: 10\n");
        y.append("  # The response-time goal: the slowest 5% of requests must answer within this many milliseconds.\n");
        y.append("  targetP95Ms: ").append(DevBuddyConfig.DEFAULT_TARGET_P95_MS).append('\n');
        y.append("  # Levels start here and double (requests per second) until the target, the breaking point or a cap.\n");
        y.append("  startRate: ").append(DevBuddyConfig.DEFAULT_START_RATE).append('\n');
        y.append("  secondsPerLevel: ").append(DevBuddyConfig.DEFAULT_SECONDS_PER_LEVEL).append('\n');
        y.append("  # Caps: never more than this many requests per second, seconds per level, minutes in all.\n");
        y.append("  maxRequestsPerSecond: ").append(DevBuddyConfig.DEFAULT_MAX_RATE).append('\n');
        y.append("  maxSecondsPerLevel: ").append(DevBuddyConfig.DEFAULT_MAX_SECONDS_PER_LEVEL).append('\n');
        y.append("  maxTotalMinutes: ").append(DevBuddyConfig.DEFAULT_MAX_TOTAL_MINUTES).append('\n');
        y.append("  # Stop at once when more than this share of requests fails for stopErrorSeconds seconds in a row.\n");
        y.append("  stopErrorRate: ").append(DevBuddyConfig.DEFAULT_STOP_ERROR_RATE).append('\n');
        y.append("  stopErrorSeconds: ").append(DevBuddyConfig.DEFAULT_STOP_ERROR_SECONDS).append("\n\n");

        y.append("auth:\n");
        y.append("  # none | header | login-request\n");
        y.append("  type: none\n");
        y.append("  # header: sends <headerName>: <headerPrefix><value of the env var headerValueEnv>\n");
        y.append("  # headerName: Authorization\n");
        y.append("  # headerValueEnv: ").append(DevBuddyConfig.TOKEN_ENV).append('\n');
        y.append("  # headerPrefix: 'Bearer '\n");
        y.append("  # login-request: DevBuddy logs in once per run and again once after a 401.\n");
        y.append("  # login:\n");
        y.append("  #   method: POST\n");
        y.append("  #   path: /login\n");
        y.append("  #   contentType: application/json\n");
        y.append("  #   body: '{\"username\":\"${env:DEVBUDDY_USER}\",\"password\":\"${env:DEVBUDDY_PASSWORD}\"}'\n");
        y.append("  #   tokenFrom: cookie        # cookie | json | header\n");
        y.append("  #   tokenField: token        # json: the field holding the token; header: the response header\n");
        y.append("  #   sendHeader: Authorization\n");
        y.append("  #   sendPrefix: 'Bearer '\n\n");

        List<String> gets = new ArrayList<>();
        List<String> writes = new ArrayList<>();
        TreeSet<String> vars = new TreeSet<>();
        for (Endpoint e : d.endpoints()) {
            if (e.path() == null) continue;
            String p = e.method() + " " + e.path();
            (e.method().equals("GET") ? gets : writes).add(p);
            if (e.pathVariables() != null) vars.addAll(e.pathVariables());
        }
        y.append("pages:\n");
        y.append("  # Pages found in your code (").append(gets.size()).append(" GET, ").append(writes.size()).append(" others):\n");
        for (String g : gets) y.append("  #   ").append(g).append('\n');
        for (String w : writes) y.append("  #   ").append(w).append("   (not tested unless listed in allowWrite)\n");
        y.append("  # Which pages to test (empty: every GET page above). Each user's click goes to the next page in turn.\n");
        y.append("  include: []\n");
        y.append("  # Pages to leave out, e.g. one that fails on purpose.\n");
        y.append("  exclude: []\n");
        y.append("  # WARNING: POST/PUT/PATCH/DELETE pages listed here CREATE OR CHANGE DATA. Run them only against a test database.\n");
        y.append("  allowWrite: []\n");
        y.append("  # Real ids: before the test DevBuddy reads your list pages (GET only) and takes ids from their links, then sends\n");
        y.append("  # each request to the next id in turn. The ids are never printed or saved. false: use only the samples below.\n");
        y.append("  discoverIds: true\n");
        y.append("  # Values for path variables ({id} -> 1), used when no id could be read from the app. A page whose variable\n");
        y.append("  # has neither is skipped (the report says why). Use a name for every page, or 'GET /path/{id} id' for one page.\n");
        if (vars.isEmpty()) {
            y.append("  samples: {}\n");
        } else {
            y.append("  samples:\n");
            for (String v : vars) y.append("    # ").append(v).append(": 1\n");
        }
        y.append("  # Request body files for allowWrite pages: 'POST /path': body.json\n");
        y.append("  bodies: {}\n");
        return y.toString();
    }

    private static String firstProfile(Detected d) {
        for (Map.Entry<String, String> e : d.ports().entrySet()) if (!e.getKey().equals("default")) return e.getKey();
        for (String p : d.datasource().keySet()) if (!p.equals("default")) return p;
        return "<profile>";
    }

    private static String orUnknown(String s) {
        return s == null ? "unknown" : s;
    }

    /** A single-quoted YAML scalar. */
    static String q(String s) {
        return "'" + s.replace("'", "''") + "'";
    }
}
