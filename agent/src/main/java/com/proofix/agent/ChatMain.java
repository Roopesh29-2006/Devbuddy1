package com.proofix.agent;

import java.io.PrintStream;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * {@code java -jar devbuddy-agent.jar chat ...}. Exit codes: 0 done, 2 usage error or no API key,
 * 3 graph missing or unreadable, 1 unexpected failure.
 */
public final class ChatMain {
    private ChatMain() {}

    public static final int OK = 0;
    public static final int INTERNAL_ERROR = 1;
    public static final int USAGE_ERROR = 2;
    public static final int GRAPH_UNREADABLE = 3;

    public static void main(String[] args) {
        System.exit(run(args, System::getenv, System.out, System.err));
    }

    static int run(String[] args, UnaryOperator<String> env, PrintStream out, PrintStream err) {
        ChatOptions options;
        try {
            options = ChatOptions.parse(args, env);
        } catch (ChatOptions.UsageException e) {
            err.println("chat: " + e.getMessage());
            err.println(ChatOptions.USAGE);
            return USAGE_ERROR;
        }
        if (options.mode() == ChatOptions.Mode.LIST) {
            err.println("chat: --list is not available yet in this build");
            return INTERNAL_ERROR;
        }
        Optional<ApiKey> key = ApiKey.read(env);
        if (key.isEmpty()) {
            err.println(ApiKey.MISSING);
            return USAGE_ERROR;
        }
        err.println("chat: not available yet in this build");
        return INTERNAL_ERROR;
    }
}
