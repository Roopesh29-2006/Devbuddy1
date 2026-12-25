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

    /** A Flask command's {@code --app x} (Flask 2.2 and later) as {@code FLASK_APP=x}, which every version knows. */
    record FlaskApp(List<String> words, Map<String, String> env) {}

    static FlaskApp flaskApp(List<String> words) {
        int run = words.indexOf("run");
        if (!isFlask(words) || run < 0) return new FlaskApp(words, Map.of());
        for (int i = 0; i < run; i++) {
            String w = words.get(i);
            boolean two = (w.equals("--app") || w.equals("-A")) && i + 1 < run;
            if (!two && !w.startsWith("--app=")) continue;
            List<String> left = new ArrayList<>(words);
            String app = two ? left.remove(i + 1) : w.substring("--app=".length());
            left.remove(i);
            return new FlaskApp(left, Map.of("FLASK_APP", app));
        }
        return new FlaskApp(words, Map.of());
    }

    /** The port a Django or Flask command listens on, or -1 when it doesn't say. */
    static int port(List<String> words) {
        int at = portAt(words);
        if (at < 0) return -1;
        java.util.regex.Matcher m = LAST_NUMBER.matcher(words.get(at));
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    static List<String> withPort(List<String> words, int port) {
        int at = portAt(words);
        if (at < 0) return words;
        List<String> out = new ArrayList<>(words);
        out.set(at, LAST_NUMBER.matcher(words.get(at)).replaceFirst(String.valueOf(port)));
        return out;
    }

    private static final java.util.regex.Pattern LAST_NUMBER = java.util.regex.Pattern.compile("(\\d{1,5})$");

    /** Where the port is: "127.0.0.1:8000" or "8000" after runserver, the word after --port or -p, or --port=5000. */
    private static int portAt(List<String> words) {
        int run = words.indexOf("runserver");
        if (run >= 0) {
            for (int i = run + 1; i < words.size(); i++) if (words.get(i).matches("(\\S+:)?\\d{1,5}")) return i;
            return -1;
        }
        if (!isFlask(words)) return -1;
        for (int i = 0; i < words.size(); i++) {
            if (words.get(i).matches("--port=\\d{1,5}")) return i;
            if ((words.get(i).equals("--port") || words.get(i).equals("-p")) && i + 1 < words.size() && words.get(i + 1).matches("\\d{1,5}")) return i + 1;
        }
        return -1;
    }

    /** What the confirmed command starts; it says more than what the code looked like. */
    static String framework(List<String> words, String analysed) {
        if (words.isEmpty()) return analysed;
        if (isFlask(words)) return "flask";
        return words.contains("runserver") && words.stream().anyMatch(w -> w.endsWith("manage.py")) ? "django" : analysed;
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
