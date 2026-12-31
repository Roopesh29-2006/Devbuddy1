package com.proofix.agent.consistency;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The files of the copy go back to one moment; databases, git and everything outside are left alone. */
class FileResetTest {

    @TempDir
    Path dir;
    private Path root;
    private final List<Path> databases = new ArrayList<>();
    private final Set<String> changed = new TreeSet<>();
    private final Set<String> stuck = new TreeSet<>();

    @BeforeEach
    void copy() throws IOException {
        root = Files.createDirectories(dir.resolve("copy"));
        write("app.py", "code");
        write("cache/a/one", "1");
        write("cache/two", "2");
        write("uploads/keep.txt", "keep");
        write("data/app.db", "database");
        write(".git", "gitdir: elsewhere");
        databases.add(root.resolve("data/app.db"));
    }

    private void write(String name, String text) throws IOException {
        Files.createDirectories(root.resolve(name).getParent());
        Files.writeString(root.resolve(name), text);
    }

    private Map<String, String> all() throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.toList()) out.put(root.relativize(f).toString().replace('\\', '/'), Files.isDirectory(f) ? "folder" : Files.readString(f));
        }
        return out;
    }

    private FileReset take(String name, FileReset earlier) throws Exception {
        return FileReset.take(root, dir.resolve(name), () -> databases, earlier, changed, stuck);
    }

    @Test
    void newChangedAndDeletedFilesGoBackEveryTime() throws Exception {
        Map<String, String> before = all();
        try (FileReset reset = take("saved", null)) {
            for (int i = 0; i < 3; i++) {
                write("cache/a/one", "other " + i);
                write("uploads/deep/new.txt", "new");
                Files.delete(root.resolve("cache/two"));
                Files.createDirectories(root.resolve("empty/inner"));
                reset.reset();
                assertEquals(before, all(), "round " + i);
            }
            Files.delete(root.resolve("cache/a/one"));
            Files.delete(root.resolve("cache/a"));
            reset.reset();
            assertEquals(before, all(), "a folder that was deleted");
        }
        assertEquals(Set.of("cache", "cache/a", "uploads/deep"), changed);
        assertEquals(Set.of(), stuck);
        assertFalse(Files.exists(dir.resolve("saved")));
    }

    @Test
    void databasesAndGitAreLeftAlone() throws Exception {
        try (FileReset reset = take("saved", null)) {
            write("data/app.db", "changed");
            write("data/app.db-wal", "log");
            write(".git", "other");
            write("late.db", "opened after the state was saved");
            databases.add(root.resolve("late.db"));
            reset.reset();
            assertEquals("changed", all().get("data/app.db"));
            assertEquals("log", all().get("data/app.db-wal"));
            assertEquals("other", all().get(".git"));
            assertTrue(all().containsKey("late.db"));
        }
        assertEquals(Set.of(), changed);
    }

    @Test
    void aLaterStateLeavesTheFirstAloneAndCopiesOnlyWhatDiffers() throws Exception {
        Map<String, String> before = all();
        try (FileReset first = take("first", null)) {
            write("cache/two", "later");
            Map<String, String> then = all();
            try (FileReset second = take("second", first)) {
                try (Stream<Path> files = Files.walk(dir.resolve("second"))) {
                    assertEquals(1, files.filter(Files::isRegularFile).count());
                }
                write("cache/two", "last");
                write("app.py", "x");
                second.reset();
                assertEquals(then, all());
            }
            first.reset();
            assertEquals(before, all());
        }
    }

    @Test
    void whatCannotGoBackIsNamed() throws Exception {
        try (FileReset reset = take("saved", null)) {
            write("logs/app.log", "line");
            try (RandomAccessFile open = new RandomAccessFile(root.resolve("logs/app.log").toFile(), "rw")) {
                reset.reset();
                boolean there = Files.exists(root.resolve("logs/app.log")); // Windows keeps an open file, others let it go
                assertEquals(there ? Set.of("logs") : Set.of(), stuck);
                open.write(1);
            }
        }
    }
}
