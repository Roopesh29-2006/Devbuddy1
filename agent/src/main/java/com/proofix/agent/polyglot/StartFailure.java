package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Why a Python, Node, Go or Java app did not start, in plain words, from what it printed. Only known messages are
 * named; anything else is "not recognised", never a guess. DevBuddy changes no settings.
 */
public final class StartFailure {
    private StartFailure() {}

    static final int LAST_LINES = 12;
    private static final String HIDDEN = "[hidden]";

    private static final Pattern PY_MODULE = Pattern.compile("No module named '?([\\w.]+)");
    private static final Pattern NODE_MODULE = Pattern.compile("Cannot find (?:module|package) '([^'./][^']*)'");
    private static final Pattern NODE_FILE = Pattern.compile("Cannot find module '(?:[A-Za-z]:[\\\\/]|/)(?:[^']*[\\\\/])?([^'\\\\/]+)'");
    private static final Pattern GO_MODULE = Pattern.compile("no required module provides package ([\\w./-]+)|missing go\\.sum entry");
    private static final Pattern C_32_BIT = Pattern.compile("64-bit mode not compiled in");
    private static final Pattern NO_C = Pattern.compile("(?i)C compiler \"[^\"]*\" not found|exec: \"gcc\": executable file not found|requires cgo to work");
    private static final Pattern OLD_BUILD_TOOL = Pattern.compile("Unsupported class file major version (\\d{2,3})");
    private static final Pattern OLD_JAVA = Pattern.compile("(?:release version|invalid (?:source|target) release:?) (\\d+)|compiled by a more recent version of the Java Runtime");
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

    private static final Pattern LISTENS = Pattern.compile("(?i)(?:listening|running|ready|started|serving|server|available|local:).{0,60}?(?:\\b(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)|\\[::1?]|\\bport)[: ]+(\\d{2,5})\\b");
    private static final Pattern OTHER_PORT = Pattern.compile("(?i)debug|wss?://|database|postgres|mysql|mongo|redis|metrics|live ?reload");
    private static final Pattern COLOURS = Pattern.compile("\\x1B\\[[0-9;]*m");

    /** The port an app says it listens on ("Server listening on http://localhost:4000"), or -1. */
    static int saysPort(String line) {
        if (OTHER_PORT.matcher(line).find()) return -1;
        Matcher m = LISTENS.matcher(COLOURS.matcher(line).replaceAll(""));
        int port = m.find() ? Integer.parseInt(m.group(1)) : -1;
        return port > 0 && port <= 65_535 ? port : -1;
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
        m = NODE_FILE.matcher(l);
        if (m.find()) return "Node can't find the file " + m.group(1) + ". Check the start command and the folder it runs in; some projects make this file with a setup or build step.";
        m = NODE_MODULE.matcher(l);
        if (m.find()) return "Missing package: Node can't find \"" + m.group(1) + "\". Run npm install in the app's folder.";
        if (GO_MODULE.matcher(l).find()) return "Missing package: Go can't find a module the app needs. Run go mod download in the app's folder.";
        if (C_32_BIT.matcher(l).find()) {
            return "This app needs a C compiler for 64-bit programs, and the gcc on this computer makes only 32-bit ones. Install a 64-bit gcc "
                    + "and put its folder first on the PATH.";
        }
        if (NO_C.matcher(l).find()) return "This app needs a C compiler (gcc), and none was found. Install one and put its folder on the PATH.";
        m = OLD_BUILD_TOOL.matcher(l);
        if (m.find()) {
            return "This project's build tool is too old for Java " + (Integer.parseInt(m.group(1)) - 44) + ". Start it with the older Java that the project "
                    + "asks for (set JAVA_HOME before you start DevBuddy), or update the build tool.";
        }
        m = OLD_JAVA.matcher(l);
        if (m.find()) {
            return "This project needs a newer Java" + (m.group(1) == null ? "" : " (version " + m.group(1) + ")") + ". Install it and set JAVA_HOME before you start DevBuddy.";
        }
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
