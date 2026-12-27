package com.proofix.runner.polyglot;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Complete universal analysis of any repository (Java, Python, Node/TS, Go, Rust, or generic HTTP).
 */
@JsonPropertyOrder({
        "repoName", "repoPath", "primaryLanguage", "primaryFramework", "runtime",
        "defaultPort", "suggestedBaseUrl", "healthPath", "installCommand",
        "startCommand", "startCommandDisplay", "stacks", "endpoints",
        "totalFilesScanned", "hasJavaCodeMapSupport", "warnings",
        "appPath", "database", "testCommand", "pagesFrom", "summary"
})
public record RepoAnalysis(
        String repoName,
        Path repoPath,
        String primaryLanguage,
        String primaryFramework,
        String runtime,
        int defaultPort,
        String suggestedBaseUrl,
        String healthPath,
        List<String> installCommand,
        List<String> startCommand,
        String startCommandDisplay,
        List<PolyglotStack> stacks,
        List<PolyglotEndpoint> endpoints,
        int totalFilesScanned,
        boolean hasJavaCodeMapSupport,
        List<String> warnings,
        String appPath,
        DatabaseUse database,
        String testCommand,
        String pagesFrom) {

    /** How the page list was made, in the words shown to the person. */
    public static final String FROM_RUNNING_APP = "from the running app";
    public static final String FROM_CODE = "from code, may be incomplete";

    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("python", "Python"), Map.entry("javascript", "Node"), Map.entry("typescript", "Node"),
            Map.entry("go", "Go"), Map.entry("flask", "Flask"), Map.entry("django", "Django"),
            Map.entry("fastapi", "FastAPI"), Map.entry("express", "Express"), Map.entry("fastify", "Fastify"),
            Map.entry("nestjs", "NestJS"), Map.entry("nextjs", "Next.js"), Map.entry("node-http", "plain Node HTTP"),
            Map.entry("go-http", "net/http"), Map.entry("gin", "Gin"), Map.entry("python-http", "plain Python"),
            Map.entry("python-script", "plain Python"));

    public RepoAnalysis {
        repoName = repoName == null || repoName.isBlank() ? "repository" : repoName;
        primaryLanguage = primaryLanguage == null || primaryLanguage.isBlank() ? "generic" : primaryLanguage;
        primaryFramework = primaryFramework == null || primaryFramework.isBlank() ? "generic-http" : primaryFramework;
        runtime = runtime == null || runtime.isBlank() ? "HTTP" : runtime;
        defaultPort = defaultPort > 0 && defaultPort <= 65535 ? defaultPort : 8080;
        suggestedBaseUrl = suggestedBaseUrl == null || suggestedBaseUrl.isBlank()
                ? "http://127.0.0.1:" + defaultPort
                : suggestedBaseUrl;
        healthPath = healthPath == null || healthPath.isBlank() ? "/" : healthPath;
        installCommand = installCommand == null ? List.of() : List.copyOf(installCommand);
        startCommand = startCommand == null ? List.of() : List.copyOf(startCommand);
        startCommandDisplay = startCommandDisplay == null ? String.join(" ", startCommand) : startCommandDisplay;
        stacks = stacks == null ? List.of() : List.copyOf(stacks);
        endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        appPath = appPath == null || appPath.isBlank() ? "." : appPath;
        database = database == null ? DatabaseUse.NONE : database;
        testCommand = testCommand == null ? "" : testCommand;
        pagesFrom = pagesFrom == null || pagesFrom.isBlank() ? FROM_CODE : pagesFrom;
    }

    /** The same analysis with another page list. */
    public RepoAnalysis withPages(List<PolyglotEndpoint> pages, String from) {
        return new RepoAnalysis(repoName, repoPath, primaryLanguage, primaryFramework, runtime, defaultPort, suggestedBaseUrl,
                healthPath, installCommand, startCommand, startCommandDisplay, stacks, pages, totalFilesScanned,
                hasJavaCodeMapSupport, warnings, appPath, database, testCommand, from);
    }

    /** The same analysis with the start command as shown to the person (it may begin with settings, NAME=value). */
    public RepoAnalysis withStart(String display) {
        return new RepoAnalysis(repoName, repoPath, primaryLanguage, primaryFramework, runtime, defaultPort, suggestedBaseUrl,
                healthPath, installCommand, startCommand, display, stacks, endpoints, totalFilesScanned,
                hasJavaCodeMapSupport, warnings, appPath, database, testCommand, pagesFrom);
    }

    /** One path is one page, however many methods it takes: the one number of pages that DevBuddy shows. */
    public long pages() {
        return endpoints.stream().map(PolyglotEndpoint::path).distinct().count();
    }

    /** "12 pages (from the running app)": one path is one page, however many methods it takes. */
    public String pagesText() {
        long n = pages();
        if (n == 0 && pagesFrom.equals(FROM_CODE)) return "no pages found in the code yet";
        return n + (n == 1 ? " page (" : " pages (") + pagesFrom + ")";
    }

    /** What was found, in plain words, for the person to confirm or edit; "" for Java, which has its own flow. */
    @JsonProperty("summary")
    public String summary() {
        if (primaryLanguage.equals("java")) return "";
        return name(primaryLanguage) + " app, " + name(primaryFramework) + ", " + pagesText() + ", " + database.plain()
                + ". Start with: " + (startCommandDisplay.isBlank() ? "not found, type it in" : startCommandDisplay)
                + ". Tests: " + (testCommand.isBlank() ? "none found, type the command if you have some" : testCommand) + ". OK?";
    }

    private static String name(String id) {
        return NAMES.getOrDefault(id.toLowerCase(Locale.ROOT), id);
    }
}
