package com.proofix.agent.app;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * One start of the person's app. The real one is a child process ({@link RealAppLauncher}); tests
 * use an in-process stand-in. Its output goes to {@code log}, never to the chat.
 */
public interface AppProcess {

    boolean isAlive();

    /**
     * Stops the app and everything it started: the innermost processes first (the server itself), then
     * up to {@code grace} for the start command to clean up and exit by itself, then whatever is left
     * is ended. True when nothing is left running.
     */
    boolean stop(Duration grace);

    /** The operating system's process id of the started command, or -1 (an in-process stand-in). */
    default long pid() {
        return -1;
    }

    /**
     * Starts the app: {@code words} (no shell), {@code env} (exactly this environment), output to {@code log},
     * in the folder {@code dir} (null: DevBuddy's current folder).
     */
    interface Launcher {
        AppProcess start(List<String> words, Map<String, String> env, Path log, Path dir) throws IOException;
    }
}
