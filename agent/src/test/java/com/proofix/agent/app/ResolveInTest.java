package com.proofix.agent.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The program a start command means: the app's own file first, and on Windows npm is npm.cmd. */
class ResolveInTest {

    @TempDir
    Path dir;

    private Path file(String name) throws Exception {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        return Files.writeString(p, "");
    }

    @Test
    void aBareNameIsTheScriptOnThePathUnlessAnExeComesFirst() throws Exception {
        assumeTrue(java.io.File.separatorChar == '\\');
        Path npm = file("tools/npm.cmd");
        file("tools/npm");
        file("exe/both.exe");
        file("tools/both.cmd");
        String path = "relative;;" + dir.resolve("exe") + ";\"" + dir.resolve("tools") + "\"";
        assertEquals(List.of(npm.toString(), "start"), CommandWords.withScript(List.of("npm", "start"), path));
        List<String> both = List.of("both", "x");
        assertSame(both, CommandWords.withScript(both, path));
        List<String> unknown = List.of("nothing-here");
        assertSame(unknown, CommandWords.withScript(unknown, path));
        List<String> named = List.of("npm.cmd");
        assertSame(named, CommandWords.withScript(named, path));
    }

    @Test
    void theAppsOwnWrapperComesFirst() throws Exception {
        Path plain = file("app/wrap");
        Path script = file("app/wrap.cmd");
        boolean windows = java.io.File.separatorChar == '\\';
        assertEquals(List.of((windows ? script : plain).toString(), "run"), CommandWords.resolveIn(List.of("./wrap", "run"), dir.resolve("app")));
    }
}
