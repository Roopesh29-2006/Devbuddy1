package com.proofix.agent.consistency;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How an app is told about the private PostgreSQL server of its safe copy, as the person wrote it; nothing is guessed.
 * {@code env}: the app's own environment variables, with {host}, {port}, {name}, {user}, {password} or {url} in their values.
 * {@code commands}: what makes the tables and the sample data, run in order in the copy, such as "python manage.py migrate".
 */
public record PostgresSetup(Map<String, String> env, List<String> commands) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern OURS = Pattern.compile("(?i)(PYTHON|DEVBUDDY|LD_|DYLD_).*|PATH");

    public PostgresSetup {
        env = Map.copyOf(env);
        commands = List.copyOf(commands);
        if (commands.isEmpty()) throw new IllegalArgumentException("a new PostgreSQL database is empty, so at least one command must make its tables");
        for (String name : env.keySet()) {
            if (!NAME.matcher(name).matches() || OURS.matcher(name).matches()) throw new IllegalArgumentException("the variable " + name + " can't be set for the copy");
        }
        String all = String.join(" ", env.values());
        if (!all.contains("{url}") && !(all.contains("{host}") && all.contains("{port}"))) {
            throw new IllegalArgumentException("the app's variables must name {url}, or {host} and {port}, or the app would not use the private server");
        }
    }
}
