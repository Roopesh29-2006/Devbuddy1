package com.proofix.agent.app;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What starting the person's app needs from the machine: the launcher, DevBuddy's own environment
 * (filtered by {@link AppEnv} before the app sees it) and the JVM's shutdown hooks (Ctrl+C). Tests
 * replace all three.
 */
public record AppHost(AppProcess.Launcher launcher, Supplier<Map<String, String>> environment, Consumer<Thread> addHook,
                      Consumer<Thread> removeHook) {

    public static final AppHost REAL = new AppHost(new RealAppLauncher(), System::getenv,
            t -> Runtime.getRuntime().addShutdownHook(t), t -> {
                try {
                    Runtime.getRuntime().removeShutdownHook(t);
                } catch (IllegalStateException shuttingDown) {
                    // the hook is running or about to: it stops the app
                }
            });
}
