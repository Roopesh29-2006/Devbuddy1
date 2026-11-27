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

    /** The placeholders the words use, e.g. "pool_size". */
    public static List<String> placeholders(List<String> words) {
        List<String> out = new ArrayList<>();
        for (String w : words) {
            Matcher m = PLACEHOLDER.matcher(w);
            while (m.find()) if (!out.contains(m.group(1))) out.add(m.group(1));
        }
        return out;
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
