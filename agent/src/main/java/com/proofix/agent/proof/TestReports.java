package com.proofix.agent.proof;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Per-test results of the test tools that write none by themselves: pytest ({@code --junitxml}), Django's
 * {@code manage.py test} (run through DevBuddy's {@code devbuddy_django_tests.py}) and {@code go test} ({@code -json}).
 * Only the command's words change, never the person's files; the report goes next to the log. Other commands are left as
 * they are.
 */
final class TestReports {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> words;
    private final Path report;
    private final Path goLog;
    private final long from;

    private TestReports(List<String> words, Path report, Path goLog, long from) {
        this.words = words;
        this.report = report;
        this.goLog = goLog;
        this.from = from;
    }

    /** {@code log}: where the command's output will be appended. */
    static TestReports of(List<String> words, Path log) throws IOException {
        Path report = log.resolveSibling(log.getFileName() + ".xml");
        List<String> w = new ArrayList<>(words);
        String first = program(w.get(0));
        if (first.equals("go") && w.size() > 1 && w.get(1).equals("test")) {
            if (w.stream().noneMatch(x -> x.startsWith("-count"))) w.add(2, "-count=1"); // never an old, cached result
            if (!w.contains("-json")) w.add(2, "-json");
            return new TestReports(w, null, log, Files.isRegularFile(log) ? Files.size(log) : 0);
        }
        int m = w.indexOf("-m");
        boolean pytest = first.equals("pytest") || first.equals("py.test") || m > 0 && m + 1 < w.size() && w.get(m + 1).equals("pytest");
        if (pytest && w.stream().noneMatch(x -> x.startsWith("--junit"))) {
            Files.deleteIfExists(report);
            int end = w.indexOf("--");
            w.add(end < 0 ? w.size() : end, "--junitxml=" + report.toAbsolutePath());
            return new TestReports(w, report, null, 0);
        }
        for (int i = 1; i + 1 < w.size(); i++) {
            if (program(w.get(i)).equals("manage.py") && w.get(i + 1).equals("test") && first.startsWith("py")) {
                Files.deleteIfExists(report);
                Path script = log.resolveSibling("devbuddy_django_tests.py");
                try (InputStream in = TestReports.class.getResourceAsStream("/python/devbuddy_django_tests.py")) {
                    if (in == null) throw new IOException("missing resource");
                    Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
                }
                w.addAll(i, List.of(script.toAbsolutePath().toString(), report.toAbsolutePath().toString()));
                return new TestReports(w, report, null, 0);
            }
        }
        return new TestReports(words, null, null, 0);
    }

    List<String> words() {
        return words;
    }

    /** Test id -> status; null when this tool's results are not read here, or it wrote none. */
    Map<String, JUnitReports.Status> read() {
        if (goLog != null) return go();
        return report == null || !Files.isRegularFile(report) ? null : JUnitReports.readFile(report);
    }

    private Map<String, JUnitReports.Status> go() {
        Map<String, JUnitReports.Status> out = new TreeMap<>();
        boolean any = false;
        try (InputStream in = Files.newInputStream(goLog)) {
            in.skipNBytes(from);
            BufferedReader r = new BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("{")) continue;
                JsonNode e;
                try {
                    e = JSON.readTree(line);
                } catch (IOException notJson) {
                    continue; // the app printed this line
                }
                if (!e.path("Action").isTextual()) continue;
                any = true;
                JUnitReports.Status s = switch (e.path("Action").asText()) {
                    case "pass" -> JUnitReports.Status.PASSED;
                    case "fail" -> JUnitReports.Status.FAILED;
                    case "skip" -> JUnitReports.Status.SKIPPED;
                    default -> null;
                };
                if (s != null && e.path("Test").isTextual()) out.put(e.path("Package").asText() + "#" + e.path("Test").asText(), s);
            }
        } catch (IOException e) {
            return null;
        }
        return any ? out : null;
    }

    private static String program(String word) {
        String p = word.replace('\\', '/');
        p = p.substring(p.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return p.endsWith(".exe") ? p.substring(0, p.length() - 4) : p;
    }
}
