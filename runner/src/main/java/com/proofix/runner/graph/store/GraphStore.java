package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.RelateException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes a {@link GraphModel} to a Relate {@code .rl} file. The graph is built in a temp file in
 * the target's directory and then moved over the target atomically, so a failed write never
 * leaves a half-written graph and keeps the previous one. Every scan writes a new graph from
 * scratch. Statements are fixed text; all values are bound as parameters.
 */
public final class GraphStore {
    private GraphStore() {}

    /** Bumped when the stored shape changes; kept on the GraphInfo node. */
    public static final int STORE_VERSION = 1;
    public static final String SUFFIX = ".rl";
    public static final String INFO = "GraphInfo";

    /** Labels and relationship types are fixed text (they cannot be parameters). */
    private static final List<String> NODE_LABELS = List.of(GraphModel.ENDPOINT, GraphModel.METHOD,
            GraphModel.DATASTORE, GraphModel.EXTERNAL, GraphModel.SETTING, GraphModel.CONNECTION_POOL);
    private static final List<String> EDGE_TYPES = List.of(GraphModel.HANDLED_BY, GraphModel.CALLS,
            GraphModel.USES, GraphModel.NEEDS, GraphModel.POOLS);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Fixed-text failure; never carries graph content or Relate messages. */
    public static class GraphStoreException extends Exception {
        public GraphStoreException(String message) {
            super(message);
        }
    }

    /** Test seam: runs after the nodes are written and before the edges (fault injection). */
    interface Hook {
        void afterNodes() throws Exception;
    }

    public static void write(GraphModel model, Path target) throws GraphStoreException {
        write(model, target, () -> { });
    }

    static void write(GraphModel model, Path target, Hook hook) throws GraphStoreException {
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStoreException(e.getMessage());
        }
        Path t = target.toAbsolutePath().normalize();
        Path dir = t.getParent();
        if (dir == null || !Files.isDirectory(dir)) throw new GraphStoreException("graph directory does not exist");
        if (Files.isDirectory(t, LinkOption.NOFOLLOW_LINKS)) throw new GraphStoreException("graph path is a directory");
        Path tmp = dir.resolve("." + t.getFileName() + "." + HexFormat.of().formatHex(randomBytes()) + ".tmp" + SUFFIX);
        boolean moved = false;
        try {
            try (Database db = Database.open(tmp.toString()); Database.Connection c = db.connect()) {
                for (String label : NODE_LABELS) c.query("CREATE INDEX FOR (n:" + label + ") ON (n.key)");
                c.begin();
                try {
                    writeNodes(c, model);
                    hook.afterNodes();
                    writeEdges(c, model);
                    writeInfo(c, model);
                    c.commit();
                } catch (Exception e) {
                    try {
                        c.rollback();
                    } catch (RelateException ignored) {
                        // the transaction may already be gone; the temp file is deleted below
                    }
                    throw e;
                }
            }
            Files.move(tmp, t, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } catch (RelateException e) {
            throw new GraphStoreException("graph could not be written (" + e.getCode() + ")");
        } catch (IOException e) {
            throw new GraphStoreException("graph file could not be replaced");
        } catch (Exception e) {
            throw new GraphStoreException("graph could not be written");
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort: a leftover temp file never replaces the target
                }
            }
        }
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return b;
    }

    private static void writeNodes(Database.Connection c, GraphModel model) {
        for (String label : NODE_LABELS) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Node n : model.nodes()) {
                if (!n.label().equals(label)) continue;
                Map<String, Object> props = new HashMap<>();
                n.props().forEach((k, v) -> props.put(k, bindable(v)));
                props.put("key", n.key());
                props.put("rule", n.rule());
                props.put("evidence", evidenceJson(n.evidence()));
                rows.add(Map.of("props", props));
            }
            if (!rows.isEmpty()) c.query("UNWIND $rows AS r CREATE (n:" + label + ") SET n += r.props", Map.of("rows", rows));
        }
    }

    private static void writeEdges(Database.Connection c, GraphModel model) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Edge e : model.edges()) {
            String type = e.type();
            if (!EDGE_TYPES.contains(type)) throw new IllegalStateException("unknown edge type");
            String fromLabel = label(e.from());
            String toLabel = label(e.to());
            Map<String, Object> props = new HashMap<>();
            props.put("rule", e.rule());
            props.put("evidence", evidenceJson(e.evidence()));
            if (e.certainty() != null) props.put("certainty", e.certainty().name());
            groups.computeIfAbsent(type + "|" + fromLabel + "|" + toLabel, k -> new ArrayList<>())
                    .add(Map.of("from", e.from(), "to", e.to(), "props", props));
        }
        groups.forEach((g, rows) -> {
            String[] p = g.split("\\|");
            c.query("UNWIND $rows AS r MATCH (a:" + p[1] + " {key: r.from}) MATCH (b:" + p[2]
                    + " {key: r.to}) CREATE (a)-[e:" + p[0] + "]->(b) SET e += r.props", Map.of("rows", rows));
        });
    }

    private static void writeInfo(Database.Connection c, GraphModel model) {
        Map<String, Object> props = new HashMap<>();
        props.put("storeVersion", (long) STORE_VERSION);
        props.put("complete", model.complete());
        props.put("unresolvedCalls", (long) model.unresolvedCalls());
        props.put("nodes", (long) model.nodes().size());
        props.put("edges", (long) model.edges().size());
        c.query("CREATE (i:" + INFO + ") SET i += $props", Map.of("props", props));
    }

    /** The label part of a node key ("Method:..." -> "Method"), checked against the fixed list. */
    private static String label(String key) {
        String label = key.substring(0, key.indexOf(':'));
        if (!NODE_LABELS.contains(label)) throw new IllegalStateException("unknown node label");
        return label;
    }

    private static Object bindable(Object v) {
        return v instanceof Integer i ? Long.valueOf(i) : v;
    }

    static String evidenceJson(List<FactEvidence> evidence) {
        try {
            return JSON.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("evidence serialization failed");
        }
    }
}
