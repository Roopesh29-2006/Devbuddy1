package com.proofix.runner.config.gradle;

import com.proofix.runner.config.ConfigContext;
import com.proofix.runner.config.maven.MavenFacts;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.scan.model.ScannedFile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gradle facts for one module, read line by line from build.gradle or build.gradle.kts (Groovy or Kotlin
 * DSL): the Spring Boot plugin (app module and spring.boot.version), the main dependencies
 * ("group:artifact" strings; test configurations left out), the Java version (toolchain or
 * sourceCompatibility) and springBoot's mainClass. Gradle is never run, so anything computed
 * (variables, version catalogs, plugins applied from elsewhere) is not seen: such a value stays
 * UNRESOLVED with a reason. The result has the shape of a Maven module so the Spring config and source
 * facts work the same for both build tools.
 */
public final class GradleFacts {
    private GradleFacts() {}

    public static final String RULE_PLUGIN = "gradle-boot-plugin";
    public static final String RULE_DEP = "gradle-dependency";
    public static final String RULE_JAVA = "gradle-java-version";
    public static final String RULE_MAIN = "gradle-main-class";

    private static final Pattern BOOT_PLUGIN = Pattern.compile(
            "id\\s*\\(?\\s*[\"']org\\.springframework\\.boot[\"'](?:\\s*\\))?(?:\\s+version\\s*\\(?\\s*[\"']([^\"']+)[\"'])?");
    private static final Pattern BOOT_APPLY = Pattern.compile("apply\\s+plugin\\s*:\\s*[\"']org\\.springframework\\.boot[\"']");
    private static final Pattern DEP = Pattern.compile(
            "^\\s*(implementation|api|compile|runtimeOnly|compileOnly|developmentOnly|runtime)\\s*\\(?\\s*[\"']([A-Za-z0-9_.\\-]+):([A-Za-z0-9_.\\-]+)(?::[^\"']*)?[\"']");
    private static final Pattern TOOLCHAIN = Pattern.compile("languageVersion\\s*(?:=|\\.set\\()\\s*JavaLanguageVersion\\.of\\(\\s*[\"']?(\\d+)");
    private static final Pattern SOURCE_COMPAT = Pattern.compile(
            "sourceCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_(?:1_)?(\\d+)|[\"']?(?:1\\.)?(\\d+)[\"']?)");
    private static final Pattern MAIN_CLASS = Pattern.compile("mainClass(?:Name)?\\s*(?:=|\\.set\\()\\s*[\"']([A-Za-z_$][\\w.$]*)[\"']");

    /** The build file of a module directory, Groovy first; null when there is none. */
    public static ScannedFile buildFile(ConfigContext ctx, String dir) {
        ScannedFile f = ctx.file(ConfigContext.join(dir, "build.gradle"));
        return f != null ? f : ctx.file(ConfigContext.join(dir, "build.gradle.kts"));
    }

    /** null when the module has no readable build file. */
    public static MavenFacts.Module extract(ConfigContext ctx, String dir) {
        ScannedFile f = buildFile(ctx, dir);
        if (f == null) return null;
        ConfigContext.Source src = ctx.read(f);
        if (src == null) return null;
        String[] lines = new String(src.data().bytes(), StandardCharsets.UTF_8).split("\\R", -1);

        List<Fact> facts = new ArrayList<>();
        Map<String, FactEvidence> deps = new TreeMap<>();
        Fact java = null;
        boolean app = false;
        Integer pluginLine = null;
        String bootVersion = null;
        String mainClass = null;
        Integer mainLine = null;
        for (int i = 0; i < lines.length; i++) {
            String l = stripComment(lines[i]);
            int n = i + 1;
            Matcher m = BOOT_PLUGIN.matcher(l);
            if (m.find() || BOOT_APPLY.matcher(l).find()) {
                app = true;
                if (pluginLine == null) pluginLine = n;
                if (m.reset().find() && m.group(1) != null) bootVersion = m.group(1);
            }
            m = DEP.matcher(l);
            if (m.find()) {
                String ga = m.group(2) + ":" + m.group(3);
                if (!deps.containsKey(ga)) {
                    FactEvidence ev = ctx.cite(src, RULE_DEP, n);
                    deps.put(ga, ev);
                    facts.add(new Fact("dependency", ga, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null, List.of(ev), null, null, null));
                }
            }
            if (java == null) {
                m = TOOLCHAIN.matcher(l);
                String v = m.find() ? m.group(1) : null;
                if (v == null) {
                    m = SOURCE_COMPAT.matcher(l);
                    if (m.find()) v = m.group(1) != null ? m.group(1) : m.group(2);
                }
                if (v != null) {
                    java = new Fact("java.version", v, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null,
                            List.of(ctx.cite(src, RULE_JAVA, n)), null, null, null);
                }
            }
            m = MAIN_CLASS.matcher(l);
            if (mainClass == null && m.find()) {
                mainClass = m.group(1);
                mainLine = n;
            }
        }
        Map<String, List<FactEvidence>> services = new TreeMap<>();
        deps.forEach((ga, ev) -> {
            String svc = com.proofix.runner.config.maven.ServiceTable.service(ga);
            if (svc != null) services.computeIfAbsent(svc, k -> new ArrayList<>())
                    .add(new FactEvidence(MavenFacts.RULE_SERVICE, ev.path(), ev.line(), ev.commitSha(), ev.sha256()));
        });
        services.forEach((svc, evs) -> facts.add(new Fact("service", svc, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null, evs, null, null, null)));
        if (java == null) {
            java = new Fact("java.version", null, FactStatus.UNRESOLVED, Fact.VERIFIED, dir, null, null, List.of(), null, null,
                    "no toolchain or sourceCompatibility literal in the Gradle build file");
        }
        if (app) {
            FactEvidence pe = ctx.cite(src, RULE_PLUGIN, pluginLine);
            facts.add(new Fact("app.module", dir, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null, List.of(pe), null, null, null));
            facts.add(bootVersion != null
                    ? new Fact("spring.boot.version", bootVersion, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null, List.of(pe), null, null, null)
                    : new Fact("spring.boot.version", null, FactStatus.UNRESOLVED, Fact.VERIFIED, dir, null, null, List.of(pe), null, null,
                    "the plugin's version is not written in this file (settings, a version catalog or a parent build)"));
            if (mainClass != null) {
                facts.add(new Fact("entry.mainClass", mainClass, FactStatus.KNOWN, Fact.VERIFIED, dir, null, null,
                        List.of(ctx.cite(src, RULE_MAIN, mainLine)), null, null, null));
            }
        }
        return new MavenFacts.Module(dir, null, app, java, facts, deps);
    }

    private static String stripComment(String l) {
        int c = l.indexOf("//");
        // keep "//" inside a string (a URL); only strip when no quote comes before it
        if (c >= 0 && l.substring(0, c).chars().noneMatch(ch -> ch == '"' || ch == '\'')) return l.substring(0, c);
        return l;
    }
}
