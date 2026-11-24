package com.quickcart.demo;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the demo's two profiles as files (no Spring context, no database): H2 stays the default,
 * and the postgres profile takes its password only from an environment variable, with no default.
 */
class DemoProfileFilesTest {

    private static final Path RESOURCES = Path.of("src", "main", "resources");

    private static Properties load(String name) throws IOException {
        Path f = RESOURCES.resolve(name);
        assertTrue(Files.isRegularFile(f), f + " is missing");
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return p;
    }

    @Test
    void defaultProfileIsStillInMemoryH2WithoutAPassword() throws IOException {
        Properties p = load("application.properties");
        assertTrue(p.getProperty("spring.datasource.url").startsWith("jdbc:h2:mem:"), p.getProperty("spring.datasource.url"));
        assertNull(p.getProperty("spring.datasource.password"));
        assertNull(p.getProperty("spring.profiles.active"), "no profile is switched on by default");
        assertEquals("127.0.0.1", p.getProperty("server.address"));
    }

    @Test
    void postgresProfilePasswordComesOnlyFromTheEnvironment() throws IOException {
        Properties p = load("application-postgres.properties");
        // exactly the placeholder: no ":default" fallback, no literal value
        assertEquals("${DEMO_PG_PASSWORD}", p.getProperty("spring.datasource.password"));
        String url = p.getProperty("spring.datasource.url");
        assertTrue(url.startsWith("jdbc:postgresql://127.0.0.1:"), "loopback only: " + url);
        assertFalse(url.contains("password"), "no password in the URL: " + url);
    }

    @Test
    void postgresProfileLeavesThePoolAtItsDefaultSize() throws IOException {
        Properties p = load("application-postgres.properties");
        for (String key : p.stringPropertyNames()) {
            assertFalse(key.startsWith("spring.datasource.hikari."), "the pool is not tuned: " + key);
        }
    }

    @Test
    void noOtherPropertiesFileHoldsAPassword() throws IOException {
        try (var files = Files.list(RESOURCES)) {
            for (Path f : files.filter(x -> x.getFileName().toString().endsWith(".properties")).toList()) {
                Properties p = load(f.getFileName().toString());
                String pw = p.getProperty("spring.datasource.password");
                if (pw != null) assertEquals("${DEMO_PG_PASSWORD}", pw, f.toString());
            }
        }
    }
}
