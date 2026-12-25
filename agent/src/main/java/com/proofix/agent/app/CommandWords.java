package com.proofix.agent.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code --app-start} command, split into words the way a shell would for simple commands:
 * spaces separate words, double quotes group them (the quotes are removed), backslashes are kept as
 * they are (Windows paths). No shell runs it: no pipes, redirections or variables. A placeholder
 * {@code {name}} is replaced by DevBuddy for each start ({@link #fill}).
 */
public final class CommandWords {
    private CommandWords() {}

    public static final class CommandException extends Exception {
        public CommandException(String message) {
            super(message);
        }
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");

    public static List<String> split(String command) throws CommandException {
        List<String> words = new ArrayList<>();
        if (command == null) throw new CommandException("--app-start is empty");
        StringBuilder w = new StringBuilder();
        boolean quoted = false;
        boolean inWord = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '"') {
                quoted = !quoted;
                inWord = true;
            } else if (Character.isWhitespace(c) && !quoted) {
                if (inWord) words.add(w.toString());
                w.setLength(0);
                inWord = false;
            } else {
                w.append(c);
                inWord = true;
            }
        }
        if (quoted) throw new CommandException("--app-start has an unclosed double quote");
        if (inWord) words.add(w.toString());
        if (words.isEmpty() || words.get(0).isBlank()) throw new CommandException("--app-start is empty");
        return words;
    }

    /** A command and the settings written before it, as in {@code NAME=value python manage.py runserver}. */
    public record WithSettings(Map<String, String> settings, List<String> words) {
        /** The settings as words again, to put before another command. */
        public List<String> prefix() {
            return settings.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList();
        }
    }

    private static final Pattern SETTING = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)=(.*)", Pattern.DOTALL);

    public static WithSettings settings(List<String> words) {
        Map<String, String> found = new java.util.LinkedHashMap<>();
        int i = 0;
        for (; i < words.size(); i++) {
            Matcher m = SETTING.matcher(words.get(i));
            if (!m.matches()) break;
            found.put(m.group(1), m.group(2));
        }
        return new WithSettings(found, List.copyOf(words.subList(i, words.size())));
    }

    /** The placeholders the words use, e.g. "pool_size". */
    public static List<String> placeholders(List<String> words) {
        List<String> out = new ArrayList<>();
        for (String w : words) {
            Matcher m = PLACEHOLDER.matcher(w);
            while (m.find()) if (!out.contains(m.group(1))) out.add(m.group(1));
        }
        return out;
    }

    /**
     * The words without the placeholders {@code names}, so the app runs with its own config (a proof's copy):
     * a word that is only the placeholder goes together with the option word right before it
     * ({@code -PoolSize {pool_size}}); an option word holding it goes alone ({@code --pool={pool_size}}).
     * Any other place (a bare positional placeholder) cannot be left out cleanly: an error.
     */
    public static List<String> leaveOut(List<String> words, java.util.Set<String> names) throws CommandException {
        if (names.isEmpty()) return words;
        List<String> out = new ArrayList<>();
        for (String w : words) {
            String name = null;
            Matcher m = PLACEHOLDER.matcher(w);
            while (m.find()) if (names.contains(m.group(1))) name = m.group(1);
            if (name == null) {
                out.add(w);
            } else if (w.equals("{" + name + "}") && out.size() > 1 && out.get(out.size() - 1).startsWith("-")) {
                out.remove(out.size() - 1); // "-PoolSize {pool_size}": both go
            } else if (!w.startsWith("-")) {
                throw new CommandException("DevBuddy cannot leave {" + name + "} out of your --app-start command to start a "
                        + "copy with its own settings; write it as an option, like -PoolSize {" + name + "} or --pool={" + name + "}");
            } // "--pool={pool_size}": the word goes
        }
        return out;
    }

    /**
     * The words for a start in {@code dir}: a relative first word that names a file in {@code dir} (for
     * example {@code mvnw.cmd}) becomes that file's absolute path, because Windows looks a program up from
     * DevBuddy's own folder, not the child's. Windows also starts only .exe files by their bare name, so there {@code npm}
     * becomes the npm.cmd of the PATH. Anything else stays (a program on the PATH).
     */
    public static List<String> resolveIn(List<String> words, java.nio.file.Path dir) {
        if (words.isEmpty()) return words;
        boolean windows = java.io.File.separatorChar == '\\';
        List<String> there = inFolder(words, dir, windows);
        return windows && there.equals(words) ? withScript(words, System.getenv("PATH")) : there;
    }

    private static final List<String> SCRIPTS = List.of(".cmd", ".bat");

    /** The first word as the .cmd or .bat file it means on this PATH; the same words when it has an ending or is an .exe there. */
    static List<String> withScript(List<String> words, String path) {
        String first = words.get(0);
        if (path == null || !first.matches("[A-Za-z0-9_-]+")) return words;
        for (String folder : path.split(";")) {
            try {
                java.nio.file.Path at = java.nio.file.Path.of(folder.strip().replace("\"", ""));
                if (!at.isAbsolute()) continue;
                if (java.nio.file.Files.isRegularFile(at.resolve(first + ".exe"))) return words;
                for (String end : SCRIPTS) {
                    if (!java.nio.file.Files.isRegularFile(at.resolve(first + end))) continue;
                    List<String> out = new ArrayList<>(words);
                    out.set(0, at.resolve(first + end).toString());
                    return out;
                }
            } catch (java.nio.file.InvalidPathException e) {
                // not a folder
            }
        }
        return words;
    }

    private static List<String> inFolder(List<String> words, java.nio.file.Path dir, boolean windows) {
        String first = words.get(0);
        try {
            java.nio.file.Path p = java.nio.file.Path.of(first);
            if (p.isAbsolute() || p.getRoot() != null) return words;
            java.nio.file.Path there = dir.resolve(p);
            if (windows && !first.matches(".*\\.(?i:exe|cmd|bat|com)")) { // "./mvnw" is a script for other systems; mvnw.cmd is the one here
                for (String end : SCRIPTS) {
                    if (java.nio.file.Files.isRegularFile(dir.resolve(first + end))) there = dir.resolve(first + end);
                }
            }
            if (!java.nio.file.Files.isRegularFile(there)) return words;
            List<String> out = new ArrayList<>(words);
            out.set(0, there.toAbsolutePath().normalize().toString());
            return out;
        } catch (java.nio.file.InvalidPathException e) {
            return words;
        }
    }

    /** The words with every placeholder replaced; a placeholder without a value is an error. */
    public static List<String> fill(List<String> words, Map<String, String> values) throws CommandException {
        List<String> out = new ArrayList<>();
        for (String w : words) {
            Matcher m = PLACEHOLDER.matcher(w);
            StringBuilder s = new StringBuilder();
            while (m.find()) {
                String v = values.get(m.group(1));
                if (v == null) throw new CommandException("the --app-start command has {" + m.group(1) + "}, which DevBuddy does not fill");
                m.appendReplacement(s, Matcher.quoteReplacement(v));
            }
            m.appendTail(s);
            out.add(s.toString());
        }
        return out;
    }
}
