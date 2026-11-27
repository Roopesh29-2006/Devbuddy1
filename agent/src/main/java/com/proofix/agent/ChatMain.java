package com.proofix.agent;

import com.google.adk.models.BaseLlm;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.ChatStore;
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
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * {@code java -jar devbuddy-agent.jar chat ...}. Exit codes: 0 done; 1 unexpected failure, or
 * the model API refused the request (HTTP 400); 2 usage error, no API key, the key rejected
 * (400 API_KEY_INVALID, 401, 403) or the model not found (404); 3 graph missing or unreadable;
 * 4 the chat could not be saved or opened; 5 model unavailable (429 or 5xx after the retries).
 * After a failed question the chat is saved and can be resumed.
 */
public final class ChatMain {
    private ChatMain() {}

    public static final int OK = 0;
    public static final int INTERNAL_ERROR = 1;
    public static final int USAGE_ERROR = 2;
    public static final int GRAPH_UNREADABLE = 3;
    public static final int CHAT_STORE_ERROR = 4;
    public static final int MODEL_UNAVAILABLE = 5;

    /** What a chat needs from outside; tests replace the model, the console, the executor and the clock. */
    public record Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                              AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                              StepUpExecutor executor, Scheduler modelTimer) {
        /** The real time limit for model calls ({@link RetryingLlm#CALL_TIMEOUT}). */
        public Environment(UnaryOperator<String> env, BufferedReader in, PrintStream out, PrintStream err, Clock clock,
                           AngioPaths paths, Function<String, BaseLlm> model, RetryingLlm.Sleeper sleeper,
                           StepUpExecutor executor) {
            this(env, in, out, err, clock, paths, model, sleeper, executor, Schedulers.computation());
        }
    }

    public static void main(String[] args) {
        // ADK only uses the OpenTelemetry API; make sure nothing is ever exported (no network but the model API).
        System.setProperty("otel.sdk.disabled", "true");
        System.setProperty("otel.java.global-autoconfigure.enabled", "false");
        // Plain ASCII on the console (a PowerShell 5.1 console shows other characters as "?").
        PrintStream out = new AsciiPrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out));
        PrintStream err = new AsciiPrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err));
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

    public static int run(String[] args, Environment e) {
        ChatOptions options;
        try {
            options = ChatOptions.parse(args, e.env());
        } catch (ChatOptions.UsageException x) {
            e.err().println("chat: " + x.getMessage());
            e.err().println(ChatOptions.USAGE);
            return USAGE_ERROR;
        }
        if (options.mode() == ChatOptions.Mode.LIST) return list(e);
        Optional<ApiKey> key = ApiKey.read(e.env());
        if (key.isEmpty()) {
            e.err().println(ApiKey.MISSING);
            return USAGE_ERROR;
        }
        Redact redact = new Redact(key.get().value());
        PrintStream debug = options.debug() ? e.err() : null;
        if (options.mode() == ChatOptions.Mode.CHECK) return check(options, e, key.get(), redact, debug);
        try {
            GraphQueries.pages(options.graph()); // the map must be readable before anything is sent anywhere
        } catch (GraphStore.GraphStoreException x) {
            e.err().println("chat: the code map could not be read (" + x.getMessage() + ")");
            return GRAPH_UNREADABLE;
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
        BaseLlm model = new RetryingLlm(e.model().apply(options.model()), e.sleeper(), e.modelTimer(), e.out());
        ChatSession session = new ChatSession(options.graph(), options.baseUrl(), options.body(), model,
                new ConsoleApprover(e.in(), out), e.executor(), budget, out, chat, context, options.model(), redact, debug, target);

        out.println("DevBuddy chat " + chat.id() + " (model " + options.model() + ", map " + options.graph().getFileName() + ")");
        out.println(DevBuddyAgent.DATA_NOTICE);
        if (options.mode() == ChatOptions.Mode.RESUME) {
            out.println("--- earlier in this chat ---");
            ChatSession.reprint(chat, out);
            out.println("--- (" + budget.testsLeft() + " of " + Budget.MAX_TESTS + " tests and " + budget.timeLeft().toSeconds()
                    + " s of testing left) ---");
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
        out.println("Chat saved: " + chat.id() + " (reopen with chat --resume " + chat.id() + ")");
        return OK;
    }

    /** The line {@code chat --check} prints when the call worked. */
    public static String checkOk(String model) {
        return "Gemini key, model " + model + " and DevBuddy's " + ChatSession.toolNames().size() + " tools: OK";
    }

    /** One minimal real call with all seven tool declarations; one line out, the error table's exit code. */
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

    private static final java.time.format.DateTimeFormatter LIST_TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** A saved start time ("2026-11-26T20:15:00Z") in the person's time zone: "2026-11-27 01:45 (UTC+05:30)". */
    static String localTime(String instant, java.time.ZoneId zone) {
        try {
            java.time.ZonedDateTime t = java.time.Instant.parse(instant).atZone(zone);
            String offset = t.getOffset().getId();
            return LIST_TIME.format(t) + " (UTC" + (offset.equals("Z") ? "" : offset) + ")";
        } catch (RuntimeException x) {
            return String.valueOf(instant);
        }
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
