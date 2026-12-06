package com.proofix.agent.app;

import com.proofix.agent.setup.DevBuddyConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Local mode start: the newest real jar, DevBuddy's flags in place, each flag listed; switches turn them off. */
class LocalAppTest {

    @TempDir
    Path dir;

    static DevBuddyConfig cfg(String start) throws Exception {
        return DevBuddyConfig.parse("target: {mode: local, appDir: app, port: 8080}\nstart: {jar: 'target/*.jar'" + start + "}\n"
                + "ready: {healthUrl: /actuator/health}\n");
    }

    @Test
    void picksTheNewestJarAndSkipsPlainJars() throws Exception {
        Path t = Files.createDirectories(dir.resolve("target"));
        Path old = Files.writeString(t.resolve("app-0.9.jar"), "x");
        Path neu = Files.writeString(t.resolve("app-1.0.jar"), "x");
        Path plain = Files.writeString(t.resolve("app-1.0-plain.jar"), "x");
        Files.setLastModifiedTime(old, FileTime.fromMillis(1_000));
        Files.setLastModifiedTime(neu, FileTime.fromMillis(2_000));
        Files.setLastModifiedTime(plain, FileTime.fromMillis(3_000));
        assertEquals(neu.toAbsolutePath(), LocalApp.findJar(dir, "target/*.jar"));
    }

    @Test
    void flagsAreAddedListedAndSwitchedOff() throws Exception {
        Files.createDirectories(dir.resolve("target"));
        Files.writeString(dir.resolve("target/app.jar"), "x");
        DevBuddyConfig on = cfg(", javaArgs: '-Xmx1g', appArgs: '--spring.profiles.active=test'");
        LocalApp.Flags f = LocalApp.flags(on, dir.resolve("rec.jfr"), null, null);
        List<String> w = LocalApp.words(on, dir, f);
        assertTrue(w.get(1).startsWith("-XX:StartFlightRecording="), w.toString());
        assertEquals("-Xmx1g", w.get(2));
        assertEquals("-jar", w.get(3));
        assertEquals(LocalApp.EXPOSE_METRICS, w.get(5));
        assertEquals(LocalApp.TOMCAT_METRICS, w.get(6));
        assertEquals("--spring.profiles.active=test", w.get(7));
        assertEquals(2, f.listed().size());
        LocalApp.Flags off = LocalApp.flags(cfg(", jfr: false, tracing: false, exposeMetrics: false"), dir.resolve("rec.jfr"), null, null);
        assertTrue(off.jvm().isEmpty() && off.app().isEmpty() && off.listed().isEmpty());
    }

    @Test
    void theTracingAgentRunsOnlyWithDevBuddysFileOnlyConfig() throws Exception {
        Path agent = Files.writeString(dir.resolve("opentelemetry-javaagent.jar"), "x");
        Path yaml = Files.writeString(dir.resolve("otel.yaml"), "x");
        DevBuddyConfig on = cfg("");
        LocalApp.Flags without = LocalApp.flags(on, null, agent, null);
        assertTrue(without.jvm().stream().noneMatch(w -> w.startsWith("-javaagent")), "the agent's defaults would send to a collector");
        LocalApp.Flags with = LocalApp.flags(on, null, agent, yaml);
        assertTrue(with.jvm().contains("-javaagent:" + agent.toAbsolutePath()), with.jvm().toString());
        assertTrue(with.jvm().contains("-Dotel.config.file=" + yaml.toAbsolutePath()));
        assertTrue(with.listed().stream().anyMatch(l -> l.contains("nothing sent out")));
        assertTrue(LocalApp.flags(cfg(", tracing: false"), null, agent, yaml).jvm().isEmpty());
    }

    @Test
    void onlyAVerifiedAgentJarIsEverUsed() throws Exception {
        Path fake = Files.writeString(dir.resolve("opentelemetry-javaagent.jar"), "not the pinned agent");
        assertFalse(TracingAgent.verified(fake));
        assertFalse(TracingAgent.verified(dir.resolve("missing.jar")));
        assertEquals(null, TracingAgent.packaged(), "run from classes, not from a packaged jar");
    }

    @Test
    void aStartCommandGetsTheFlagsWhereItSays() throws Exception {
        DevBuddyConfig c = cfg(", command: 'java {jvmFlags} -jar my.jar {appFlags}', jfr: false");
        List<String> w = LocalApp.words(c, dir, LocalApp.flags(c, null, null, null));
        assertEquals(List.of("java", "-jar", "my.jar", LocalApp.EXPOSE_METRICS, LocalApp.TOMCAT_METRICS), w);
        assertFalse(w.contains("{jvmFlags}"));
    }
}
