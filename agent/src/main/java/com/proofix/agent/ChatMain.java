package com.proofix.agent;

import com.google.adk.models.BaseLlm;
import com.proofix.agent.app.AppController;
import com.proofix.agent.app.AppHost;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.ChatStore;
import com.proofix.agent.chats.ErrorLog;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.model.ModelErrors;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.text.AsciiPrintStream;
import com.proofix.agent.verdict.Target;
import com.proofix.agent.tools.StepUpExecutor;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * {@code java -jar devbuddy-agent.jar chat ...}. Exit codes: 0 done; 1 unexpected failure, or
 * the model API refused the request (HTTP 400); 2 usage error, no API key, the key rejected
 * (400 API_KEY_INVALID, 401, 403) or the model not found (404); 3 graph missing or unreadable;
 * 4 the chat could not be saved or opened; 5 model unavailable (429 or 5xx after the retries);
 * 6 with --app-start: the app's port was already in use, or the app did not start; 7 with --prove: the
 * proof's result is not PROVEN (or the proof was refused or stopped). {@code --prove} needs no API key and
 * never calls the model. After a failed question the chat is saved and can be resumed.
 */
public final class ChatMain {
    private ChatMain() {}

    public static final int OK = 0;
    public static final int INTERNAL_ERROR = 1;
    public static final int USAGE_ERROR = 2;
    public static final int GRAPH_UNREADABLE = 3;
    public static final int CHAT_STORE_ERROR = 4;
    public static final int MODEL_UNAVAILABLE = 5;
    public static final int APP_ERROR = 6;
    public static final int NOT_PROVEN = 7;

    /**
     * What a chat needs from outside; tests replace the model, the console, the executor, the clock, the app host
     * and the person's folder ({@code folder}: where DevBuddy runs; a proof copies its git repository).
     */
    public record Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                              AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                              StepUpExecutor executor, Scheduler modelTimer, AppHost app, java.util.function.Consumer<String> toolFault,
                              java.nio.file.Path folder, java.util.function.Consumer<java.net.URI> browser) {
        /** The same, with the person's app in {@code home}. */
        Environment in(java.nio.file.Path home) {
            return new Environment(env, in, out, err, clock, paths, model, sleeper, executor, modelTimer, app, toolFault, home, browser);
        }

        /** The real browser opener. */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor, Scheduler modelTimer, AppHost app, java.util.function.Consumer<String> toolFault,
                           java.nio.file.Path folder) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, modelTimer, app, toolFault, folder,
                    com.proofix.agent.ui.Browser::open);
        }

        /** The current folder. */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor, Scheduler modelTimer, AppHost app, java.util.function.Consumer<String> toolFault) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, modelTimer, app, toolFault,
                    java.nio.file.Path.of("").toAbsolutePath());
        }

        /** No injected tool faults. */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor, Scheduler modelTimer, AppHost app) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, modelTimer, app, null);
        }

        /** The real time limit for model calls ({@link RetryingLlm#CALL_TIMEOUT}) and the real app host. */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, Schedulers.computation(), AppHost.REAL, null);
        }

        /** The real app host. */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor, Scheduler modelTimer) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, modelTimer, AppHost.REAL, null);
        }
    }

    /** The line said before DevBuddy starts the person's app. */
    public static final String APP_NOTICE = "DevBuddy will start your app with your --app-start command and stop it when this chat ends.";
    /** The one line the chat file holds about the start command (never its text). */
    public static final String APP_COMMAND_SAVED = "app start command: set";

    public static void main(String[] args) {
        // ADK only uses the OpenTelemetry API; make sure nothing is ever exported (no network but the model API).
        System.setProperty("otel.sdk.disabled", "true");
        System.setProperty("otel.java.global-autoconfigure.enabled", "false");
        com.proofix.agent.app.FullSpeed.own();
        // Plain ASCII on the console (a PowerShell 5.1 console shows other characters as "?").
        PrintStream out = new AsciiPrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out));
        PrintStream err = new AsciiPrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err));
        if (args.length > 0 && !args[0].equals("chat")) {
            System.exit(com.proofix.agent.setup.Commands.run(args, out, err));
            return;
        }
        AngioPaths paths;
        try {
            paths = AngioPaths.fromSystem();
        } catch (AngioException e) {
            err.println("chat: " + e.getMessage());
            System.exit(INTERNAL_ERROR);
            return;
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, Charset.defaultCharset()));
        Optional<ApiKey> key = ApiKey.read(System::getenv);
        Environment environment = new Environment(System::getenv, in, out, err, Clock.systemDefaultZone(), paths,
                name -> DevBuddyAgent.gemini(name, key.orElseThrow()), RetryingLlm.Sleeper.REAL, StepUpExecutor.real(paths));
        System.exit(run(args, environment));
    }

    public static int run(String[] args, Environment given) {
        ChatOptions options;
        com.proofix.agent.setup.ConfigChat.Expanded fromConfig;
        try {
            fromConfig = com.proofix.agent.setup.ConfigChat.expand(args, given.folder() == null ? java.nio.file.Path.of("").toAbsolutePath()
                    : given.folder(), given.paths(), given.env(), given.out());
            if (fromConfig != null) args = fromConfig.args();
            options = ChatOptions.parse(args, given.env());
        } catch (ChatOptions.UsageException x) {
            given.err().println("chat: " + x.getMessage());
            given.err().println(ChatOptions.USAGE);
            return USAGE_ERROR;
        }
        java.nio.file.Path home = fromConfig == null ? null : fromConfig.appDir();
        Environment e = home == null ? given : given.in(home); // the app's folder, wherever DevBuddy was started
        com.proofix.agent.app.AppController.CopyWords copyWords = com.proofix.agent.setup.ConfigChat.copyWords(fromConfig, e.paths());
        if (options.mode() == ChatOptions.Mode.LIST) return list(e);
        if (options.mode() == ChatOptions.Mode.PROVE) return prove(options, e, home, copyWords, fromConfig); // no key, no model
        if (options.mode() == ChatOptions.Mode.UI) {
            return com.proofix.agent.ui.UiCommand.runStandalone(options.ui().port(), null, options.baseUrl(), false,
                    e.out(), e.err(), e.clock(), e.browser());
        }
        Optional<ApiKey> key = ApiKey.read(e.env());
        if (key.isEmpty()) {
            if (options.ui() != null) {
                e.out().println("GOOGLE_API_KEY is not set; launching DevBuddy Web UI in standalone mode.");
                return com.proofix.agent.ui.UiCommand.runStandalone(options.ui().port(), null, options.baseUrl(), false,
                        e.out(), e.err(), e.clock(), e.browser());
            }
            e.err().println(ApiKey.MISSING);
            return USAGE_ERROR;
        }
        com.proofix.runner.angio.Secrets authSecrets = new com.proofix.runner.angio.Secrets();
        Redact redact = new Redact(key.get().value(), authSecrets);
        PrintStream debug = options.debug() ? e.err() : null;
        if (options.mode() == ChatOptions.Mode.CHECK) return check(options, e, key.get(), redact, debug);
        try {
            GraphQueries.pages(options.graph()); // the map must be readable before anything is sent anywhere
        } catch (GraphStore.GraphStoreException x) {
            e.err().println("chat: the code map could not be read (" + x.getMessage() + ")");
            return GRAPH_UNREADABLE;
        }
        List<String> appWords = null;
        if (options.app() != null) {
            try {
                appWords = CommandWords.split(options.app().command());
            } catch (CommandWords.CommandException x) {
                e.err().println("chat: " + x.getMessage());
                return USAGE_ERROR;
            }
            if (ReadyCheck.portBusy(options.baseUrl())) { // before anything is created or started
                e.err().println("chat: the port of " + portOf(options.baseUrl()) + " is already in use; stop that process "
                        + "first (or leave out --app-start and start your app yourself). Nothing was started.");
                return APP_ERROR;
            }
        }
        ChatStore store;
        ChatStore.Chat chat;
        String context = null;
        try {
            store = new ChatStore(e.paths().root(), e.clock());
            if (options.mode() == ChatOptions.Mode.RESUME) {
                chat = store.load(options.resumeId(), key.get().value());
                context = ChatSession.context(chat);
            } else {
                chat = store.create(options.model(), options.graph().getFileName().toString(), key.get().value());
            }
        } catch (ChatStore.StoreException x) {
            e.err().println("chat: " + x.getMessage());
            return CHAT_STORE_ERROR;
        }

        PrintStream out = e.out();
        Budget budget = new Budget(e.clock(), chat.testsUsed(), chat.timeUsed());
        Target target = new Target();
        if (options.targetP95Ms() != null) {
            target.set(options.targetP95Ms(), Target.Source.OPTION);
            try {
                chat.target(options.targetP95Ms(), "option");
                chat.add("target", java.util.Map.of("p95Ms", options.targetP95Ms(), "source", "option"));
            } catch (ChatStore.StoreException x) {
                e.err().println("chat: " + x.getMessage());
                return CHAT_STORE_ERROR;
            }
        } else if (chat.targetP95Ms() != null && Target.check(chat.targetP95Ms()) == null) {
            target.set(chat.targetP95Ms(), Target.Source.SAVED);
        }

        out.println("DevBuddy chat " + chat.id() + " (model " + options.model() + ", map " + options.graph().getFileName() + ")");
        out.println(DevBuddyAgent.DATA_NOTICE);
        if (options.mode() == ChatOptions.Mode.RESUME) {
            out.println("--- earlier in this chat ---");
            ChatSession.reprint(chat, out);
            out.println("--- (" + budget.testsLeft() + " of " + Budget.MAX_TESTS + " tests and " + budget.timeLeft().toSeconds()
                    + " s of testing left) ---");
        }
        com.proofix.agent.ui.Page page = null;
        Thread pageHook = null;
        if (options.ui() != null) { // before the app starts, so the page shows its start too
            try {
                page = com.proofix.agent.ui.Page.start(options.ui().port(), out, e.clock());
            } catch (IOException x) {
                e.err().println("chat: the DevBuddy page could not start on 127.0.0.1"
                        + (options.ui().port() == 0 ? "" : ":" + options.ui().port()) + " (" + x.getClass().getSimpleName() + ")");
                return USAGE_ERROR;
            }
            if (options.app() != null) { // "Test a fix": the proof's preset git commands, its folder and its safety
                com.proofix.agent.proof.Git git = new com.proofix.agent.proof.Git(e.folder(),
                        e.paths().root().resolve("worktrees").resolve(".no-hooks"), e.app().environment().get());
                page.branches(() -> {
                    try {
                        return git.branches();
                    } catch (com.proofix.agent.proof.Git.GitException x) {
                        return java.util.List.of();
                    }
                });
            }
            // the one line that carries the token: printed here only, never saved or logged
            out.println("DevBuddy page: " + page.server().link() + " (opened in your browser)");
            out.flush();
            try {
                e.browser().accept(page.server().link());
            } catch (RuntimeException x) {
                out.println("Open that link in your browser.");
            }
            java.util.Map<String, Object> config = new java.util.LinkedHashMap<>();
            config.put("chatId", chat.id());
            config.put("baseUrl", options.baseUrl());
            config.put("map", options.graph().getFileName().toString());
            config.put("model", options.model());
            config.put("target", target.describe());
            config.put("targetP95Ms", target.p95Ms());
            config.put("testsLeft", budget.testsLeft());
            config.put("tests", Budget.MAX_TESTS);
            config.put("appStarted", appWords != null);
            config.put("testCommand", options.tests() != null);
            config.put("dataNotice", DevBuddyAgent.DATA_NOTICE);
            java.util.List<String> pages = new java.util.ArrayList<>(); // the map's pages, for the page's example question
            try {
                if (GraphQueries.pages(options.graph()).get("pages") instanceof java.util.List<?> l) {
                    for (Object p : l) {
                        if (p instanceof java.util.Map<?, ?> m && m.get("method") != null && m.get("path") != null) {
                            pages.add(m.get("method") + " " + m.get("path"));
                        }
                    }
                }
            } catch (GraphStore.GraphStoreException x) {
                // checked readable above; none then
            }
            config.put("pages", pages);
            page.events().emit("config", config);
            if (options.mode() == ChatOptions.Mode.RESUME) page.replay(chat.entries());
            pageHook = new Thread(page::close, "devbuddy-close-page"); // Ctrl+C: a waiting question is answered no
            e.app().addHook().accept(pageHook);
        }
        com.proofix.agent.ui.UiEvents events = page == null ? null : page.events();
        AppController app = null;
        Settings.Pool pool = null;
        Thread hook = null;
        if (appWords != null) {
            com.proofix.agent.ui.UiEvents toPage = events;
            java.util.Map<String, String> appEnv = new com.proofix.agent.polyglot.Tracers(e.paths()).traced(com.proofix.agent.setup.ConfigChat.traced(fromConfig, appWords), appWords, e.app().environment().get(),
                    page == null ? new ConsoleApprover(e.in(), out) : page.approver(), line -> notice(chat, out, toPage, line));
            app = new AppController(new AppController.Config(appWords, options.baseUrl().replaceAll("/+$", "")
                    + options.app().readyPath(), options.app().readyLog(), Duration.ofSeconds(options.app().readyTimeoutS()),
                    e.paths().root().resolve("apps").resolve(chat.id() + "-app.log"), options.app().need2xx()), appEnv,
                    e.app().launcher(), e.clock(), e.sleeper(), out).from(home, copyWords);
            AppController owned = app;
            hook = new Thread(owned::shutdown, "devbuddy-stop-app");
            e.app().addHook().accept(hook); // Ctrl+C stops the app too
            notice(chat, out, events, APP_NOTICE);
            try {
                chat.add("app", java.util.Map.of("text", APP_COMMAND_SAVED));
            } catch (ChatStore.StoreException x) {
                out.println("chat: warning: " + x.getMessage());
            }
            out.println("Starting your app...");
            pool = Settings.pool(options.graph(), app.placeholders());
            AppController.Started s = app.start(pool.normal()); // {pool_size}: the current value
            if (!s.ready()) {
                notice(chat, out, events, "Your app did not start: " + s.why() + ". Its output is in the log " + app.log());
                app.shutdown();
                e.app().removeHook().accept(hook);
                if (page != null) {
                    page.close("Your app did not start: " + s.why() + ".");
                    e.app().removeHook().accept(pageHook);
                }
                return APP_ERROR;
            }
            notice(chat, out, events, "Your app is ready (" + s.took().toSeconds() + " s).");
        } else if (chat.entries().stream().anyMatch(x -> "app".equals(x.get("type")))) {
            out.println("This chat started your app last time; without --app-start DevBuddy does not start it now.");
        }
        BaseLlm model = new RetryingLlm(e.model().apply(options.model()), e.sleeper(), e.modelTimer(), e.out());
        com.proofix.agent.proof.ProveTool.Setup proof = app == null ? null : proofSetup(options, e, chat.id(), true, false);
        // in page mode the tools' lines go to the page, approvals come only from its buttons
        PrintStream sessionOut = page == null ? out : new com.proofix.agent.ui.UiLines(events, out);
        com.proofix.agent.approval.Approver approver = page == null ? new ConsoleApprover(e.in(), out) : page.approver();
        ChatSession session = new ChatSession(options.graph(), options.baseUrl(), options.body(), model,
                approver, e.executor(), budget, sessionOut, chat, context, options.model(), redact, debug, target,
                e.clock().getZone(), app, pool, new ErrorLog(e.paths().root(), chat.id(), redact, e.clock()), e.toolFault(), proof,
                events, fromConfig == null ? null : logged -> new com.proofix.agent.rate.RateTool(fromConfig.config(),
                        () -> com.proofix.agent.setup.ConfigChat.inputs(fromConfig, e.env(), authSecrets), budget, logged, null, sessionOut,
                        null, java.time.Duration.ofSeconds(10)));
        String saved = "Chat saved: " + chat.id() + " (reopen with chat --resume " + chat.id() + ")";
        try {
            if (page != null) {
                out.println("Ask your questions in the page. End the chat there, or press Ctrl+C here.");
                while (true) {
                    com.proofix.agent.ui.UiInput.Input in = page.input().take();
                    if (in == null) break;
                    try { // the page may send the next question or proof once this one is done
                        if (in.isProof()) {
                            out.println("Testing a fix from the page...");
                            out.flush();
                            session.proveFromPage(in.proveRef(), in.provePage());
                            out.println("Done in the page.");
                            out.flush();
                            continue;
                        }
                        String q = in.question();
                        out.println("Working on your question...");
                        out.flush();
                        ChatSession.Outcome outcome = session.ask(q);
                        if (outcome == ChatSession.Outcome.FAILED) {
                            out.println(session.lastFailure().line() + ChatSession.savedSuffix(chat.id()));
                            page.close(session.lastFailure().line() + ChatSession.savedSuffix(chat.id()));
                            return session.lastFailure().exitCode();
                        }
                        out.println("Answered in the page.");
                        out.flush();
                    } finally {
                        page.input().idle();
                    }
                }
                out.println(saved);
                page.close(saved);
                return OK;
            }
            out.println("Ask a question about your app (an empty line or \"exit\" ends the chat).");
            while (true) {
                out.print("you> ");
                out.flush();
                String line;
                try {
                    line = e.in().readLine();
                } catch (IOException x) {
                    line = null;
                }
                if (line == null || line.isBlank() || line.strip().toLowerCase(Locale.ROOT).matches("exit|quit")) break;
                ChatSession.Outcome outcome = session.ask(line.strip());
                if (outcome == ChatSession.Outcome.FAILED) {
                    return session.lastFailure().exitCode(); // its line already said the chat is saved; no new prompt
                }
            }
            out.println(saved);
            return OK;
        } finally {
            if (app != null) {
                app.shutdown();
                e.app().removeHook().accept(hook);
            }
            if (page != null) {
                page.close(saved);
                e.app().removeHook().accept(pageHook);
            }
        }
    }

    /**
     * What {@code prove_fix} needs: the person's folder, the data folder, the chat id, the app's environment
     * (filtered again for each command), the test command (--test-cmd, or none), the hooks, and whether the
     * person's own app is restarted afterwards and whether the command itself is the consent ({@code --prove}).
     */
    static com.proofix.agent.proof.ProveTool.Setup proofSetup(ChatOptions o, Environment e, String chatId, boolean restore,
                                                            boolean commandIsConsent) {
        java.util.Map<String, String> env = e.app().environment().get();
        com.proofix.agent.proof.TestCommand tests = null;
        if (o.tests() != null) {
            try {
                tests = new com.proofix.agent.proof.TestCommand(CommandWords.split(o.tests().command()),
                        Duration.ofSeconds(o.tests().timeoutS()), env, e.clock());
            } catch (CommandWords.CommandException x) {
                tests = null; // checked when the options were parsed
            }
        }
        return new com.proofix.agent.proof.ProveTool.Setup(e.folder(), e.paths().root(), chatId, env, tests, e.clock(),
                o.baseUrl().replaceAll("/+$", ""), o.body(), e.app().addHook(), e.app().removeHook(), restore, commandIsConsent);
    }

    /**
     * {@code chat --prove <ref> --page <page> ...}: one proof without chatting and without the model. The
     * command itself is the consent: the change checks and the plan are printed as a statement. Saved as a
     * chat (so its runs belong to one) and printed as the code-written Proof section. DevBuddy starts only the
     * two copies; nothing is left running.
     */
    static int prove(ChatOptions options, Environment e, java.nio.file.Path home, com.proofix.agent.app.AppController.CopyWords copyWords,
                     com.proofix.agent.setup.ConfigChat.Expanded fromConfig) {
        PrintStream out = e.out();
        try {
            GraphQueries.pages(options.graph());
        } catch (GraphStore.GraphStoreException x) {
            e.err().println("chat: the code map could not be read (" + x.getMessage() + ")");
            return GRAPH_UNREADABLE;
        }
        List<String> appWords;
        try {
            appWords = CommandWords.split(options.app().command());
        } catch (CommandWords.CommandException x) {
            e.err().println("chat: " + x.getMessage());
            return USAGE_ERROR;
        }
        if (ReadyCheck.portBusy(options.baseUrl())) {
            e.err().println("chat: the port of " + portOf(options.baseUrl()) + " is already in use; stop that process first. "
                    + "Nothing was started.");
            return APP_ERROR;
        }
        ChatStore.Chat chat;
        try {
            chat = new ChatStore(e.paths().root(), e.clock()).create("none (--prove)", options.graph().getFileName().toString(), null);
            chat.add("user", java.util.Map.of("text", "prove " + options.proveRef() + " on " + options.provePage()));
            chat.add("app", java.util.Map.of("text", APP_COMMAND_SAVED));
        } catch (ChatStore.StoreException x) {
            e.err().println("chat: " + x.getMessage());
            return CHAT_STORE_ERROR;
        }
        Target target = new Target();
        if (options.targetP95Ms() != null) target.set(options.targetP95Ms(), Target.Source.OPTION);
        out.println("DevBuddy proof " + chat.id() + " (map " + options.graph().getFileName() + ", no AI model)");
        // --prove asks nothing, so it installs nothing: tracing only when the packages are already there
        java.util.Map<String, String> appEnv = new com.proofix.agent.polyglot.Tracers(e.paths()).traced(com.proofix.agent.setup.ConfigChat.traced(fromConfig, appWords), appWords, e.app().environment().get(),
                null, out::println);
        AppController app = new AppController(new AppController.Config(appWords, options.baseUrl().replaceAll("/+$", "")
                + options.app().readyPath(), options.app().readyLog(), Duration.ofSeconds(options.app().readyTimeoutS()),
                e.paths().root().resolve("apps").resolve(chat.id() + "-app.log"), options.app().need2xx()), appEnv,
                e.app().launcher(), e.clock(), e.sleeper(), out).from(home, copyWords);
        Thread hook = new Thread(app::shutdown, "devbuddy-stop-app");
        e.app().addHook().accept(hook);
        Budget budget = new Budget(e.clock());
        try {
            Settings.Pool pool = Settings.pool(options.graph(), app.placeholders());
            com.proofix.agent.tools.StepUpTool stepUp = new com.proofix.agent.tools.StepUpTool(options.graph(), options.baseUrl(),
                    options.body(), budget, p -> false, e.executor(), out, target);
            com.proofix.agent.proof.ProveTool tool = new com.proofix.agent.proof.ProveTool(new com.proofix.agent.verdict.StepUps(),
                    budget, p -> false, stepUp, app, pool, target, out, proofSetup(options, e, chat.id(), false, true));
            ErrorLog errorLog = new ErrorLog(e.paths().root(), chat.id(), new Redact(null), e.clock());
            tool.crashes((name, x) -> out.println("DevBuddy hit a bug while proving the fix."
                    + (errorLog.write(name, x) ? " Details saved to " + errorLog.relative() : " The details could not be saved.")));
            java.util.Map<String, Object> args = java.util.Map.of("page", options.provePage(), "ref", options.proveRef());
            save(chat, out, "tool_call", java.util.Map.of("tool", tool.name(), "args", args));
            java.util.Map<String, Object> r = tool.invoke(args);
            save(chat, out, "tool_result", java.util.Map.of("tool", tool.name(), "result", r));
            try {
                chat.budget(budget.testsUsed(), budget.timeUsed());
            } catch (ChatStore.StoreException x) {
                out.println("chat: warning: " + x.getMessage());
            }
            out.println();
            String section = proofSection(r, options.proveRef()) + com.proofix.agent.app.FullSpeed.line() + "\n";
            out.print(section);
            save(chat, out, "fallback", java.util.Map.of("pages", List.of(options.provePage()), "rendered", section));
            out.println("Saved: " + chat.id() + " (see chat --list)");
            if ("internal".equals(r.get("error"))) return INTERNAL_ERROR; // a bug: its line and log are above
            if ("PROVEN".equals(r.get("result"))) return OK;
            String why = String.valueOf(r.get("why"));
            return why.contains("did not start from its copy") ? APP_ERROR : NOT_PROVEN;
        } finally {
            app.shutdown();
            e.app().removeHook().accept(hook);
        }
    }

    /** The Proof section of a {@code prove_fix} result (also for a refusal or a stop): code-written lines only. */
    static String proofSection(java.util.Map<String, Object> r, String ref) {
        StringBuilder s = new StringBuilder();
        String what = r.get("what") instanceof String w ? w : ref;
        if (r.get("summary") instanceof String headline && r.get("lines") instanceof List<?> lines) {
            s.append(headline).append('\n');
            for (Object l : lines) s.append("  ").append(l).append('\n');
            return s.toString();
        }
        String why = r.get("refused") != null ? String.valueOf(r.get("refused")) : r.get("why") != null ? String.valueOf(r.get("why"))
                : r.get("error") != null ? String.valueOf(r.get("error")) : "the proof did not run";
        return s.append(com.proofix.agent.proof.ProofVerdict.HEADING).append(" - ").append(what).append(": NOT RUN\n  ")
                .append(why).append('\n').toString();
    }

    private static void save(ChatStore.Chat chat, PrintStream out, String type, java.util.Map<String, Object> fields) {
        try {
            chat.add(type, fields);
        } catch (ChatStore.StoreException x) {
            out.println("chat: warning: " + x.getMessage());
        }
    }

    /** Prints a line and saves it as a notice (redacted like every entry). */
    private static void notice(ChatStore.Chat chat, PrintStream out, String line) {
        notice(chat, out, null, line);
    }

    /** The same, also to the page when there is one. */
    private static void notice(ChatStore.Chat chat, PrintStream out, com.proofix.agent.ui.UiEvents events, String line) {
        if (events != null) events.emit("notice", java.util.Map.of("text", line));
        out.println(line);
        try {
            chat.add("notice", java.util.Map.of("text", line));
        } catch (ChatStore.StoreException x) {
            out.println("chat: warning: " + x.getMessage());
        }
    }

    /** "127.0.0.1:8080" of a base URL. */
    static String portOf(String baseUrl) {
        java.net.URI u = java.net.URI.create(baseUrl);
        return u.getHost() + ":" + (u.getPort() > 0 ? u.getPort() : 80);
    }

    /** The line {@code chat --check} prints when the call worked. */
    public static String checkOk(String model) {
        return "Gemini key, model " + model + " and DevBuddy's " + ChatSession.toolNames().size() + " tools: OK";
    }

    /** One minimal real call with all eight tool declarations; one line out, the error table's exit code. */
    private static int check(ChatOptions options, Environment e, ApiKey key, Redact redact, PrintStream debug) {
        BaseLlm model = new RetryingLlm(e.model().apply(options.model()), e.sleeper(), e.modelTimer(), e.out());
        ModelErrors.Failure f = ChatSession.check(model, options.model(), redact, debug);
        if (f == null) {
            e.out().println(checkOk(options.model()));
            return OK;
        }
        e.out().println(f.line());
        return f.exitCode();
    }

    /** A saved start time ("2026-11-26T20:15:00Z") in the person's time zone: "2026-11-27 01:45 (UTC+05:30)". */
    static String localTime(String instant, java.time.ZoneId zone) {
        return com.proofix.agent.text.ForPeople.localTime(instant, zone);
    }

    private static int list(Environment e) {
        ChatStore store;
        try {
            store = new ChatStore(e.paths().root(), e.clock());
        } catch (ChatStore.StoreException x) {
            e.err().println("chat: " + x.getMessage());
            return CHAT_STORE_ERROR;
        }
        var chats = store.list();
        if (chats.isEmpty()) {
            e.out().println("No saved chats yet.");
            return OK;
        }
        for (ChatStore.Summary s : chats) {
            String q = s.firstQuestion() == null ? "(no question)" : s.firstQuestion();
            if (q.length() > 70) q = q.substring(0, 67) + "...";
            e.out().println(s.id() + "  " + localTime(s.startedAt(), e.clock().getZone()) + "  " + s.tests() + (s.tests() == 1 ? " test   " : " tests  ") + "\"" + q + "\"");
        }
        return OK;
    }
}
