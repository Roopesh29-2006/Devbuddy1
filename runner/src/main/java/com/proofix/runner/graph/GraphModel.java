package com.proofix.runner.graph;

import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.scan.model.Warning;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The code graph in memory, in a fixed order (nodes by key, edges by type, from, to), before it
 * is written to Relate. Every node and edge carries the rule that produced it and its evidence.
 *
 * @param unresolvedCalls calls whose receiver or target could not be determined (no edge)
 * @param complete        false when the sources show calls the graph cannot see, or were not all read
 */
public record GraphModel(List<Node> nodes, List<Edge> edges, int unresolvedCalls, boolean complete,
                         List<Warning> warnings) {

    public static final String ENDPOINT = "Endpoint";
    public static final String METHOD = "Method";
    public static final String DATASTORE = "Datastore";
    public static final String EXTERNAL = "ExternalService";
    public static final String SETTING = "Setting";
    public static final String CONNECTION_POOL = "ConnectionPool";

    public static final String HANDLED_BY = "HANDLED_BY";
    public static final String CALLS = "CALLS";
    public static final String USES = "USES";
    public static final String NEEDS = "NEEDS";
    public static final String POOLS = "POOLS";

    public GraphModel {
        nodes = nodes.stream().sorted(Comparator.comparing(Node::key)).toList();
        edges = edges.stream().sorted(Edge.ORDER).toList();
        warnings = List.copyOf(warnings);
    }

    /**
     * A node. {@code key} is unique and stable ("Method:com.x.A.run()", "Datastore:POSTGRESQL");
     * {@code props} are its properties (sorted; values are String, Integer, Boolean or null).
     */
    public record Node(String key, String label, Map<String, Object> props, String rule, List<FactEvidence> evidence) {
        public Node {
            props = Collections.unmodifiableMap(new TreeMap<>(props));
            evidence = sorted(evidence);
        }
    }

    /** An edge; {@code certainty} is null for HANDLED_BY and NEEDS. */
    public record Edge(String type, String from, String to, Certainty certainty, String rule, List<FactEvidence> evidence) {
        static final Comparator<Edge> ORDER = Comparator.comparing(Edge::type).thenComparing(Edge::from)
                .thenComparing(Edge::to);

        public Edge {
            evidence = sorted(evidence);
        }
    }

    static List<FactEvidence> sorted(List<FactEvidence> evidence) {
        return evidence.stream().distinct().sorted(FactEvidence.ORDER).toList();
    }

    public static String methodKey(String fqn) {
        return METHOD + ":" + fqn;
    }

    public static String storeKey(String label, String kind) {
        return label + ":" + kind;
    }

    public static String settingKey(String name) {
        return SETTING + ":" + name;
    }
}
