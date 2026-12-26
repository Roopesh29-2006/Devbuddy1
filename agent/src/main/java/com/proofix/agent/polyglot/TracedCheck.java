package com.proofix.agent.polyglot;

import com.proofix.runner.angio.LoopbackGuard;
import java.net.URI;
import java.time.Duration;
import java.net.http.HttpResponse;
import java.net.http.HttpRequest;
import java.net.http.HttpClient;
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
    /** The app's database tool whose calls leave no trace ("Prisma"), or null. */
    private final String unseen;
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

    private TracedCheck(AngioPaths paths, Path graph, DyeAim.Aim aim, Path folder, Path checkBegins, String unseen) {
        this.paths = paths;
        this.graph = graph;
        this.aim = aim;
        this.folder = folder;
        this.checkBegins = checkBegins;
        this.unseen = unseen;
    }

    /** {@link #unseen} for an app in this language with these drivers ("pg, Prisma"). */
    static String unseen(String language, String drivers) {
        if (drivers == null) return null;
        List<String> none = switch (language) {
            case "javascript", "typescript" -> List.of("Prisma", "postgres", "better-sqlite3", "sqlite3");
            case "python" -> List.of("mysqlclient");
            default -> List.of();
        };
        List<String> used = List.of(drivers.split(",\\s*"));
        return none.stream().filter(used::contains).findFirst().orElse(null);
    }

    /** The page made database calls DevBuddy can't see, as far as it knows: then "0 calls" would be wrong. */
    private boolean blind() {
        return unseen != null && traced > 0 && dbCalls == 0;
    }

    /** The app's code map with the pages it has now, in DevBuddy's own folder. */
    static Path map(AngioPaths paths, RepoAnalysis analysis) throws IOException {
        Path out = paths.root().resolve("polyglot").resolve("maps").resolve(UUID.randomUUID() + ".rl");
        InitDetector.writeGraph(analysis.repoPath(), out, analysis.endpoints().stream()
                .filter(p -> !p.path().contains(" ")).map(p -> p.method().toUpperCase(Locale.ROOT) + " " + p.path()).distinct().toList());
        return out;
    }

    static TracedCheck open(AngioPaths paths, Path graph, PolyglotEndpoint page, Path checkBegins, String unseen) throws IOException, AngioException {
        try {
            DyeAim.Aim aim = DyeAim.aim(graph, page.method().toUpperCase(Locale.ROOT), page.path());
            Files.createDirectories(paths.stepups());
            return new TracedCheck(paths, graph, aim, Measurement.newRunDir(paths.stepups(), System.currentTimeMillis()), checkBegins, unseen);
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
        List<PolyglotEndpoint> fit = fitting(pages, method, address);
        return fit.size() == 1 ? fit.get(0) : null;
    }

    /** The pages an address may belong to; more than one when they differ only in the names of their variable parts. */
    static List<PolyglotEndpoint> fitting(List<PolyglotEndpoint> pages, String method, String address) {
        Map<String, PolyglotEndpoint> fit = new java.util.LinkedHashMap<>();
        Map<String, PolyglotEndpoint> wide = new java.util.LinkedHashMap<>();
        for (PolyglotEndpoint p : pages) {
            if (!p.method().equalsIgnoreCase(method)) continue;
            if (p.path().equals(address)) return List.of(p);
            if (p.path().contains("<path:")) {
                if (fitsWide(p.path().split("/", -1), 0, parts(address), 0)) wide.putIfAbsent(p.path(), p);
            } else if (fits(p.path(), address)) {
                fit.putIfAbsent(p.path(), p);
            }
        }
        if (fit.isEmpty()) { // Express: "/topic/:id/:slug?" is also the page of "/topic/7"
            for (PolyglotEndpoint p : pages) {
                if (!p.method().equalsIgnoreCase(method)) continue;
                for (String shorter = p.path(); OPTIONAL_END.matcher(shorter).find(); ) {
                    shorter = OPTIONAL_END.matcher(shorter).replaceFirst("");
                    if (fits(shorter.isEmpty() ? "/" : shorter, address)) fit.putIfAbsent(p.path(), p);
                }
            }
        }
        if (!fit.isEmpty()) return List.copyOf(fit.values());
        int most = wide.keySet().stream().mapToInt(TracedCheck::fixedParts).max().orElse(0);
        return wide.values().stream().filter(p -> fixedParts(p.path()) == most).toList();
    }

    private static final Duration ONE_TRACE = Duration.ofSeconds(4);

    /**
     * Which of these pages answers {@code address}: one request, and the name the app's own trace gives it. Null when the
     * trace doesn't say, or names more than one.
     */
    static PolyglotEndpoint answering(AngioPaths paths, List<PolyglotEndpoint> fit, String baseUrl, String address, Path checkBegins) {
        return answering(paths, fit, baseUrl, address, checkBegins, null);
    }

    static PolyglotEndpoint answering(AngioPaths paths, List<PolyglotEndpoint> fit, String baseUrl, String address, Path checkBegins, TestLogin login) {
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            LoopbackGuard.check(baseUrl);
            Path live = paths.liveTraces();
            long from = Files.isRegularFile(live) ? Files.size(live) : 0;
            Files.writeString(checkBegins, "which page\n");
            Thread.sleep(150);
            URI at = URI.create(baseUrl.replaceAll("/+$", "") + address);
            HttpRequest.Builder q = HttpRequest.newBuilder(at).timeout(Duration.ofSeconds(10)).GET();
            if (login != null) login.apply(q, at);
            http.send(q.build(), HttpResponse.BodyHandlers.discarding());
            long until = System.nanoTime() + ONE_TRACE.toNanos();
            while (System.nanoTime() < until) {
                Thread.sleep(200);
                if (!Files.isRegularFile(live) || Files.size(live) <= from) continue;
                String added;
                try (java.nio.channels.SeekableByteChannel c = Files.newByteChannel(live)) {
                    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate((int) Math.min(8 * 1024 * 1024, c.size() - from));
                    c.position(from);
                    while (b.hasRemaining() && c.read(b) > 0) { }
                    added = new String(b.array(), 0, b.position(), java.nio.charset.StandardCharsets.UTF_8);
                }
                List<PolyglotEndpoint> named = fit.stream().filter(p -> added.contains("\"http.route\",\"value\":{\"stringValue\":\"" + p.path() + "\"}")).toList();
                if (!named.isEmpty()) return named.size() == 1 ? named.get(0) : null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | AngioException | RuntimeException e) {
            // then DevBuddy says that it can't tell
        }
        return null;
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

    private static final Pattern OPTIONAL_END = Pattern.compile("/:\\w+\\?$");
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
        return blind() ? null : trace;
    }

    @Override
    public String notCounted() {
        return blind() ? "DevBuddy can't see the calls " + unseen + " makes" : null;
    }

    /** What the traces of one level say; null when it left none. */
    CallSites sites(int users) {
        return perLevel.get(users);
    }

    Double dbCalls() {
        return traced == 0 || blind() ? null : dbCalls;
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
        if (blind()) {
            s.append("this app talks to its database through ").append(unseen).append(", and DevBuddy can't see those calls yet. So it can't say how many "
                    + "database calls the page makes, or whether they are the problem.");
            for (Finding f : findings) s.append("\n- ").append(f.text());
            return s.toString();
        }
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
