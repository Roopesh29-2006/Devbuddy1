package com.proofix.agent;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The agent runs the runner's code (and so Relate) beside Google ADK in one JVM: the Jackson 2.x
 * family must be the one version Relate is built against, and ADK stays pinned.
 */
class DependencyVersionsTest {

    @Test
    void jacksonIsTheRunnersAlignedVersion() {
        assertEquals("2.23.0", com.fasterxml.jackson.databind.cfg.PackageVersion.VERSION.toString());
        assertEquals("2.23.0", com.fasterxml.jackson.core.json.PackageVersion.VERSION.toString());
        assertEquals("2.23.0", com.fasterxml.jackson.datatype.jdk8.PackageVersion.VERSION.toString());
        assertEquals("2.23.0", com.fasterxml.jackson.datatype.jsr310.PackageVersion.VERSION.toString());
    }

    @Test
    void adkIsPinned() throws Exception {
        try (InputStream in = com.google.adk.models.BaseLlm.class.getResourceAsStream(
                "/META-INF/maven/com.google.adk/google-adk/pom.properties")) {
            Properties p = new Properties();
            p.load(in);
            assertEquals("1.15.0", p.getProperty("version"));
        }
    }
}
