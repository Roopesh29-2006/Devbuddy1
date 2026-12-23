package com.proofix.runner.polyglot;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.List;

/**
 * A detected application stack in any language, along with inferred runtime, port, health path,
 * and install/start commands.
 */
@JsonPropertyOrder({
        "language", "framework", "runtime", "rootPath", "role",
        "defaultPort", "healthPath", "installCommand", "startCommand",
        "startCommandDisplay", "evidence", "database", "testCommand"
})
public record PolyglotStack(
        String language,
        String framework,
        String runtime,
        String rootPath,
        String role,
        int defaultPort,
        String healthPath,
        List<String> installCommand,
        List<String> startCommand,
        String startCommandDisplay,
        List<String> evidence,
        DatabaseUse database,
        String testCommand) {

    /** A stack whose database and test command are not looked for. */
    public PolyglotStack(String language, String framework, String runtime, String rootPath, String role, int defaultPort,
                         String healthPath, List<String> installCommand, List<String> startCommand,
                         String startCommandDisplay, List<String> evidence) {
        this(language, framework, runtime, rootPath, role, defaultPort, healthPath, installCommand, startCommand,
                startCommandDisplay, evidence, DatabaseUse.NONE, "");
    }

    public PolyglotStack {
        language = language == null || language.isBlank() ? "generic" : language;
        framework = framework == null || framework.isBlank() ? "generic-http" : framework;
        runtime = runtime == null || runtime.isBlank() ? "HTTP" : runtime;
        rootPath = rootPath == null || rootPath.isBlank() ? "." : rootPath;
        role = role == null || role.isBlank() ? "backend" : role;
        defaultPort = defaultPort > 0 && defaultPort <= 65535 ? defaultPort : 8080;
        healthPath = healthPath == null || healthPath.isBlank() ? "/" : healthPath;
        installCommand = installCommand == null ? List.of() : List.copyOf(installCommand);
        startCommand = startCommand == null ? List.of() : List.copyOf(startCommand);
        startCommandDisplay = startCommandDisplay == null ? String.join(" ", startCommand) : startCommandDisplay;
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        database = database == null ? DatabaseUse.NONE : database;
        testCommand = testCommand == null ? "" : testCommand;
    }
}
