package com.proofix.agent.polyglot;

import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import com.proofix.agent.setup.InitDetector;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.Measurement;
import com.proofix.runner.angio.RunMapper;
import com.proofix.runner.angio.TraceFile;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Quick Check that also looks inside the requests: the same load, measured, mapped and judged by the code the
 * Java step-up test uses ({@link Measurement}, {@link RunMapper}, {@link Findings}).
 */
public final class TracedCheck implements PolyglotRepoService.LevelRun {

    private final AngioPaths paths;
    private final Path graph;
    private final DyeAim.Aim aim;
    private final Path folder;
    private final Path checkBegins;
    private TraceFile.Measure trace;
    private long requests;
    private long traced;
    private double dbCalls;
    private String runId;
    private int runUsers;
    private String lightRunId;
    private int lightUsers;
    private CallSites sites;
    private final Map<Integer, CallSites> perLevel = new java.util.HashMap<>();
    private String why;

    private TracedCheck(AngioPaths paths, Path graph, DyeAim.Aim aim, Path folder, Path checkBegins) {
        this.paths = paths;
        this.graph = graph;
        this.aim = aim;
        this.folder = folder;
        this.checkBegins = checkBegins;
    }

    /** The app's code map with the pages it has now, in DevBuddy's own folder. */
    static Path map(AngioPaths paths, RepoAnalysis analysis) throws IOException {
        Path out = paths.root().resolve("polyglot").resolve("maps").resolve(UUID.randomUUID() + ".rl");
        InitDetector.writeGraph(analysis.repoPath(), out, analysis.endpoints().stream()
                .filter(p -> !p.path().contains(" ")).map(p -> p.method().toUpperCase(Locale.ROOT) + " " + p.path()).distinct().toList());
        return out;
    }

    static TracedCheck open(AngioPaths paths, Path graph, PolyglotEndpoint page, Path checkBegins) throws IOException, AngioException {
        try {
            DyeAim.Aim aim = DyeAim.aim(graph, page.method().toUpperCase(Locale.ROOT), page.path());
            Files.createDirectories(paths.stepups());
            return new TracedCheck(paths, graph, aim, Measurement.newRunDir(paths.stepups(), System.currentTimeMillis()), checkBegins);
        } catch (DyeAim.AimException | GraphStore.GraphStoreException e) {
            throw new AngioException("the page is not on the code map");
        }
    }

    /**
     * The page an address belongs to: the same text, or the only page whose variable parts
     * ({@code <int:id>}, {@code :id}, {@code {id}}) fit it. A page for any address below it ({@code <path:page>}) comes
     * last, the one with the most fixed parts first. Null when there is none or more than one.
     */
    static PolyglotEndpoint page(List<PolyglotEndpoint> pages, String method, String address) {
        Map<String, PolyglotEndpoint> fit = new java.util.LinkedHashMap<>();
        Map<String, PolyglotEndpoint> wide = new java.util.LinkedHashMap<>();
        for (PolyglotEndpoint p : pages) {
            if (!p.method().equalsIgnoreCase(method)) continue;
            if (p.path().equals(address)) return p;
            if (p.path().contains("<path:")) {
                if (fitsWide(p.path().split("/", -1), 0, parts(address), 0)) wide.putIfAbsent(p.path(), p);
            } else if (fits(p.path(), address)) {
                fit.putIfAbsent(p.path(), p);
            }
        }
        if (!fit.isEmpty()) return fit.size() == 1 ? fit.values().iterator().next() : null;
        int most = wide.keySet().stream().mapToInt(TracedCheck::fixedParts).max().orElse(0);
        List<PolyglotEndpoint> best = wide.values().stream().filter(p -> fixedParts(p.path()) == most).toList();
        return best.size() == 1 ? best.get(0) : null;
    }

    private static String[] parts(String address) {
        return address.split("[?#]", 2)[0].split("/", -1);
    }

    private static int fixedParts(String page) {
        return (int) java.util.Arrays.stream(page.split("/", -1)).filter(s -> !s.isEmpty() && !variable(s)).count();
    }

    private static boolean variable(String part) {
        return part.startsWith(":") || part.contains("<") || part.contains("{");
    }

    private static final Pattern VARIABLE = Pattern.compile("<(?:(\\w+)(?:\\([^)]*\\))?:)?[^<>]*>|\\{[^{}]*}");

    /** One part of an address: "7" fits {@code <int:id>} but not {@code <int:id>-<slug>}, which needs "7-name". */
    private static boolean partFits(String part, String given) {
        if (!variable(part)) return part.equals(given);
        if (given.isEmpty()) return false;
        if (part.startsWith(":")) return true;
        StringBuilder rule = new StringBuilder();
        Matcher m = VARIABLE.matcher(part);
        int at = 0;
        while (m.find()) {
            rule.append(Pattern.quote(part.substring(at, m.start()))).append("int".equals(m.group(1)) ? "\\d+" : ".+");
            at = m.end();
        }
        return at == 0 || Pattern.matches(rule + Pattern.quote(part.substring(at)), given);
    }

    /** As {@link #fits}, but a {@code <path:page>} part takes any number of the address's parts. */
    private static boolean fitsWide(String[] page, int i, String[] address, int j) {
        if (i == page.length) return j == address.length;
        if (page[i].contains("<path:")) {
            for (int next = j; next <= address.length; next++) if (fitsWide(page, i + 1, address, next)) return true;
            return false;
        }
        if (j == address.length) return false;
        return partFits(page[i], address[j]) && fitsWide(page, i + 1, address, j + 1);
    }

    private static boolean fits(String page, String address) {
        String[] a = page.split("/", -1);
        String[] b = parts(address);
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (!partFits(a[i], b[i])) return false;
        }
        return true;
    }

    @Override
    public LoadGenerator.Result run(LoadGenerator.Spec spec, LoadGenerator.Progress progress) throws AngioException {
        Measurement.Measured m;
        try {
            if (requests == 0 && checkBegins != null) {
                Files.writeString(checkBegins, "check\n");
                Thread.sleep(150); // the app looks at the file at most every 100 ms
            }
            m = Measurement.measureLevel(spec, aim, paths.liveTraces(), LiveSettings.read(paths.live()),
                    started -> Files.createDirectory(folder.resolve(String.format(Locale.ROOT, "users-%03d", spec.users()))), progress);
        } catch (IOException e) {
            throw new AngioException("the measurement could not be saved in DevBuddy's folder");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AngioException("interrupted");
        }
        trace = m.level().trace();
        requests += m.level().load().requests();
        long here = m.level().trace().tracedRequests();
        if (here > 0) {
            dbCalls = (dbCalls * traced + m.level().trace().dbCallsAvg() * here) / (traced + here);
            traced += here;
            try {
                sites = CallSites.read(m.dir().resolve("traces.jsonl"), aim.method(), aim.path());
                perLevel.put(spec.users(), sites);
            } catch (IOException | RuntimeException e) {
                sites = null; // the counts stay
            }
            try {
                runId = RunMapper.map(graph, m.dir(), paths).run().id();
                runUsers = spec.users();
                if (lightRunId == null || runUsers < lightUsers) {
                    lightRunId = runId;
                    lightUsers = runUsers;
                }
            } catch (AngioException | GraphStore.GraphStoreException | DyeAim.AimException | RuntimeException e) {
                why = "the traces couldn't be put on the code map";
            }
        }
        return m.level().load();
    }

    @Override
    public TraceFile.Measure trace() {
        return trace;
    }

    /** What the traces of one level say; null when it left none. */
    CallSites sites(int users) {
        return perLevel.get(users);
    }

    Double dbCalls() {
        return traced == 0 ? null : dbCalls;
    }

    /** The findings of the last level that was traced (the most users). */
    public List<Finding> findings() {
        if (runId == null) return List.of();
        try {
            Map<String, Object> answer = RunQueries.hotspots(graph, aim.method(), aim.path(), runId);
            List<Finding> found = Findings.from(answer);
            if (lightUsers < runUsers && found.stream().anyMatch(f -> f.kind().equals(Findings.SLOW_DB_STEP))) {
                found = Findings.checkedWithFewerUsers(found, runUsers, RunQueries.hotspots(graph, aim.method(), aim.path(), lightRunId), lightUsers);
            }
            return sites == null ? found : sites.refine(found, runId);
        } catch (GraphStore.GraphStoreException | GraphQueries.QuestionException e) {
            why = "the traces couldn't be read back";
            return List.of();
        }
    }

    /** What was seen inside the requests, in plain words. */
    public String text(List<Finding> findings) {
        if (traced == 0) {
            return timingOnly("none of the " + requests + " requests left a trace with this page's name");
        }
        if (runId == null || why != null && findings.isEmpty()) return timingOnly(why);
        StringBuilder s = new StringBuilder("Inside the requests (").append(traced).append(" of ").append(requests).append(" traced): ");
        s.append(dbCalls == 0 ? "no database calls." : "about " + Math.round(dbCalls) + " database call" + (Math.round(dbCalls) == 1 ? "" : "s") + " each.");
        if (dbCalls == 0) s.append(" The answer may come from a cache; or the page uses a database driver DevBuddy can't trace.");
        if (sites != null) {
            if (sites.manyDifferent()) s.append(" They are mostly different queries, not one repeated per record.");
            s.append(sites.waitText());
        }
        if (findings.isEmpty()) return s.append(" No known cause of slowness was found.").toString();
        for (Finding f : findings) s.append("\n- ").append(f.text());
        return s.toString();
    }

    public static String timingOnly(String why) {
        return "Timing only: " + why + ". DevBuddy doesn't guess a cause.";
    }
}
