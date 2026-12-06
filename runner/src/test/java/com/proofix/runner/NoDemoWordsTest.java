package com.proofix.runner;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** No demo words or numbers in the runner's own code (src/main); fixtures in src/test may use them. */
class NoDemoWordsTest {

    static final Pattern DEMO = Pattern.compile(
            "(?i)\\b(checkouts?|carts?|quickcart|shoppers?)\\b|/orders\\b|demo data:|demo-start|(?<![0-9.a-f])53(?![0-9a-f])|89\\.7");

    @Test
    void theRunnersCodeHasNoDemoWords() throws IOException {
        Path main = Path.of("src/main");
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = Files.walk(main)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (DEMO.matcher(lines.get(i)).find()) bad.add(main.relativize(f) + ":" + (i + 1));
                }
            }
        }
        assertEquals(List.of(), bad);
    }
}
