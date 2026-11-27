package com.proofix.agent.chats;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;

/**
 * The chat's local error log, {@code <DevBuddy data folder>/logs/<chat id>-errors.log}: the stack
 * trace of every unexpected tool failure. Only the time, the tool's name, the exception classes,
 * their messages (through {@link Redact}) and the stack frames are written: never tool arguments or
 * environment values. Nothing in it is sent anywhere.
 */
public final class ErrorLog {

    private final Path dataRoot;
    private final String chatId;
    private final Redact redact;
    private final Clock clock;

    public ErrorLog(Path dataRoot, String chatId, Redact redact, Clock clock) {
        this.dataRoot = dataRoot;
        this.chatId = chatId;
        this.redact = redact;
        this.clock = clock;
    }

    /** The log's path relative to the DevBuddy data folder ("logs\<id>-errors.log"), as the person is told. */
    public String relative() {
        return Path.of("logs", chatId + "-errors.log").toString();
    }

    public Path file() {
        return dataRoot.resolve("logs").resolve(chatId + "-errors.log");
    }

    /** Appends one crash; false when the log could not be written. */
    public boolean write(String tool, Throwable e) {
        StringBuilder s = new StringBuilder();
        s.append(clock.instant()).append("  tool ").append(tool).append('\n');
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t != e) s.append("Caused by: ");
            s.append(t.getClass().getName());
            if (t.getMessage() != null) s.append(": ").append(redact.text(t.getMessage()));
            s.append('\n');
            for (StackTraceElement f : t.getStackTrace()) s.append("    at ").append(f).append('\n');
        }
        s.append('\n');
        try {
            Files.createDirectories(file().getParent());
            Files.writeString(file(), s, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (IOException x) {
            return false;
        }
    }
}
