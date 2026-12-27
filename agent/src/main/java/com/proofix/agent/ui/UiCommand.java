package com.proofix.agent.ui;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Standalone DevBuddy Web UI launcher ({@code devbuddy-agent ui [--port <n>] [--repo <url-or-path>] [--base-url <url>] [--no-browser]}
 * and {@code devbuddy-agent chat --ui} without {@code --graph} or {@code GOOGLE_API_KEY}).
 * Starts the live 1-second CPU/resource telemetry SSE stream, transparent calculations panel, real-time repo cloner,
 * universal multi-language Quick Check, and PR Proof Card export without requiring an API key or pre-scanned code map.
 */
public final class UiCommand {
    private UiCommand() {}

    public static final String USAGE = "usage: devbuddy ui [--port <n>] [--repo <git-url-or-path>] [--base-url <url>] [--no-browser]";

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, Clock.systemDefaultZone(), Browser::open);
    }

    public static int run(String[] args, PrintStream out, PrintStream err, Clock clock, Consumer<URI> browser) {
        int port = 0;
        String repo = null;
        String baseUrl = null;
        boolean noBrowser = false;

        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--help", "-h" -> {
                    out.println(USAGE);
                    return 0;
                }
                case "--no-browser" -> noBrowser = true;
                case "--port", "--ui-port" -> {
                    if (i + 1 >= args.length) {
                        err.println("ui: " + a + " needs a port number (1024 to 65535)");
                        return 2;
                    }
                    String v = args[++i];
                    if (!v.matches("\\d{4,5}") || Integer.parseInt(v) < 1024 || Integer.parseInt(v) > 65535) {
                        err.println("ui: " + a + " must be 1024 to 65535");
                        return 2;
                    }
                    port = Integer.parseInt(v);
                }
                case "--repo" -> {
                    if (i + 1 >= args.length) {
                        err.println("ui: --repo needs a Git URL or local path");
                        return 2;
                    }
                    repo = args[++i];
                }
                case "--base-url" -> {
                    if (i + 1 >= args.length) {
                        err.println("ui: --base-url needs a URL like http://127.0.0.1:8080");
                        return 2;
                    }
                    baseUrl = args[++i];
                }
                default -> {
                    err.println("ui: unknown option " + a);
                    err.println(USAGE);
                    return 2;
                }
            }
        }
        return runStandalone(port, repo, baseUrl, noBrowser, out, err, clock, browser);
    }

    public static int runStandalone(int port, String repo, String baseUrl, boolean noBrowser,
                                    PrintStream out, PrintStream err, Clock clock, Consumer<URI> browser) {
        Page page;
        try {
            page = Page.start(port, out, clock);
        } catch (IOException e) {
            err.println("ui: the DevBuddy page could not start on 127.0.0.1"
                    + (port == 0 ? "" : ":" + port) + " (" + e.getClass().getSimpleName() + ")");
            return 2;
        }
        Thread hook = new Thread(() -> page.close("DevBuddy UI stopped."), "devbuddy-close-standalone-ui");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            out.println("DevBuddy page: " + page.server().link() + (noBrowser ? "" : " (opened in your browser)"));
            out.flush();
            if (!noBrowser && browser != null) {
                try {
                    browser.accept(page.server().link());
                } catch (RuntimeException x) {
                    out.println("Open that link in your browser.");
                }
            }

            Map<String, Object> config = new LinkedHashMap<>();
            config.put("standalone", true);
            config.put("baseUrl", baseUrl == null ? "" : baseUrl);
            config.put("map", "Any-Repo mode");
            config.put("ai", ai(System::getenv));
            config.put("target", "p95 < 1000 ms");
            config.put("targetP95Ms", 1000);
            config.put("appStarted", false);
            config.put("testCommand", false);
            config.put("pages", List.of());
            page.events().emit("config", config);

            if (repo != null && !repo.isBlank()) {
                try {
                    page.workbench().cloneAndAnalyze(repo);
                } catch (IOException | RuntimeException e) {
                    page.events().emit("error", Map.of("text", "Could not open " + repo + ": " + e.getMessage()));
                }
            }

            out.println("DevBuddy standalone UI is running (live telemetry + repo cloner + PR proof cards). Click 'End session' or press Ctrl+C to stop.");
            out.flush();

            while (true) {
                UiInput.Input in = page.input().take();
                if (in == null) break;
                try {
                    if (in.isProof()) {
                        page.events().emit("notice", Map.of("text", "Proving a fix here works for Flask, Django and Go repos opened above. For a Java app, start the chat with --app-start."));
                    } else {
                        page.events().emit("user", Map.of("text", in.question()));
                        page.events().emit("agent", Map.of("text",
                                "Standalone Expo UI mode is active (no GOOGLE_API_KEY configured). "
                                        + "You can paste any GitHub URL or local repo path in the Any-Repo bar above to scan endpoints, "
                                        + "start/attach your app, watch live 1s CPU & calculation telemetry, run Quick Checks, and export PR Proof Cards. "
                                        + "To enable Gemini AI chat, set GOOGLE_API_KEY and launch with `chat --ui`."));
                    }
                } finally {
                    page.input().idle();
                }
            }
            page.close("Session ended.");
            return 0;
        } finally {
            page.close("DevBuddy UI stopped.");
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
        }
    }

    /** What the top of the page says about the AI: this page has no AI chat, but its questions go to the AI when there is a key. */
    static String ai(java.util.function.UnaryOperator<String> env) {
        return com.proofix.agent.ApiKey.read(env).isEmpty() ? "no AI: " + com.proofix.agent.ApiKey.ENV + " is not set"
                : "AI only for \"What could break my app?\": " + com.proofix.agent.questions.QuestionRun.model(env);
    }
}
