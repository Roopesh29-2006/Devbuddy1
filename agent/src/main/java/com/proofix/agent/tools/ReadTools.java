package com.proofix.agent.tools;

import com.google.genai.types.Type;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import com.proofix.agent.text.ForPeople;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The read-only tools (no approval): {@code list_pages}, {@code describe_page}, {@code list_runs},
 * {@code run_hotspots}. Each wraps the runner's tested queries ({@link GraphQueries},
 * {@link RunQueries}) and reshapes the answer into small JSON in neutral words: a method is a
 * "step", a datastore a "database", a connection pool a "pool". Raw node keys travel as {@code id}
 * (for evidence references); evidence (file names, lines) and source details are left out.
 */
public final class ReadTools {
    private ReadTools() {}

    static final int MAX_STEPS = com.proofix.agent.Thresholds.MAX_STEPS_SHOWN;
    static final int MAX_RUNS = com.proofix.agent.Thresholds.MAX_RUNS_SHOWN;
    static final int MAX_HOTSPOTS = com.proofix.agent.Thresholds.MAX_HOTSPOTS_SHOWN;

    /** Without a chat (chat --check, tests): every saved run is history. */
    public static List<AgentTool> all(Path graph) {
        return all(graph, new ChatRuns());
    }

    /** {@code runs}: the runs this chat made; every other saved run is marked as history. */
    public static List<AgentTool> all(Path graph, ChatRuns runs) {
        return List.of(new ListPages(graph), new DescribePage(graph), new ListRuns(graph, runs), new RunHotspots(graph, runs));
    }

    /** The note on results that hold runs from earlier chats. */
    public static final String HISTORY_NOTE = "Runs with fromThisChat false are history from earlier chats: you may mention them "
            + "with their date, never as evidence. Before any verdict, run a fresh step-up in this chat (run_stepup).";

    static ToolException graphError(GraphStore.GraphStoreException e) {
        return new ToolException("the code map could not be read (" + e.getMessage() + ")");
    }

    /** The resolved pages on the map: "POST /accounts" -> node key. */
    static Map<String, String> pageKeys(Path graph) throws ToolException {
        try {
            Map<String, String> out = new LinkedHashMap<>();
            for (Object o : (List<?>) GraphQueries.pages(graph).get("pages")) {
                Map<?, ?> p = (Map<?, ?>) o;
                if (p.get("path") != null) out.put(p.get("method") + " " + p.get("path"), (String) p.get("key"));
            }
            return out;
        } catch (GraphStore.GraphStoreException e) {
            throw graphError(e);
        }
    }

    static String requirePage(Path graph, Names.Page page) throws ToolException {
        String key = pageKeys(graph).get(page.toString());
        if (key == null) throw new ToolException("page " + page + " is not on the code map (see list_pages)");
        return key;
    }

    // --- list_pages -------------------------------------------------------------------------

    static final class ListPages extends AgentTool {
        private final Path graph;

        ListPages(Path graph) {
            super("list_pages", "Lists the pages (HTTP endpoints) on the code map, each with the step that handles it. "
                    + "Use the page text exactly as shown (for example \"POST /accounts\") in the other tools.");
            this.graph = graph;
        }

        @Override
        public List<Param> params() {
            return List.of();
        }

        @Override
        protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
            try {
                Map<String, Object> answer = GraphQueries.pages(graph);
                List<Map<String, Object>> pages = new ArrayList<>();
                int unresolved = 0;
                for (Object o : (List<?>) answer.get("pages")) {
                    Map<?, ?> p = (Map<?, ?>) o;
                    if (p.get("path") == null) {
                        unresolved++;
                        continue;
                    }
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("page", p.get("method") + " " + p.get("path"));
                    e.put("id", p.get("key"));
                    e.put("handledBy", Names.handler(p.get("handler")));
                    pages.add(e);
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("pages", pages);
                if (unresolved > 0) out.put("pagesWithUnknownPath", unresolved);
                mapCompleteness(out, (Map<?, ?>) answer.get("graph"));
                return out;
            } catch (GraphStore.GraphStoreException e) {
                throw graphError(e);
            }
        }
    }

    static void mapCompleteness(Map<String, Object> out, Map<?, ?> info) {
        boolean complete = Boolean.TRUE.equals(info.get("complete"));
        out.put("mapComplete", complete);
        if (!complete) out.put("mapNote", "the code map is incomplete: some calls could not be followed, so a page may reach more than shown");
    }

    // --- describe_page ----------------------------------------------------------------------

    static final class DescribePage extends AgentTool {
        private final Path graph;

        DescribePage(Path graph) {
            super("describe_page", "Describes one page from the code map: the steps it goes through, the databases, "
                    + "connection pools, outside services and settings it touches, each with how certain the map is. "
                    + "This is the map only, not a measurement.");
            this.graph = graph;
        }

        @Override
        public List<Param> params() {
            return List.of(Param.of("page", Type.Known.STRING, "The page, for example \"POST /accounts\".", true));
        }

        @Override
        protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
            Names.Page page = Names.page(string(args, "page", true));
            String pageKey = requirePage(graph, page);
            Map<String, Object> trace;
            List<Map<String, Object>> pools;
            try {
                trace = GraphQueries.ask(graph, "trace", List.of(page.method(), page.path()));
                pools = GraphQueries.pools(graph);
            } catch (GraphQueries.QuestionException e) {
                throw new ToolException(e.getMessage());
            } catch (GraphStore.GraphStoreException e) {
                throw graphError(e);
            }
            List<Map<String, Object>> steps = new ArrayList<>();
            List<Map<String, Object>> databases = new ArrayList<>();
            List<Map<String, Object>> services = new ArrayList<>();
            List<Map<String, Object>> settings = new ArrayList<>();
            Set<String> dbKinds = new TreeSet<>();
            for (Object o : (List<?>) trace.get("answers")) {
                Map<?, ?> a = (Map<?, ?>) o;
                Map<?, ?> t = (Map<?, ?>) a.get("target");
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", t.get("key"));
                switch (String.valueOf(t.get("label"))) {
                    case "Method" -> {
                        e.put("name", Names.step(t.get("class"), t.get("name")));
                        e.put("certainty", a.get("certainty"));
                        e.put("callsFromPage", a.get("length"));
                        steps.add(e);
                    }
                    case "Datastore" -> {
                        e.put("name", Names.database(t.get("kind")));
                        e.put("certainty", a.get("certainty"));
                        databases.add(e);
                        dbKinds.add(String.valueOf(t.get("kind")));
                    }
                    case "ExternalService" -> {
                        e.put("name", Names.forKey((String) t.get("key")));
                        e.put("certainty", a.get("certainty"));
                        services.add(e);
                    }
                    case "Setting" -> {
                        e.put("name", t.get("name"));
                        e.put("certainty", a.get("certainty"));
                        settings.add(e);
                    }
                    default -> { }
                }
            }
            steps.sort(Comparator.comparing((Map<String, Object> s) -> ((Number) s.get("callsFromPage")).longValue())
                    .thenComparing(s -> (String) s.get("name")));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("page", page.toString());
            out.put("id", pageKey);
            out.put("steps", steps.size() > MAX_STEPS ? steps.subList(0, MAX_STEPS) : steps);
            if (steps.size() > MAX_STEPS) out.put("moreSteps", steps.size() - MAX_STEPS);
            out.put("databases", databases);
            List<Map<String, Object>> pagePools = new ArrayList<>();
            for (Map<String, Object> p : pools) {
                List<String> serves = new ArrayList<>();
                for (Object s : (List<?>) p.get("serves")) {
                    String kind = String.valueOf(((Map<?, ?>) s).get("kind"));
                    if (dbKinds.contains(kind)) serves.add(Names.database(kind));
                }
                if (serves.isEmpty()) continue;
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", p.get("key"));
                e.put("name", "database connection pool");
                e.put("maxSize", p.get("maxSize"));
                e.put("maxSizeSource", p.get("maxSizeSource"));
                e.put("serves", serves);
                pagePools.add(e);
            }
            out.put("pools", pagePools);
            out.put("outsideServices", services);
            out.put("settings", settings);
            mapCompleteness(out, (Map<?, ?>) trace.get("graph"));
            if (Boolean.TRUE.equals(trace.get("depthLimitReached"))) {
                out.put("depthNote", "some steps are more than " + trace.get("depthLimit") + " calls deep and are not shown");
            }
            return out;
        }
    }

    // --- list_runs --------------------------------------------------------------------------

    static final class ListRuns extends AgentTool {
        private final Path graph;
        private final ChatRuns chatRuns;

        ListRuns(Path graph, ChatRuns chatRuns) {
            super("list_runs", "Lists saved load test runs on the map, newest last: page, users, average and slowest-5% "
                    + "times, rate-limited answers and how many requests were traced, each with its test session (one "
                    + "step-up), its date and fromThisChat. Runs from earlier chats are history only. Optionally only for one page.");
            this.graph = graph;
            this.chatRuns = chatRuns;
        }

        @Override
        public List<Param> params() {
            return List.of(Param.of("page", Type.Known.STRING, "Only runs of this page, for example \"POST /accounts\". "
                    + "Leave out for every page.", false));
        }

        @Override
        protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
            String pageText = string(args, "page", false);
            Names.Page page = pageText == null ? null : Names.page(pageText);
            List<?> runs;
            try {
                runs = (List<?>) RunQueries.runs(graph).get("runs");
            } catch (GraphStore.GraphStoreException e) {
                throw graphError(e);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : runs) {
                Map<?, ?> r = (Map<?, ?>) o;
                if (page != null && !page.toString().equals(r.get("endpoint"))) continue;
                Map<String, Object> e = run(r);
                e.put("session", ChatRuns.session((String) r.get("id")));
                if (r.get("startedAt") instanceof String at) e.put("date", ForPeople.localTime(at, chatRuns.zone()));
                e.put("fromThisChat", chatRuns.fromThisChat((String) r.get("id")));
                out.add(e);
            }
            Map<String, Object> answer = new LinkedHashMap<>();
            int older = Math.max(0, out.size() - MAX_RUNS);
            answer.put("runs", older > 0 ? out.subList(older, out.size()) : out);
            if (older > 0) answer.put("olderRunsNotShown", older);
            if (out.isEmpty()) answer.put("note", "no saved runs" + (page == null ? "" : " for " + page) + " yet");
            else if (out.stream().anyMatch(e -> Boolean.FALSE.equals(e.get("fromThisChat")))) answer.put("historyNote", HISTORY_NOTE);
            return answer;
        }

        static Map<String, Object> run(Map<?, ?> r) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("runId", r.get("id"));
            e.put("page", r.get("endpoint"));
            e.put("kind", "stepup-level".equals(r.get("kind")) ? "step-up level" : "single test");
            e.put("startedAt", r.get("startedAt"));
            e.put("users", r.get("users"));
            e.put("avgMs", r.get("avgMs"));
            e.put("p95Ms", r.get("p95Ms"));
            e.put("rateLimited", r.get("rateLimited"));
            e.put("tracedRequests", r.get("tracedRequests"));
            if (r.get("poolSize") != null) e.put("poolSize", r.get("poolSize"));
            return e;
        }
    }

    // --- run_hotspots -----------------------------------------------------------------------

    static final class RunHotspots extends AgentTool {
        private final Path graph;
        private final ChatRuns chatRuns;

        RunHotspots(Path graph, ChatRuns chatRuns) {
            super("run_hotspots", "Shows where the time went in one saved run: per step, database and connection pool its "
                    + "calls per request, own and total ms per request and share of the time (selfShare), the wait for a "
                    + "database connection, the page's own time and the share nothing could explain, and DevBuddy's findings "
                    + "(known problem patterns, each with its role: possible cause, symptom or limit). The field names are "
                    + "the metric names to cite as evidence. A run from an earlier chat (fromThisChat false) is history only.");
            this.graph = graph;
            this.chatRuns = chatRuns;
        }

        @Override
        public List<Param> params() {
            return List.of(Param.of("runId", Type.Known.STRING, "A run id from list_runs or run_stepup.", true));
        }

        @Override
        protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
            String runId = string(args, "runId", true);
            Map<String, Object> answer;
            try {
                String endpoint = null;
                for (Object o : (List<?>) RunQueries.runs(graph).get("runs")) {
                    if (runId.equals(((Map<?, ?>) o).get("id"))) endpoint = (String) ((Map<?, ?>) o).get("endpoint");
                }
                if (endpoint == null) throw new ToolException("no saved run " + runId + " (see list_runs)");
                Names.Page page = Names.page(endpoint);
                answer = RunQueries.hotspots(graph, page.method(), page.path(), runId);
            } catch (GraphQueries.QuestionException e) {
                throw new ToolException(e.getMessage());
            } catch (GraphStore.GraphStoreException e) {
                throw graphError(e);
            }
            Map<?, ?> run = (Map<?, ?>) answer.get("run");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("runId", runId);
            out.put("page", answer.get("endpoint"));
            out.put("session", ChatRuns.session(runId));
            if (run.get("startedAt") instanceof String at) out.put("date", ForPeople.localTime(at, chatRuns.zone()));
            boolean ours = chatRuns.fromThisChat(runId);
            out.put("fromThisChat", ours);
            if (!ours) out.put("historyNote", HISTORY_NOTE);
            for (String k : List.of("users", "requests", "avgMs", "p95Ms", "errors", "rateLimited", "tracedRequests",
                    "sampleRatio", "unmatchedShare", "poolSize")) {
                out.put(k, run.get(k));
            }
            out.put("poolSizeSource", run.get("poolSizeSource"));
            Map<?, ?> self = (Map<?, ?>) answer.get("endpointSelf");
            Map<String, Object> own = new LinkedHashMap<>();
            own.put("id", "Endpoint:" + answer.get("endpoint"));
            own.put("selfMsPerRequest", self.get("selfMsPerRequest"));
            own.put("selfShare", self.get("selfShare"));
            out.put("pageOwnTime", own);
            List<Map<String, Object>> hot = new ArrayList<>();
            Map<String, Object> poolWait = null;
            for (Object o : (List<?>) answer.get("hotspots")) {
                Map<?, ?> h = (Map<?, ?>) o;
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", h.get("key"));
                switch (String.valueOf(h.get("label"))) {
                    case "Method" -> {
                        e.put("type", "step");
                        e.put("name", Names.step(h.get("class"), h.get("name")));
                    }
                    case "Datastore" -> {
                        e.put("type", "database");
                        e.put("name", Names.database(h.get("kind")));
                    }
                    default -> {
                        e.put("type", "pool");
                        e.put("name", "waiting for a database connection");
                    }
                }
                for (String k : List.of("callsPerRequest", "totalMsPerRequest", "selfMsPerRequest", "selfShare")) {
                    if (h.get(k) != null) e.put(k, h.get(k));
                }
                if ("pool".equals(e.get("type"))) {
                    poolWait = new LinkedHashMap<>(e);
                    poolWait.put("poolMaxSizeOnMap", h.get("maxSize"));
                    poolWait.put("poolMaxSizeSource", h.get("maxSizeSource"));
                }
                hot.add(e);
            }
            out.put("hotspots", hot.size() > MAX_HOTSPOTS ? hot.subList(0, MAX_HOTSPOTS) : hot);
            if (hot.size() > MAX_HOTSPOTS) out.put("moreHotspots", hot.size() - MAX_HOTSPOTS);
            out.put("poolWait", poolWait);
            out.put("observedDatabases", ((List<?>) answer.get("observedDatastores")).stream().map(Names::database).toList());
            out.put("unexplainedShare", run.get("unmatchedShare"));
            out.put("findings", Finding.json(Findings.from(answer)));
            return out;
        }
    }
}
