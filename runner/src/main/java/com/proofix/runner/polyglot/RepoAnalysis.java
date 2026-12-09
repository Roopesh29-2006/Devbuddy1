package com.proofix.runner.polyglot;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.nio.file.Path;
import java.util.List;

/**
 * Complete universal analysis of any repository (Java, Python, Node/TS, Go, Rust, or generic HTTP).
 */
@JsonPropertyOrder({
        "repoName", "repoPath", "primaryLanguage", "primaryFramework", "runtime",
        "defaultPort", "suggestedBaseUrl", "healthPath", "installCommand",
        "startCommand", "startCommandDisplay", "stacks", "endpoints",
        "totalFilesScanned", "hasJavaCodeMapSupport", "warnings"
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
        List<String> warnings) {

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
    }
}
