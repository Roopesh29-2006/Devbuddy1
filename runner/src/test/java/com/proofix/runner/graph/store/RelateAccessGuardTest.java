package com.proofix.runner.graph.store;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * [SEC] Only the graph.store package touches Relate, so every Relate use passes through
 * {@link RelateNative#ensureVerified()} first.
 */
class RelateAccessGuardTest {

    @Test
    void relateIsUsedOnlyInGraphStore() throws IOException {
        Path main = Path.of("src/main/java");
        Path store = main.resolve("com/proofix/runner/graph/store");
        try (Stream<Path> files = Files.walk(main)) {
            List<String> offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.startsWith(store))
                    .filter(p -> {
                        try {
                            return Files.readString(p).contains("ai.relatedb");
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .map(p -> main.relativize(p).toString().replace('\\', '/'))
                    .toList();
            assertEquals(List.of(), offenders);
        }
    }
}
