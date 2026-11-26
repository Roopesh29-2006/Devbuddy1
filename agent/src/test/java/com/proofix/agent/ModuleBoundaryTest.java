package com.proofix.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runner never depends on the agent, and the agent reaches the graph only through the
 * runner's tested queries (never Relate directly, so the runner's native check always runs).
 */
class ModuleBoundaryTest {

    private static List<String> offenders(Path root, String needle) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        try {
                            return Files.readString(p).contains(needle);
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .toList();
        }
    }

    @Test
    void theRunnerNeverMentionsTheAgent() throws IOException {
        Path runner = Path.of("..", "runner");
        assertTrue(Files.isDirectory(runner.resolve("src/main/java")), "run from agent/");
        assertEquals(List.of(), offenders(runner.resolve("src"), "com.proofix.agent"));
        assertFalse(Files.readString(runner.resolve("pom.xml")).contains("devbuddy-agent"));
    }

    @Test
    void theAgentNeverTouchesRelateDirectly() throws IOException {
        assertEquals(List.of(), offenders(Path.of("src", "main", "java"), "ai.relatedb"));
    }
}
