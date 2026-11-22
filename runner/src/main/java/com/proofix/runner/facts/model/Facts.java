package com.proofix.runner.facts.model;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.proofix.runner.detect.model.Stack;
import com.proofix.runner.detect.model.TestTarget;
import com.proofix.runner.scan.model.Warning;

import java.util.List;

/** Root of facts.json (schemaVersion 4). Deterministic: no timestamps, no absolute paths. */
@JsonPropertyOrder({"schemaVersion", "repo", "scan", "stacks", "testTarget", "facts", "endpoints",
        "endpointsComplete", "graph", "warnings"})
public record Facts(int schemaVersion, Repo repo, Scan scan, List<Stack> stacks, TestTarget testTarget,
                    List<FactEntry> facts, List<Endpoint> endpoints, boolean endpointsComplete,
                    Graph graph, List<Warning> warnings) {

    public static final int SCHEMA_VERSION = 4;

    public Facts {
        stacks = List.copyOf(stacks);
        facts = facts.stream().sorted(FactEntry.ORDER).toList();
        endpoints = endpoints.stream().sorted(Endpoint.ORDER).toList();
        warnings = List.copyOf(warnings);
    }

    /**
     * The code graph (schemaVersion 4): node and edge counts (the GraphInfo node not counted),
     * calls that could not be resolved, whether the graph is complete, and the graph file's name
     * (its base name only, never a path) or null when no --graph was given.
     */
    @JsonPropertyOrder({"nodes", "edges", "unresolvedCalls", "complete", "file"})
    public record Graph(int nodes, int edges, int unresolvedCalls, boolean complete, String file) {}

    @JsonPropertyOrder({"commitSha", "dirty", "fileSource"})
    public record Repo(String commitSha, boolean dirty, String fileSource) {}

    @JsonPropertyOrder({"filesSeen", "dirsSkipped", "limitsHit"})
    public record Scan(int filesSeen, List<String> dirsSkipped, List<String> limitsHit) {
        public Scan {
            dirsSkipped = List.copyOf(dirsSkipped);
            limitsHit = List.copyOf(limitsHit);
        }
    }
}
