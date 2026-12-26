package com.proofix.agent.polyglot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.polyglot.PolyglotEndpoint;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Asks a Flask or Django app for its own page list. A small script in DevBuddy's folder loads the app the way
 * "flask routes" does, in a second short process with the same Python, folder and environment as the
 * started app; nothing is written to the app's folder. When that fails the caller keeps the list from code.
 */
final class PageLister {
    private PageLister() {}

    private static final String SCRIPT = "devbuddy_pages.py";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Row counts, asked for only with the person's yes. {@code largest} stops at 1000; -1: could not be read. */
    record Rows(int tables, long largest) {}

    /** {@code pages} is null when the app could not be asked, and {@code why} says so. */
    record Listing(List<PolyglotEndpoint> pages, int leftOut, Rows rows, String why) {
        static Listing failed(String why) {
            return new Listing(null, 0, null, why);
        }
    }

    /**
     * @param start    the start command that was confirmed
     * @param python   the Python to use when the command does not name one
     * @param known    DevBuddy's own start command for this app: it says where manage.py is when the confirmed one doesn't
     * @param fromCode the pages found in the code: file and line are taken over from them
     */
    static Listing list(List<String> start, String python, List<String> known, String framework, Path appDir, Map<String, String> env,
                        boolean countRows, Path toolsDir, List<PolyglotEndpoint> fromCode) {
        String exe = SafeStart.program(start).startsWith("python") || SafeStart.program(start).equals("py") ? start.get(0) : beside(start.get(0), python);
        String module = framework.equals("django") ? serverModule(start) : null;
        String target = framework.equals("django") ? managePy(start, known) : flaskTarget(start);
        Path dir = appDir.resolve(module == null ? "" : serverFolder(start)).normalize();
        Path out = toolsDir.resolve("pages-" + UUID.randomUUID() + ".json");
        Path log = toolsDir.resolve("pages.log");
        try {
            Files.createDirectories(toolsDir);
            Path script = toolsDir.resolve(SCRIPT);
            try (InputStream in = PageLister.class.getResourceAsStream("/python/" + SCRIPT)) {
                if (in == null) return Listing.failed("the page-list script is missing from this build");
                Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
            }
            // -B: no __pycache__ in the app's folder
            ProcessBuilder pb = new ProcessBuilder(exe, "-B", script.toString(), module == null ? framework : "django-server",
                    module == null ? target : module, out.toString(), countRows ? "rows" : "pages");
            pb.directory(dir.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            pb.environment().put("PYTHONDONTWRITEBYTECODE", "1");
            settingsOption(start, pb.environment());
            pb.redirectErrorStream(true).redirectOutput(log.toFile()).redirectInput(ProcessBuilder.Redirect.PIPE);
            Process p = pb.start();
            p.getOutputStream().close();
            if (!p.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                return Listing.failed("the app didn't list its pages within " + TIMEOUT.toSeconds() + " s");
            }
            if (p.exitValue() != 0 || !Files.isRegularFile(out)) {
                String cause = StartFailure.likelyCause(new String(Files.readAllBytes(log), StandardCharsets.UTF_8).lines().toList());
                return Listing.failed(cause != null ? cause : "the app didn't load a second time");
            }
            return read(JSON.readTree(out.toFile()), framework, fromCode);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Listing.failed("interrupted");
        } catch (IOException | RuntimeException e) {
            return Listing.failed("the app's Python could not be run");
        } finally {
            try {
                Files.deleteIfExists(out);
            } catch (IOException ignored) {
                // a leftover in DevBuddy's own folder
            }
        }
    }

    static Listing read(JsonNode json, String framework, List<PolyglotEndpoint> fromCode) {
        List<PolyglotEndpoint> pages = new ArrayList<>();
        for (JsonNode p : json.path("pages")) {
            for (JsonNode m : p.path("methods")) {
                PolyglotEndpoint page = new PolyglotEndpoint(m.asText(), p.path("path").asText(), "", 0, framework, p.path("name").asText());
                if (pages.stream().anyMatch(o -> o.key().equals(page.key()))) continue; // the app answers with the first match
                pages.add(fromCode.stream().filter(c -> c.key().equals(page.key())).findFirst()
                        .map(c -> new PolyglotEndpoint(page.method(), page.path(), c.file(), c.line(), framework, page.handler()))
                        .orElse(page));
            }
        }
        pages.sort(PolyglotEndpoint.ORDER);
        JsonNode r = json.path("rows");
        Rows rows = r.isMissingNode() ? null : r.has("error") ? new Rows(0, -1) : new Rows(r.path("tables").asInt(), r.path("largest").asLong());
        return new Listing(pages, json.path("leftOut").asInt(), rows, null);
    }

    /** The Python of the environment a program such as waitress-serve is installed in. */
    private static String beside(String program, String python) {
        Path folder = Path.of(program).getParent();
        if (folder == null) return python;
        return Stream.of("python.exe", "python").map(folder::resolve).filter(Files::isRegularFile).map(Path::toString).findFirst().orElse(python);
    }

    private static String managePy(List<String> start, List<String> known) {
        return Stream.concat(start.stream(), known.stream()).filter(w -> w.endsWith("manage.py")).findFirst().orElse("manage.py");
    }

    private static final Pattern SERVER_APP = Pattern.compile("([A-Za-z_]\\w*(?:\\.\\w+)*):[A-Za-z_]\\w*(?:\\.\\w+)*(?:\\(.*\\))?");
    private static final Pattern SERVER_MODULE = Pattern.compile("(?:[A-Za-z_]\\w*\\.)*\\w*[aw]sgi\\w*");

    /**
     * The module a server such as waitress or gunicorn loads ("shop.wsgi" of "waitress-serve shop.wsgi:application"); null for
     * a manage.py command. Loading it sets the app up exactly as that server does, and starts no server.
     */
    static String serverModule(List<String> start) {
        if (start.stream().anyMatch(w -> w.endsWith("manage.py"))) return null;
        for (String w : start) {
            Matcher m = SERVER_APP.matcher(w);
            if (m.matches()) return m.group(1);
        }
        for (int i = start.size() - 1; i > 0; i--) if (!start.get(i - 1).equals("-m") && SERVER_MODULE.matcher(start.get(i)).matches()) return start.get(i);
        return null;
    }

    /** The folder the server goes to first (gunicorn's --chdir, uvicorn's --app-dir); "" for none. */
    static String serverFolder(List<String> start) {
        for (int i = 0; i < start.size(); i++) {
            for (String option : List.of("--chdir", "--app-dir")) {
                if (start.get(i).startsWith(option + "=")) return start.get(i).substring(option.length() + 1);
                if (start.get(i).equals(option) && i + 1 < start.size()) return start.get(i + 1);
            }
        }
        return "";
    }

    /** The app named by "--app x", "-A x", or the file of "python x.py"; "" lets Flask look for it. */
    static String flaskTarget(List<String> start) {
        for (int i = 0; i < start.size(); i++) {
            String w = start.get(i);
            if (w.startsWith("--app=")) return w.substring("--app=".length());
            if ((w.equals("--app") || w.equals("-A")) && i + 1 < start.size()) return start.get(i + 1);
        }
        if (SafeStart.isFlask(start)) return "";
        return start.stream().skip(1).filter(w -> w.endsWith(".py")).findFirst().orElse("");
    }

    /** "runserver --settings x" counts for the page list too. */
    private static void settingsOption(List<String> start, Map<String, String> env) {
        for (int i = 0; i < start.size(); i++) {
            String w = start.get(i);
            if (w.startsWith("--settings=")) env.put("DJANGO_SETTINGS_MODULE", w.substring("--settings=".length()));
            else if (w.equals("--settings") && i + 1 < start.size()) env.put("DJANGO_SETTINGS_MODULE", start.get(i + 1));
        }
    }
}
