package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Why a Python, Node or Go app did not start, in plain words, from what it printed. Only known messages are
 * named; anything else is "not recognised", never a guess. DevBuddy changes no settings.
 */
public final class StartFailure {
    private StartFailure() {}

    static final int LAST_LINES = 12;
    private static final String HIDDEN = "[hidden]";

    private static final Pattern PY_MODULE = Pattern.compile("No module named '?([\\w.]+)");
    private static final Pattern NODE_MODULE = Pattern.compile("Cannot find (?:module|package) '([^'./][^']*)'");
    private static final Pattern GO_MODULE = Pattern.compile("no required module provides package ([\\w./-]+)|missing go\\.sum entry");
    private static final Pattern DB_DRIVER = Pattern.compile("Error loading (\\w+)[\\w ]* module");
    private static final Pattern PORT = Pattern.compile("(?i)address already in use|EADDRINUSE|only one usage of each socket address|port is already in use|port \\d+ is in use");
    private static final Pattern MIGRATIONS = Pattern.compile("(?i)unapplied migration|no such table|relation \"[^\"]+\" does not exist|UndefinedTable");
    private static final Pattern DB_LOGIN = Pattern.compile("(?i)password authentication failed|no password supplied|access denied for user");
    private static final Pattern DB_NAME = Pattern.compile("(?i)database \"[^\"]+\" does not exist|unknown database");
    private static final Pattern DB_DOWN = Pattern.compile("(?i)OperationalError|could not connect to server|connection to server .* failed|could not translate host name|ECONNREFUSED|failed to connect to|dial tcp .*(?:refused|no such host)");
    private static final Pattern EMPTY_SETTING = Pattern.compile("The (\\w+) setting must not be empty");
    private static final Pattern NOT_FOUND_SETTING = Pattern.compile("UndefinedValueError: (\\w+) not found|Set the (\\w+) environment variable");
    private static final Pattern KEY_ERROR = Pattern.compile("^KeyError: '(\\w+)'");
    private static final Pattern NO_SETTINGS = Pattern.compile("ImproperlyConfigured");
    private static final Pattern NO_FLASK_APP = Pattern.compile("Could not locate a Flask application|Failed to find Flask application|Could not import '");

    private static final Pattern URL_LOGIN = Pattern.compile("(://)[^/\\s@]+@");
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)\\b(?!KeyError)(\\w*(?:password|passwd|secret|token|api_?key|_key)\\w*['\"]?\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|\\S+)");

    /** Python on Windows reads text files as the system's own character set unless told otherwise. */
    static boolean notUtf8(String line) {
        return line.contains("UnicodeDecodeError: 'charmap' codec can't decode");
    }

    /** The app's settings are the likely reason, not its code or packages. */
    static boolean settingsProblem(List<String> lines) {
        String cause = likelyCause(lines);
        return cause != null && (cause.startsWith("Missing setting") || cause.startsWith("Missing or wrong setting") || cause.startsWith("Database not reachable")
                || cause.startsWith("The database"));
    }

    /** The likely cause, or null when no known message was printed. The last message counts most. */
    public static String likelyCause(List<String> lines) {
        boolean readsEnvironment = lines.stream().anyMatch(l -> l.contains("environ"));
        for (int i = lines.size() - 1; i >= 0; i--) {
            String cause = causeIn(lines.get(i).strip(), readsEnvironment);
            if (cause != null) return cause;
        }
        return null;
    }

    private static String causeIn(String l, boolean readsEnvironment) {
        Matcher m = PY_MODULE.matcher(l);
        if (m.find()) {
            if (m.group(1).contains(".")) {
                return "Python can't find \"" + m.group(1) + "\". Either a package is missing, or that name is wrong in the "
                        + "start command or the app's settings.";
            }
            return "Missing package: Python can't find \"" + m.group(1) + "\". Install the app's packages, or start it with "
                    + "the Python of its own virtual environment.";
        }
        m = NODE_MODULE.matcher(l);
        if (m.find()) return "Missing package: Node can't find \"" + m.group(1) + "\". Run npm install in the app's folder.";
        if (GO_MODULE.matcher(l).find()) return "Missing package: Go can't find a module the app needs. Run go mod download in the app's folder.";
        m = DB_DRIVER.matcher(l);
        if (m.find()) return "Missing package: the database driver " + m.group(1) + " isn't installed for this Python.";
        if (PORT.matcher(l).find()) return "Another program already uses this port. Stop it, or choose another port.";
        if (NO_FLASK_APP.matcher(l).find()) return "Flask didn't find the app. Name the right file after --app in the start command.";
        if (DB_LOGIN.matcher(l).find()) return "The database refused the login. Check the user and password in the app's settings." + hiddenNote(null);
        if (DB_NAME.matcher(l).find()) return "The database server answers, but the database the app asks for doesn't exist yet.";
        if (MIGRATIONS.matcher(l).find()) return "Migrations not run: the database is missing tables the app needs. Run the app's migrations.";
        m = EMPTY_SETTING.matcher(l);
        if (m.find()) return missing(m.group(1));
        m = NOT_FOUND_SETTING.matcher(l);
        if (m.find()) return missing(m.group(1) != null ? m.group(1) : m.group(2));
        m = KEY_ERROR.matcher(l);
        if (m.find() && readsEnvironment) return missing(m.group(1));
        if (DB_DOWN.matcher(l).find()) return "Database not reachable. Check that it is running and that the app's settings point to it.";
        if (NO_SETTINGS.matcher(l).find()) return "Missing or wrong setting. The last lines below say which one.";
        return null;
    }

    private static String missing(String name) {
        return "Missing setting: " + name + " has no value." + hiddenNote(name);
    }

    /** DevBuddy itself hides such variables from the app: say so, or the person looks in the wrong place. */
    private static String hiddenNote(String name) {
        if (name != null && !AppEnv.hidden(name)) return "";
        return " DevBuddy doesn't pass environment variables whose name contains KEY, SECRET, TOKEN or PASSWORD to the app; "
                + "start the app yourself and use Attach if it needs one.";
    }

    /** The last lines the app printed, with logins in addresses and named secrets hidden. */
    public static List<String> lastLines(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String l : lines.subList(Math.max(0, lines.size() - LAST_LINES), lines.size())) {
            String s = URL_LOGIN.matcher(l).replaceAll("$1" + Matcher.quoteReplacement(HIDDEN) + "@");
            out.add(NAMED_SECRET.matcher(s).replaceAll("$1" + Matcher.quoteReplacement(HIDDEN)));
        }
        return out;
    }

    /** The whole message: the cause, then the last lines. */
    public static String text(String what, List<String> lines) {
        return text(what, lines, null);
    }

    /** {@code next}: what the person can try, or null. */
    static String text(String what, List<String> lines, String next) {
        String cause = likelyCause(lines);
        StringBuilder sb = new StringBuilder("The app didn't start. ")
                .append(cause != null ? "Likely cause: " + cause : "DevBuddy doesn't recognise the cause.");
        if (next != null) sb.append("\n").append(next);
        if (what != null && !what.isBlank()) sb.append("\n").append(what);
        List<String> last = lastLines(lines);
        if (last.isEmpty()) return sb.append("\nThe app printed nothing.").toString();
        return sb.append("\nLast lines from the app:\n").append(String.join("\n", last)).toString();
    }
}
