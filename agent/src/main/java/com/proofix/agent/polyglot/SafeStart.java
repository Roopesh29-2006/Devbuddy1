package com.proofix.agent.polyglot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Starts Python apps in one process: Django's and Flask's reloader runs the app in a child process, where its
 * traces would be lost. Only DevBuddy's start command and the app's environment change, never the app's files.
 */
public final class SafeStart {
    private SafeStart() {}

    /** The command to run, and what was changed in plain words (null when nothing was). */
    public record Command(List<String> words, String note) {}

    public static Command withoutReloader(List<String> words) {
        boolean django = words.stream().anyMatch(w -> w.endsWith("manage.py")) && words.contains("runserver");
        if (django) {
            if (words.contains("--noreload")) return new Command(words, null);
            List<String> out = new ArrayList<>(words);
            out.add("--noreload");
            return new Command(out, "Added --noreload to the start command, so the app runs in one process and can be measured.");
        }
        if (isFlask(words) && words.contains("run")) {
            List<String> out = new ArrayList<>(words);
            boolean removed = out.removeAll(List.of("--debug", "--reload", "--debugger"));
            if (!out.contains("--no-reload")) out.add(out.indexOf("run") + 1, "--no-reload");
            return new Command(out, removed ? "Started Flask without debug and reloader, so the app runs in one process and can be measured." : null);
        }
        return new Command(words, null);
    }

    /** What a Python app gets on top of its environment: log lines at once, and no Flask debug mode. */
    public static Map<String, String> env(String framework) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("PYTHONUNBUFFERED", "1");
        if ("flask".equals(framework)) out.put("FLASK_DEBUG", "0");
        return out;
    }

    /** "flask run" or "python -m flask run". */
    static boolean isFlask(List<String> words) {
        int m = words.indexOf("-m");
        return m > 0 && m + 1 < words.size() && words.get(m + 1).equals("flask") || !words.isEmpty() && program(words).equals("flask");
    }

    /** The program's name without folder and ".exe", lower case. */
    static String program(List<String> words) {
        String p = words.get(0).replace('\\', '/');
        p = p.substring(p.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        return p.endsWith(".exe") ? p.substring(0, p.length() - 4) : p;
    }
}
