package com.proofix.agent;

import com.google.adk.models.BaseLlm;
import com.proofix.agent.approval.ConsoleApprover;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.ChatStore;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.tools.StepUpExecutor;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;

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
 * {@code java -jar devbuddy-agent.jar chat ...}. Exit codes: 0 done, 1 unexpected failure,
 * 2 usage error or no API key, 3 graph missing or unreadable, 4 the chat could not be saved or
 * opened, 5 model unavailable (the model API kept answering 429 or 5xx after the retries; the
 * chat is saved and can be resumed).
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
                              StepUpExecutor executor) {}

    public static void main(String[] args) {
        // ADK only uses the OpenTelemetry API; make sure nothing is ever exported (no network but the model API).
        System.setProperty("otel.sdk.disabled", "true");
        System.setProperty("otel.java.global-autoconfigure.enabled", "false");
        PrintStream out = System.out;
        PrintStream err = System.err;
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
        Environment environment = new Environment(System::getenv, in, out, err, Clock.systemUTC(), paths,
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
        BaseLlm model = new RetryingLlm(e.model().apply(options.model()), e.sleeper());
        ChatSession session = new ChatSession(options.graph(), options.baseUrl(), options.body(), model,
                new ConsoleApprover(e.in(), out), e.executor(), budget, out, chat, context);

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
            if (outcome == ChatSession.Outcome.MODEL_RATE_LIMITED || outcome == ChatSession.Outcome.MODEL_UNAVAILABLE) {
                return MODEL_UNAVAILABLE;
            }
        }
        out.println("Chat saved: " + chat.id() + " (reopen with chat --resume " + chat.id() + ")");
        return OK;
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
            e.out().println(s.id() + "  " + s.startedAt() + "  " + s.tests() + (s.tests() == 1 ? " test   " : " tests  ") + "\"" + q + "\"");
        }
        return OK;
    }
}
