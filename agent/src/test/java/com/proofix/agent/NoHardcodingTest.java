package com.proofix.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No demo-specific words or numbers in the agent's own code (src/main): names come from the map
 * and the runs, numbers from the measurements. They are allowed in src/test (fixtures). The one
 * exception is the JSON-schema keyword "items" of Gemini's function declarations (the builder
 * call, the quoted key, the code tag in a comment): it is the API's word, not the demo's.
 */
class NoHardcodingTest {

    static final Pattern DEMO = Pattern.compile("(?i)\\b(checkouts?|carts?|items?|quickcart|shoppers?)\\b|/orders\\b|demo data:|(?<![0-9.])53(?![0-9])|89\\.7");
    /** Gemini's schema keyword, nothing else: .items( , "items" , \"items\" , {@code items} */
    static final Pattern SCHEMA_ITEMS = Pattern.compile("\\.items\\(|\\\\?\"items\\\\?\"|\\{@code items\\}");

    /** The checksums of the pinned tracing packages: random letters and digits. */
    static final Pattern CHECKSUM = Pattern.compile("sha512-[A-Za-z0-9+/]{86}==|--hash=sha256:[0-9a-f]{64}");

    /** The only two files where checksums are looked past; the rest of their text is checked like any other. */
    static final java.util.Set<Path> CHECKSUM_FILES = java.util.Set.of(Path.of("resources/tracing/python/requirements.txt"),
            Path.of("resources/tracing/node/package-lock.json"));

    static String withoutChecksums(Path file, String line) {
        return CHECKSUM_FILES.contains(file) ? CHECKSUM.matcher(line).replaceAll(" ") : line;
    }

    static List<String> offenders(String line) {
        List<String> found = new ArrayList<>();
        Matcher m = DEMO.matcher(SCHEMA_ITEMS.matcher(line).replaceAll(" "));
        while (m.find()) found.add(m.group());
        return found;
    }

    @Test
    void theAgentsCodeHasNoDemoWordsOrNumbers() throws IOException {
        Path main = Path.of("src/main");
        assertTrue(Files.isDirectory(main), "run from the agent module");
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = Files.walk(main)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    for (String w : offenders(withoutChecksums(main.relativize(f), lines.get(i)))) bad.add(main.relativize(f) + ":" + (i + 1) + " " + w);
                }
            }
        }
        assertEquals(List.of(), bad);
    }

    @Test
    void theCheckCatchesDemoWordsButNotTheSchemaKeyword() {
        assertEquals(List.of("checkout"), offenders("\"POST /checkout\""));
        assertEquals(List.of("Cart"), offenders("a Cart step"));
        assertEquals(List.of("item"), offenders("one call per item"));
        assertEquals(List.of("53", "89.7"), offenders("About 53 calls, 89.7% waiting"));
        assertEquals(List.of("shoppers", "QuickCart"), offenders("100 shoppers on QuickCart"));
        assertEquals(List.of(), offenders("Schema.builder().items(ref()) if (!s.has(\"items\")) {@code items}"));
        String pinned = "--hash=sha256:" + "a53b".repeat(16);
        Path pins = Path.of("resources/tracing/python/requirements.txt");
        assertEquals(List.of(), offenders(withoutChecksums(pins, pinned)));
        assertEquals(List.of("53"), offenders(withoutChecksums(pins, pinned + " 53")), "only the checksum itself");
        assertEquals(16, offenders(withoutChecksums(Path.of("java/Any.java"), pinned)).size(), "in no other file");
        assertEquals(List.of(), offenders("needs \\\"items\\\" here"));
        assertEquals(List.of(), offenders("1537 ms, 0.53 share, 153 users, CartesianProduct"));
    }
}
