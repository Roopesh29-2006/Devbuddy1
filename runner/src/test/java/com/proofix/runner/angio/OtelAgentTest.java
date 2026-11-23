package com.proofix.runner.angio;

import com.proofix.runner.testutil.Links;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OtelAgentTest {

    @TempDir
    Path tmp;

    private static final byte[] CONTENT = "pretend agent jar".getBytes(StandardCharsets.UTF_8);

    private Path jar() throws Exception {
        return Files.write(tmp.resolve("agent.jar"), CONTENT);
    }

    @Test
    void matchingHashIsAccepted() throws Exception {
        Path jar = jar();
        String sha = OtelAgent.sha256(jar);
        assertDoesNotThrow(() -> OtelAgent.verify(jar, sha, CONTENT.length));
    }

    @Test
    void mismatchIsRefused() throws Exception {
        Path jar = jar();
        String wrong = "0".repeat(64);
        AngioException e = assertThrows(AngioException.class, () -> OtelAgent.verify(jar, wrong, CONTENT.length));
        assertEquals("refused: agent jar SHA-256 does not match the pinned value", e.getMessage());
    }

    @Test
    void oneChangedByteIsRefused() throws Exception {
        Path jar = jar();
        String sha = OtelAgent.sha256(jar);
        byte[] tampered = CONTENT.clone();
        tampered[0] ^= 1;
        Files.write(jar, tampered);
        assertThrows(AngioException.class, () -> OtelAgent.verify(jar, sha, CONTENT.length));
    }

    @Test
    void wrongSizeIsRefused() throws Exception {
        Path jar = jar();
        String sha = OtelAgent.sha256(jar);
        AngioException e = assertThrows(AngioException.class, () -> OtelAgent.verify(jar, sha, CONTENT.length + 1));
        assertEquals("refused: agent jar has the wrong size", e.getMessage());
    }

    @Test
    void missingFileIsRefused() {
        AngioException e = assertThrows(AngioException.class, () -> OtelAgent.verify(tmp.resolve("none.jar")));
        assertTrue(e.getMessage().startsWith("refused: agent jar not found"), e.getMessage());
    }

    @Test
    void directoryIsRefused() {
        assertThrows(AngioException.class, () -> OtelAgent.verify(tmp, "0".repeat(64), 0));
    }

    @Test
    void symlinkIsRefusedEvenToAGoodJar() throws Exception {
        Path jar = jar();
        String sha = OtelAgent.sha256(jar);
        Path link = tmp.resolve("link.jar");
        Links.symlinkOrSkip(link, jar);
        AngioException e = assertThrows(AngioException.class, () -> OtelAgent.verify(link, sha, CONTENT.length));
        assertEquals("refused: agent jar is not a regular file", e.getMessage());
    }

    @Test
    void pinsMatchTheScriptsPropertiesFile() throws Exception {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of("../tools/angio/otel-agent.properties"))) {
            p.load(r);
        }
        assertEquals(OtelAgent.VERSION, p.getProperty("version"));
        assertEquals(OtelAgent.URL, p.getProperty("url"));
        assertEquals(OtelAgent.SHA256, p.getProperty("sha256"));
        assertEquals(Long.toString(OtelAgent.SIZE), p.getProperty("size"));
        assertTrue(OtelAgent.SHA256.matches("[0-9a-f]{64}"));
        assertTrue(OtelAgent.URL.startsWith(
                "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v"));
    }
}
