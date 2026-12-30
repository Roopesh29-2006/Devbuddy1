package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Rules.Unusable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How an app is told about the private PostgreSQL server of its safe copy, as the person wrote it; nothing is guessed.
 * {@code env}: the app's own environment variables, with {host}, {port}, {name}, {user}, {password} or {url} in their values.
 * {@code commands}: what makes the tables and the sample data, run in order in the copy, such as "python manage.py migrate".
 */
public record PostgresSetup(Map<String, String> env, List<String> commands) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern OURS = Pattern.compile("(?i)(PYTHON|DEVBUDDY|LD_|DYLD_).*|PATH");

    /**
     * <pre>
     * env: {DATABASE_URL: "{url}"}
     * commands: [python manage.py migrate, python manage.py loaddata sample.json]
     * </pre>
     */
    public static PostgresSetup read(Path file) throws Unusable {
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Unusable("the PostgreSQL file can't be read");
        }
    }

    static PostgresSetup parse(String text) throws Unusable {
        if (!(Rules.yaml(text) instanceof Map<?, ?> m) || !m.keySet().equals(Set.of("env", "commands")) || !(m.get("env") instanceof Map<?, ?> e) || !(m.get("commands") instanceof List<?> l)) {
            throw new Unusable("the PostgreSQL file needs env, with names and values, and commands, a list; nothing else");
        }
        Map<String, String> env = new LinkedHashMap<>();
        e.forEach((k, v) -> env.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        try {
            return new PostgresSetup(env, l.stream().map(String::valueOf).toList());
        } catch (IllegalArgumentException x) {
            throw new Unusable("the PostgreSQL file: " + x.getMessage());
        }
    }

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
