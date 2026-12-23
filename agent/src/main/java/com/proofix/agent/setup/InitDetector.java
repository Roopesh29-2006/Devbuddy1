package com.proofix.agent.setup;

import com.proofix.runner.config.ConfigFactsExtractor;
import com.proofix.runner.config.spring.SpringConfigFacts;
import com.proofix.runner.detect.MarkerReader;
import com.proofix.runner.detect.StackDetector;
import com.proofix.runner.detect.model.Detection;
import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEntry;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.scan.Limits;
import com.proofix.runner.scan.Scanner;
import com.proofix.runner.scan.model.ScanResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * What {@code devbuddy init} finds in a Spring Boot repository, using the runner's read-only scan (no build
 * tool or app code is run): build tool and wrapper, Spring Boot version, main class, server port per
 * profile, Actuator, the management port and health path, a configured datasource, the test command and
 * the pages found. Values the scan could not establish stay null; the written file says so.
 */
public final class InitDetector {
    private InitDetector() {}

    public enum BuildTool { MAVEN, GRADLE }

    /**
     * {@code appDir}: the app module, relative to the repository ("." for the root). {@code ports}: profile
     * ("default", ...) to server.port. {@code healthPath}: the effective health path (null without Actuator).
     * {@code datasource}: the database kinds configured (H2, POSTGRESQL, ...), by profile.
     */
    public record Detected(BuildTool buildTool, boolean wrapper, String appDir, String bootVersion, String mainClass,
                           Map<String, String> ports, boolean actuator, String managementPort, String healthPath,
                           String contextPath, Map<String, String> datasource, List<Endpoint> endpoints,
                           List<String> notes) {
        /** The port of the default profile, else 8080 (Spring Boot's default). */
        public int port() {
            String p = ports.get("default");
            return p != null && p.matches("\\d{1,5}") ? Integer.parseInt(p) : 8080;
        }

        public boolean hasDatasource() {
            return !datasource.isEmpty();
        }
    }

    /** Writes the code map of {@code repo} (what the chat's read tools use) to {@code out}. */
    public static void writeGraph(Path repo, Path out) throws IOException {
        writeGraph(repo, out, List.of());
    }

    /** The same, with {@code pages} ("METHOD /path") on the map even when no source declares them. */
    public static void writeGraph(Path repo, Path out, List<String> pages) throws IOException {
        if (!Files.isDirectory(repo)) throw new IOException("not a folder");
        ScanResult scan = Scanner.forRepo(Limits.DEFAULTS).scan(repo);
        Detection d = new StackDetector(Limits.DEFAULTS.maxMarkerBytes()).detect(scan);
        ConfigFactsExtractor.Result r = ConfigFactsExtractor.extract(scan, d, new MarkerReader(scan.root(), Limits.DEFAULTS.maxMarkerBytes()), pages);
        Files.createDirectories(out.toAbsolutePath().getParent());
        try {
            com.proofix.runner.graph.store.GraphStore.write(r.graph(), out);
        } catch (com.proofix.runner.graph.store.GraphStore.GraphStoreException e) {
            throw new IOException("the code map could not be written", e);
        }
    }

    public static Detected detect(Path repo) throws IOException {
        if (!Files.isDirectory(repo)) throw new IOException("not a folder");
        ScanResult scan = Scanner.forRepo(Limits.DEFAULTS).scan(repo);
        Detection d = new StackDetector(Limits.DEFAULTS.maxMarkerBytes()).detect(scan);
        ConfigFactsExtractor.Result r = ConfigFactsExtractor.extract(scan, d, new MarkerReader(scan.root(), Limits.DEFAULTS.maxMarkerBytes()));
        List<Fact> facts = new ArrayList<>();
        for (FactEntry e : r.facts()) if (e instanceof Fact f) facts.add(f);
        List<String> notes = new ArrayList<>();

        String appDir = first(facts, "app.module", null, null);
        if (appDir == null) {
            notes.add("no Spring Boot app module was found (no Boot plugin in a pom.xml or Gradle build)");
            appDir = ".";
        }
        final String dir = appDir;
        BuildTool tool = null;
        for (var s : d.stacks()) {
            boolean covers = s.path().equals(dir) || s.members().contains(dir) || s.path().equals(".");
            if (!covers) continue;
            if (s.kind().equals(ConfigFactsExtractor.MAVEN_KIND)) {
                tool = BuildTool.MAVEN;
                break;
            }
            if (s.kind().equals(ConfigFactsExtractor.GRADLE_KIND) && tool == null) tool = BuildTool.GRADLE;
        }
        if (tool == null) {
            notes.add("no Maven or Gradle build was found");
            tool = BuildTool.MAVEN;
        }
        boolean wrapper = tool == BuildTool.MAVEN
                ? Files.isRegularFile(repo.resolve("mvnw")) || Files.isRegularFile(repo.resolve("mvnw.cmd"))
                : Files.isRegularFile(repo.resolve("gradlew")) || Files.isRegularFile(repo.resolve("gradlew.bat"));

        Map<String, String> ports = byProfile(facts, SpringConfigFacts.SERVER_PORT, dir);
        boolean actuator = facts.stream().anyMatch(f -> f.module().equals(dir) && f.name().equals("dependency")
                && SpringConfigFacts.ACTUATOR.equals(f.value()));
        String health = actuator ? first(facts, SpringConfigFacts.HEALTH_EFFECTIVE, dir, "default") : null;
        if (actuator && health == null) health = "/actuator/health";
        Map<String, String> ds = byProfile(facts, SpringConfigFacts.DATASOURCE_KIND, dir);
        if (ds.isEmpty() && facts.stream().anyMatch(f -> f.module().equals(dir) && f.name().equals("dependency")
                && String.valueOf(f.value()).endsWith("spring-boot-starter-data-jpa"))) {
            ds.put("default", "embedded or auto-configured (JPA present, no datasource URL in the config)");
        }
        List<Endpoint> endpoints = r.endpoints().stream().filter(e -> e.module() == null || e.module().equals(dir)).toList();
        if (endpoints.isEmpty()) notes.add("no pages (controller methods) were found in the source");
        return new Detected(tool, wrapper, dir, first(facts, "spring.boot.version", dir, null),
                first(facts, "entry.mainClass", dir, null), ports, actuator,
                first(facts, SpringConfigFacts.MGMT_PORT, dir, "default"), health,
                first(facts, SpringConfigFacts.CONTEXT_PATH, dir, "default"), ds, endpoints, notes);
    }

    private static String first(List<Fact> facts, String name, String module, String profile) {
        for (Fact f : facts) {
            if (!f.name().equals(name) || f.value() == null || f.status() == FactStatus.UNRESOLVED) continue;
            if (module != null && !f.module().equals(module)) continue;
            if (profile != null && f.profile() != null && !f.profile().equals(profile)) continue;
            return f.value();
        }
        return null;
    }

    private static Map<String, String> byProfile(List<Fact> facts, String name, String module) {
        Map<String, String> out = new TreeMap<>();
        for (Fact f : facts) {
            if (f.name().equals(name) && f.module().equals(module) && f.value() != null) {
                out.putIfAbsent(f.profile() == null ? "default" : f.profile().toLowerCase(Locale.ROOT), f.value());
            }
        }
        return out;
    }
}
