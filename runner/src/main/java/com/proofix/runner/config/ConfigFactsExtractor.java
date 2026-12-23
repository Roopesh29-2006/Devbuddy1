package com.proofix.runner.config;

import com.proofix.runner.config.jdk.JavaVersionConflict;
import com.proofix.runner.config.gradle.GradleFacts;
import com.proofix.runner.config.maven.LoadedPom;
import com.proofix.runner.config.maven.MavenFacts;
import com.proofix.runner.config.spring.SpringConfigFacts;
import com.proofix.runner.detect.MarkerReader;
import com.proofix.runner.detect.model.Detection;
import com.proofix.runner.detect.model.Role;
import com.proofix.runner.detect.model.Stack;
import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.facts.model.FactEntry;
import com.proofix.runner.graph.GraphBuilder;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphSources;
import com.proofix.runner.scan.model.ScanResult;
import com.proofix.runner.scan.model.Warning;
import com.proofix.runner.source.JavaSources;
import com.proofix.runner.source.SourceFacts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Runs the config-fact extractors for every backend java-maven or java-gradle stack (root and member modules),
 * then the Java source facts ({@link SourceFacts}), then builds the code graph ({@link GraphBuilder})
 * from its own source pass ({@link GraphSources}) and those facts.
 * Reads files only through the given {@link MarkerReader}; never executes anything.
 */
public final class ConfigFactsExtractor {
    private ConfigFactsExtractor() {}

    public static final String MAVEN_KIND = "java-maven";
    public static final String GRADLE_KIND = "java-gradle";

    /**
     * endpointsComplete: every endpoint of the analysed backends is listed (see SourceFacts).
     * graph: the code graph in memory (written to Relate only when the CLI is given --graph).
     */
    public record Result(List<FactEntry> facts, List<Warning> warnings, List<Endpoint> endpoints,
                         boolean endpointsComplete, GraphModel graph) {
        public Result {
            facts = List.copyOf(facts);
            warnings = List.copyOf(warnings);
            endpoints = List.copyOf(endpoints);
        }

        /** No config facts and no endpoints (nothing was analysed). */
        public static Result empty() {
            return new Result(List.of(), List.of(), List.of(), false, emptyGraph());
        }
    }

    public static Result extract(ScanResult scan, Detection detection, MarkerReader reader) {
        return extract(scan, detection, reader, JavaSources.MAX_PARSED);
    }

    public static Result extract(ScanResult scan, Detection detection, MarkerReader reader, int maxParsedSources) {
        return extract(scan, detection, reader, maxParsedSources, GraphSources.MAX_PARSED, List.of());
    }

    /** {@code pages} ("METHOD /path") are listed even when no source declares them. */
    public static Result extract(ScanResult scan, Detection detection, MarkerReader reader, List<String> pages) {
        return extract(scan, detection, reader, JavaSources.MAX_PARSED, GraphSources.MAX_PARSED, pages);
    }

    public static GraphModel emptyGraph() {
        return new GraphModel(List.of(), List.of(), 0, false, List.of());
    }

    public static Result extract(ScanResult scan, Detection detection, MarkerReader reader, int maxParsedSources,
                                 int maxGraphSources) {
        return extract(scan, detection, reader, maxParsedSources, maxGraphSources, List.of());
    }

    private static Result extract(ScanResult scan, Detection detection, MarkerReader reader, int maxParsedSources,
                                  int maxGraphSources, List<String> pages) {
        ConfigContext ctx = new ConfigContext(scan, reader);
        Map<String, LoadedPom> cache = new HashMap<>();
        List<FactEntry> facts = new ArrayList<>();
        Map<String, SpringConfigFacts.EnvAcc> env = new TreeMap<>();
        List<JavaSources.Module> modules = new ArrayList<>();
        java.util.Set<String> done = new java.util.HashSet<>();
        // Maven stacks first: a module with both a pom.xml and a Gradle build is read from its pom.xml
        List<Stack> ordered = new ArrayList<>(detection.stacks());
        ordered.sort(java.util.Comparator.comparingInt(s -> MAVEN_KIND.equals(s.kind()) ? 0 : 1));
        for (Stack s : ordered) {
            boolean maven = MAVEN_KIND.equals(s.kind());
            if ((!maven && !GRADLE_KIND.equals(s.kind())) || !Role.BACKEND.equals(s.role())) continue;
            List<String> dirs = new ArrayList<>();
            dirs.add(s.path());
            dirs.addAll(s.members());
            for (String dir : dirs) {
                if (done.contains(dir)) continue;
                MavenFacts.Module m = maven ? MavenFacts.extract(ctx, dir, cache) : GradleFacts.extract(ctx, dir);
                if (m == null) continue;
                done.add(dir);
                modules.add(new JavaSources.Module(dir, s.path(), m.app()));
                facts.add(m.app()
                        ? JavaVersionConflict.apply(ctx, m.javaVersion(), dir, s.path())
                        : m.javaVersion());
                facts.addAll(m.facts());
                if (m.app()) SpringConfigFacts.extract(ctx, m, env, facts);
            }
        }
        SourceFacts.Result source = SourceFacts.extract(ctx, detection, modules, facts, env, maxParsedSources);
        List<Endpoint> endpoints = withPages(source.endpoints(), pages);
        facts.addAll(SpringConfigFacts.envFacts(env));
        if (modules.isEmpty()) otherStackDatabases(ctx, facts);

        Map<String, String> moduleStack = new HashMap<>();
        for (JavaSources.Module m : modules) moduleStack.put(m.dir(), m.stackPath());
        GraphSources.Result graphSources = GraphSources.read(ctx, modules, maxGraphSources);
        GraphModel graph = GraphBuilder.build(new GraphBuilder.Input(graphSources.units(), endpoints, facts,
                moduleStack, scan.git().commitSha(), graphSources.complete(), List.of()));
        List<Warning> warnings = new ArrayList<>(ctx.warnings());
        warnings.addAll(graph.warnings());
        return new Result(facts, warnings, endpoints, source.complete(), graph);
    }

    static final String RULE_DRIVER = "database-driver";

    /** The databases of a repository without Java, from the drivers its Python, Node or Go app uses. */
    private static void otherStackDatabases(ConfigContext ctx, List<FactEntry> facts) {
        com.proofix.runner.polyglot.RepoAnalysis app;
        try {
            app = com.proofix.runner.polyglot.PolyglotAnalyzer.analyze(ctx.scan().root());
        } catch (java.io.IOException e) {
            return;
        }
        for (String kind : app.database().datastoreKinds()) {
            FactEvidence at = new FactEvidence(RULE_DRIVER, app.appPath(), null, ctx.scan().git().commitSha(), null);
            facts.add(new Fact("service", kind, FactStatus.KNOWN, Fact.VERIFIED, app.appPath(), null, null, List.of(at), null, null, null));
        }
    }

    static final String GIVEN = "given on the command line, not found in the source";

    private static List<Endpoint> withPages(List<Endpoint> found, List<String> pages) {
        List<Endpoint> all = new ArrayList<>(found);
        for (String page : pages) {
            int space = page.indexOf(' ');
            String method = page.substring(0, space);
            String path = page.substring(space + 1);
            if (all.stream().anyMatch(e -> e.method().equals(method) && path.equals(e.path()))) continue;
            all.add(new Endpoint(method, path, List.of(), "(given page)", ".", FactStatus.KNOWN, GIVEN, null, List.of()));
        }
        all.sort(Endpoint.ORDER);
        return all;
    }
}
