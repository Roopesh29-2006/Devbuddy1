package com.proofix.runner.graph;

import com.proofix.runner.config.spring.ConfigDocs;
import com.proofix.runner.config.spring.SpringConfigFacts;
import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.facts.model.EnvVarFact;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEntry;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.CallResolver.Outcome;
import com.proofix.runner.graph.CallResolver.Target;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import com.proofix.runner.graph.GraphSummary.Call;
import com.proofix.runner.graph.GraphSummary.EnvRead;
import com.proofix.runner.graph.GraphSummary.FieldInfo;
import com.proofix.runner.graph.GraphSummary.MethodInfo;
import com.proofix.runner.graph.GraphSummary.Read;
import com.proofix.runner.graph.GraphSummary.ValueRef;
import com.proofix.runner.graph.TypeIndex.Entry;
import com.proofix.runner.scan.WarningCodes;
import com.proofix.runner.scan.model.Warning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Builds the code graph from the source summaries and the facts: Endpoint, Method, Datastore,
 * ExternalService and Setting nodes; HANDLED_BY, CALLS, USES and NEEDS edges. Rebuilt from
 * scratch on every scan. Rules detect; nothing is guessed: an uncertain edge is POSSIBLE.
 */
public final class GraphBuilder {

    /** Calls followed from a handler by `ask` (HANDLED_BY + CALLS*0..25). */
    public static final int MAX_DEPTH = 25;

    public static final String DATASTORE_UNKNOWN_MESSAGE =
            "repository found but no relational datastore dependency; its methods use no Datastore in the graph";

    /**
     * @param moduleStack     module dir -> its stack path (service facts of the whole stack count)
     * @param sourcesComplete false when the sources pass skipped or could not read files, or hit a
     *                        not-covered construct
     */
    public record Input(List<SourceUnit> units, List<Endpoint> endpoints, List<FactEntry> facts,
                        Map<String, String> moduleStack, String commitSha, boolean sourcesComplete,
                        List<Warning> warnings) {}

    private final Input in;
    private final TypeIndex index;
    private final CallResolver resolver;
    private final Map<String, Node> nodes = new TreeMap<>();
    private final Map<String, Edge> edges = new LinkedHashMap<>();
    private final Map<String, List<FactEvidence>> libraryNodeEvidence = new TreeMap<>();
    private final List<Warning> warnings = new ArrayList<>();
    private int unresolved;

    private GraphBuilder(Input in) {
        this.in = in;
        this.index = new TypeIndex(in.units());
        this.resolver = new CallResolver(index);
    }

    public static GraphModel build(Input in) {
        return new GraphBuilder(in).run();
    }

    private GraphModel run() {
        serviceNodes();
        Set<String> envNames = settingNodes();
        for (Entry e : index.all()) {
            for (MethodInfo m : e.type().methods()) methodNode(e, m);
        }
        for (Entry e : index.all()) {
            for (MethodInfo m : e.type().methods()) {
                String from = GraphModel.methodKey(fqn(e, m));
                for (Call c : m.calls()) call(e, from, c);
                needs(e, m, from, envNames);
            }
        }
        repositoryUses();
        connectionPool();
        libraryNodes();
        endpoints();
        markDepth();
        warnings.addAll(in.warnings());
        warnings.sort(Warning.ORDER);
        return new GraphModel(new ArrayList<>(nodes.values()), new ArrayList<>(edges.values()), unresolved,
                in.sourcesComplete(), warnings);
    }

    static String fqn(Entry e, MethodInfo m) {
        return e.fqn() + "." + m.signature();
    }

    static String syntheticFqn(Entry repo, String name) {
        return repo.fqn() + "." + name + "(..)";
    }

    private FactEvidence cite(SourceUnit u, String rule, int line) {
        return new FactEvidence(rule, u.path(), line, in.commitSha(), u.sha256());
    }

    // ---- nodes from facts ----

    private void serviceNodes() {
        Map<String, List<FactEvidence>> byKind = new TreeMap<>();
        for (FactEntry f : in.facts()) {
            if (f instanceof Fact fact && fact.name().equals("service") && fact.value() != null) {
                byKind.computeIfAbsent(fact.value(), k -> new ArrayList<>()).addAll(fact.evidence());
            }
        }
        byKind.forEach((kind, ev) -> {
            String label = storeLabel(kind);
            nodes.put(GraphModel.storeKey(label, kind), new Node(GraphModel.storeKey(label, kind), label,
                    Map.of("kind", kind), "service-table", ev));
        });
    }

    private Set<String> settingNodes() {
        Set<String> names = new TreeSet<>();
        for (FactEntry f : in.facts()) {
            if (!(f instanceof EnvVarFact env)) continue;
            String name = env.name().substring(EnvVarFact.PREFIX.length());
            names.add(name);
            nodes.put(GraphModel.settingKey(name), new Node(GraphModel.settingKey(name), GraphModel.SETTING,
                    Map.of("name", name), "env-fact", env.evidence()));
        }
        return names;
    }

    private static String storeLabel(String kind) {
        return GraphRules.DATASTORE_KINDS.contains(kind) ? GraphModel.DATASTORE : GraphModel.EXTERNAL;
    }

    private void methodNode(Entry e, MethodInfo m) {
        String fqn = fqn(e, m);
        Map<String, Object> props = new HashMap<>();
        props.put("fqn", fqn);
        props.put("name", m.name());
        props.put("class", e.fqn());
        props.put("file", e.unit().path());
        props.put("line", m.line());
        nodes.putIfAbsent(GraphModel.methodKey(fqn), new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, props,
                "method-declaration", List.of(cite(e.unit(), "method-declaration", m.line()))));
    }

    private String syntheticNode(Entry repo, String name) {
        CallResolver.Repository r = resolver.repository(repo);
        String fqn = syntheticFqn(repo, name);
        Map<String, Object> props = new HashMap<>();
        props.put("fqn", fqn);
        props.put("name", name);
        props.put("class", repo.fqn());
        props.put("file", r.declaring().unit().path());
        props.put("line", r.ref().line());
        nodes.putIfAbsent(GraphModel.methodKey(fqn), new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, props,
                "repository-inherited", List.of(cite(r.declaring().unit(), "repository-extends", r.ref().line()))));
        return GraphModel.methodKey(fqn);
    }

    // ---- edges ----

    private void call(Entry self, String from, Call c) {
        Outcome o = resolver.resolve(self, c);
        if (o instanceof CallResolver.Unresolved) {
            unresolved++;
        } else if (o instanceof CallResolver.ToUser u) {
            for (Target t : u.targets()) {
                String to = t.method() == null ? syntheticNode(t.owner(), t.name())
                        : GraphModel.methodKey(fqn(t.owner(), t.method()));
                List<FactEvidence> ev = new ArrayList<>();
                ev.add(cite(self.unit(), t.rule(), c.line()));
                if (t.implementationRef() != null) {
                    ev.add(cite(t.implementation().unit(), "implementation", t.implementationRef().line()));
                }
                edge(GraphModel.CALLS, from, to, t.certainty(), t.rule(), ev);
            }
        } else if (o instanceof CallResolver.ToLibrary lib) {
            GraphRules.LibraryRule r = GraphRules.library(lib.type().simple(), lib.type().fqn());
            if (r == null) return; // a library call no rule covers: not part of the graph
            String to = GraphModel.storeKey(storeLabel(r.kind()), r.kind());
            FactEvidence ev = cite(self.unit(), r.rule(), c.line());
            libraryNodeEvidence.computeIfAbsent(to, k -> new ArrayList<>()).add(ev);
            edge(GraphModel.USES, from, to, Certainty.CERTAIN, r.rule(), List.of(ev));
        }
    }

    /** Field reads of @Value fields and getenv names, for env vars that are facts. */
    private void needs(Entry e, MethodInfo m, String from, Set<String> envNames) {
        Map<String, FieldInfo> fields = new HashMap<>();
        for (FieldInfo f : e.type().fields()) fields.put(f.name(), f);
        for (Read r : m.fieldReads()) {
            FieldInfo f = fields.get(r.field());
            if (f == null) continue;
            for (ValueRef v : f.values()) {
                for (String name : v.names()) {
                    if (!envNames.contains(name)) continue;
                    edge(GraphModel.NEEDS, from, GraphModel.settingKey(name), null, "value-field-read",
                            List.of(cite(e.unit(), "value-annotation", v.line()), cite(e.unit(), "field-read", r.line())));
                }
            }
        }
        for (EnvRead g : m.getenvs()) {
            if (!envNames.contains(g.name())) continue;
            edge(GraphModel.NEEDS, from, GraphModel.settingKey(g.name()), null, "system-getenv",
                    List.of(cite(e.unit(), "system-getenv", g.line())));
        }
    }

    /** Every method node of a repository type USES the store its family and the service facts give. */
    private void repositoryUses() {
        Map<String, List<Fact>> servicesByStack = new TreeMap<>();
        for (FactEntry f : in.facts()) {
            if (f instanceof Fact fact && fact.name().equals("service") && fact.value() != null) {
                String stack = in.moduleStack().getOrDefault(fact.module(), fact.module());
                servicesByStack.computeIfAbsent(stack, k -> new ArrayList<>()).add(fact);
            }
        }
        Set<String> warned = new TreeSet<>();
        for (Node n : List.copyOf(nodes.values())) {
            if (!n.label().equals(GraphModel.METHOD)) continue;
            Entry owner = index.get((String) n.props().get("class"));
            CallResolver.Repository repo = owner == null ? null : resolver.repository(owner);
            if (repo == null) continue;
            FactEvidence ext = cite(repo.declaring().unit(), "repository-extends", repo.ref().line());
            List<Fact> services = servicesByStack.getOrDefault(owner.unit().stackPath(), List.of());
            Map<String, List<FactEvidence>> stores = new TreeMap<>();
            for (Fact s : services) {
                boolean match = repo.family() == GraphRules.RepoFamily.MONGODB
                        ? s.value().equals("MONGODB") : GraphRules.RELATIONAL_KINDS.contains(s.value());
                if (match) stores.computeIfAbsent(s.value(), k -> new ArrayList<>()).addAll(s.evidence());
            }
            if (repo.family() == GraphRules.RepoFamily.MONGODB && stores.isEmpty()) {
                stores.put("MONGODB", new ArrayList<>());
                nodes.putIfAbsent(GraphModel.storeKey(GraphModel.DATASTORE, "MONGODB"), new Node(
                        GraphModel.storeKey(GraphModel.DATASTORE, "MONGODB"), GraphModel.DATASTORE,
                        Map.of("kind", "MONGODB"), "repository-extends", List.of(ext)));
            }
            if (stores.isEmpty()) {
                if (warned.add(owner.fqn())) {
                    warnings.add(new Warning(WarningCodes.GRAPH_DATASTORE_UNKNOWN, null, repo.declaring().unit().path(),
                            repo.ref().line(), DATASTORE_UNKNOWN_MESSAGE));
                }
                continue;
            }
            Certainty c = stores.size() == 1 ? Certainty.CERTAIN : Certainty.POSSIBLE;
            stores.forEach((kind, ev) -> {
                List<FactEvidence> all = new ArrayList<>(ev);
                all.add(ext);
                edge(GraphModel.USES, n.key(), GraphModel.storeKey(GraphModel.DATASTORE, kind), c, "repository", all);
            });
        }
    }

    /**
     * A HikariCP ConnectionPool node when a dependency brings HikariCP (GraphRules.POOL_DEPENDENCIES)
     * and the app has a relational datastore, unless spring.datasource.type names another class.
     * maxSize: the default profile's spring.datasource.hikari.maximum-pool-size ("configured"; not a
     * literal whole number: "unresolved", no maxSize), else HikariCP's default 10 ("default", cited
     * on the dependency with rule hikaricp-library-default). Other profiles' values go into
     * maxSizeByProfile. POOLS edges to every relational Datastore: CERTAIN for one, else POSSIBLE.
     */
    private void connectionPool() {
        List<FactEvidence> deps = new ArrayList<>();
        Map<String, Fact> maxByProfile = new TreeMap<>();
        boolean otherType = false;
        for (FactEntry f : in.facts()) {
            if (!(f instanceof Fact fact)) continue;
            if (fact.name().equals("dependency") && fact.value() != null) {
                String[] gav = fact.value().split(":");
                String rule = gav.length >= 2 ? GraphRules.POOL_DEPENDENCIES.get(gav[0] + ":" + gav[1]) : null;
                if (rule != null && !fact.evidence().isEmpty()) {
                    FactEvidence e = fact.evidence().get(0);
                    deps.add(new FactEvidence(rule, e.path(), e.line(), e.commitSha(), e.sha256()));
                }
            } else if (fact.name().equals(SpringConfigFacts.HIKARI_MAX_POOL)) {
                maxByProfile.put(fact.profile() == null ? ConfigDocs.DEFAULT_PROFILE : fact.profile(), fact);
            } else if (fact.name().equals(SpringConfigFacts.DATASOURCE_TYPE) && fact.status() == FactStatus.KNOWN
                    && !GraphRules.HIKARI_DATASOURCE.equals(fact.value())) {
                otherType = true;
            }
        }
        Map<String, List<FactEvidence>> stores = new TreeMap<>();
        for (FactEntry f : in.facts()) {
            if (f instanceof Fact fact && fact.name().equals("service") && GraphRules.RELATIONAL_KINDS.contains(fact.value())) {
                stores.computeIfAbsent(fact.value(), k -> new ArrayList<>()).addAll(fact.evidence());
            }
        }
        if (deps.isEmpty() || stores.isEmpty() || otherType) return;

        List<FactEvidence> evidence = new ArrayList<>(deps);
        Map<String, Object> props = new HashMap<>();
        props.put("kind", GraphRules.POOL_KIND);
        Fact own = maxByProfile.remove(ConfigDocs.DEFAULT_PROFILE);
        if (own == null) {
            props.put("maxSize", GraphRules.HIKARI_DEFAULT_MAX_POOL);
            props.put("maxSizeSource", "default");
            FactEvidence d = deps.get(0);
            evidence.add(new FactEvidence(GraphRules.RULE_POOL_DEFAULT, d.path(), d.line(), d.commitSha(), d.sha256()));
        } else {
            Integer v = poolSize(own);
            props.put("maxSize", v);
            props.put("maxSizeSource", v == null ? "unresolved" : "configured");
            evidence.addAll(own.evidence());
        }
        if (!maxByProfile.isEmpty()) {
            StringBuilder json = new StringBuilder("{");
            maxByProfile.forEach((profile, fact) -> {
                if (json.length() > 1) json.append(',');
                Integer v = poolSize(fact);
                json.append('"').append(profile.replace("\\", "\\\\").replace("\"", "\\\"")).append("\":").append(v == null ? "null" : v);
                evidence.addAll(fact.evidence());
            });
            props.put("maxSizeByProfile", json.append('}').toString());
        }
        String key = GraphModel.CONNECTION_POOL + ":" + GraphRules.POOL_KIND;
        nodes.put(key, new Node(key, GraphModel.CONNECTION_POOL, props, deps.get(0).rule(), evidence));
        Certainty c = stores.size() == 1 ? Certainty.CERTAIN : Certainty.POSSIBLE;
        stores.forEach((kind, ev) -> {
            String store = GraphModel.storeKey(GraphModel.DATASTORE, kind);
            if (!nodes.containsKey(store)) return;
            List<FactEvidence> all = new ArrayList<>(ev);
            all.addAll(deps);
            edge(GraphModel.POOLS, key, store, c, "pool-serves", all);
        });
    }

    /** A literal whole number 1..100000, else null (placeholder, secret, not a number). */
    private static Integer poolSize(Fact f) {
        if (f.status() != FactStatus.KNOWN || f.value() == null || !f.value().trim().matches("\\d{1,6}")) return null;
        int v = Integer.parseInt(f.value().trim());
        return v >= 1 && v <= 100_000 ? v : null;
    }

    /** STRIPE, HTTP_OUT, or a REDIS without a dependency fact: nodes known only from the calls. */
    private void libraryNodes() {
        libraryNodeEvidence.forEach((key, ev) -> {
            if (nodes.containsKey(key)) return;
            String label = key.substring(0, key.indexOf(':'));
            String kind = key.substring(key.indexOf(':') + 1);
            nodes.put(key, new Node(key, label, Map.of("kind", kind), "library-call", ev));
        });
    }

    private void endpoints() {
        for (Endpoint ep : in.endpoints()) {
            String key = "Endpoint:" + ep.method() + " " + (ep.path() != null ? ep.path() : "null#" + ep.rawPath())
                    + " " + ep.handler();
            Map<String, Object> props = new HashMap<>();
            props.put("method", ep.method());
            props.put("path", ep.path());
            props.put("handler", ep.handler());
            props.put("module", ep.module());
            props.put("status", ep.status().name());
            nodes.putIfAbsent(key, new Node(key, GraphModel.ENDPOINT, props, "endpoint-fact", ep.evidence()));
            FactEvidence mapping = ep.evidence().stream().filter(e -> e.rule().equals("handler-mapping")).findFirst()
                    .orElse(null);
            String handler = handlerMethod(ep.handler(), mapping);
            if (handler != null && mapping != null) {
                edge(GraphModel.HANDLED_BY, key, handler, null, "handler-mapping", List.of(mapping));
            }
        }
    }

    /**
     * Sets beyondDepthLimit on each Endpoint: true when a method is reachable from its handler only
     * through more than {@link #MAX_DEPTH} calls, so `ask` (which stops there) may miss things.
     */
    private void markDepth() {
        Map<String, List<String>> out = new HashMap<>();
        Map<String, String> handlerOf = new HashMap<>();
        for (Edge e : edges.values()) {
            if (e.type().equals(GraphModel.CALLS)) out.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            if (e.type().equals(GraphModel.HANDLED_BY)) handlerOf.put(e.from(), e.to());
        }
        for (Node n : List.copyOf(nodes.values())) {
            if (!n.label().equals(GraphModel.ENDPOINT)) continue;
            boolean beyond = false;
            String h = handlerOf.get(n.key());
            if (h != null) {
                Map<String, Integer> dist = new HashMap<>();
                java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                dist.put(h, 0);
                queue.add(h);
                while (!queue.isEmpty() && !beyond) {
                    String m = queue.poll();
                    for (String x : out.getOrDefault(m, List.of())) {
                        if (dist.containsKey(x)) continue;
                        int d = dist.get(m) + 1;
                        if (d > MAX_DEPTH) {
                            beyond = true;
                            break;
                        }
                        dist.put(x, d);
                        queue.add(x);
                    }
                }
            }
            Map<String, Object> props = new HashMap<>(n.props());
            props.put("beyondDepthLimit", beyond);
            nodes.put(n.key(), new Node(n.key(), n.label(), props, n.rule(), n.evidence()));
        }
    }

    /** The method the mapping annotates: the first method of that name declared at or after the mapping line. */
    private String handlerMethod(String handler, FactEvidence mapping) {
        int dot = handler.lastIndexOf('.');
        if (dot <= 0) return null;
        Entry e = index.get(handler.substring(0, dot));
        if (e == null) return null;
        String name = handler.substring(dot + 1);
        MethodInfo best = null;
        for (MethodInfo m : e.type().methods()) {
            if (!m.name().equals(name)) continue;
            if (mapping != null && mapping.line() != null && m.line() < mapping.line()) continue;
            if (best == null || m.line() < best.line()) best = m;
        }
        return best == null ? null : GraphModel.methodKey(fqn(e, best));
    }

    /** One edge per (type, from, to): the strongest certainty wins; evidence is merged. */
    private void edge(String type, String from, String to, Certainty certainty, String rule, List<FactEvidence> ev) {
        String key = type + "|" + from + "|" + to;
        Edge prev = edges.get(key);
        if (prev == null) {
            edges.put(key, new Edge(type, from, to, certainty, rule, ev));
            return;
        }
        List<FactEvidence> merged = new ArrayList<>(prev.evidence());
        merged.addAll(ev);
        boolean stronger = prev.certainty() == Certainty.POSSIBLE && certainty == Certainty.CERTAIN;
        edges.put(key, new Edge(type, from, to, stronger ? certainty : prev.certainty(),
                stronger ? rule : prev.rule(), merged));
    }
}
