package com.proofix.agent.polyglot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * The files an app needs that git leaves out, so a copy of a commit lacks them: {@code .env} files and SQLite databases.
 * Only their names are ever shown; their content is copied, never read into a message.
 */
final class LocalFiles {
    private LocalFiles() {}

    static final int MAX_FILES = 20;
    static final long MAX_BYTES = 500L * 1024 * 1024;
    private static final int MAX_DEPTH = 6;
    private static final Set<String> SKIPPED = Set.of(".git", ".venv", "venv", "env", "node_modules", "__pycache__", "site-packages",
            ".tox", ".mypy_cache", ".pytest_cache", "dist", "build", "target", "vendor");
    private static final byte[] SQLITE = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    /** {@code ignored}: git's list of ignored files and folders (a folder ends with "/"), relative to {@code folder}. */
    static List<String> find(Path folder, List<String> ignored) throws IOException {
        TreeSet<String> out = new TreeSet<>();
        for (String entry : ignored) {
            if (entry.isBlank()) continue;
            Path p = folder.resolve(entry).normalize();
            if (!p.startsWith(folder.normalize())) continue;
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                if (SKIPPED.contains(p.getFileName().toString()) || Files.exists(p.resolve("pyvenv.cfg"))) continue;
                Files.walkFileTree(p, Set.of(), MAX_DEPTH, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                        return SKIPPED.contains(dir.getFileName().toString()) || Files.exists(dir.resolve("pyvenv.cfg"))
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        if (a.isRegularFile() && needed(f)) out.add(relative(folder, f));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path f, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && needed(p)) {
                out.add(relative(folder, p));
            }
        }
        return new ArrayList<>(out);
    }

    private static String relative(Path folder, Path f) {
        return folder.normalize().relativize(f).toString().replace('\\', '/');
    }

    private static boolean needed(Path f) {
        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.equals(".env") || n.startsWith(".env.")) return !n.matches(".*(example|sample|template|dist)");
        if (!n.matches(".*\\.(db|db3|sqlite|sqlite3)")) return false;
        try (InputStream in = Files.newInputStream(f)) {
            return Arrays.equals(in.readNBytes(SQLITE.length), SQLITE);
        } catch (IOException e) {
            return false;
        }
    }

    static long bytes(Path folder, List<String> files) throws IOException {
        long n = 0;
        for (String f : files) n += Files.size(folder.resolve(f));
        return n;
    }

    /** Copies {@code files} (and a database's journal files) to the same places in {@code copy}; the files made. */
    static List<Path> copy(Path folder, List<String> files, Path copy) throws IOException {
        List<Path> made = new ArrayList<>();
        try {
            for (String f : files) {
                for (String end : List.of("", "-wal", "-journal")) {
                    Path from = folder.resolve(f + end);
                    Path to = copy.resolve(f + end).normalize();
                    if (!Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS) || !to.startsWith(copy.normalize()) || Files.exists(to)) continue;
                    Files.createDirectories(to.getParent());
                    made.add(to);
                    Files.copy(from, to);
                }
            }
        } catch (IOException e) {
            delete(made);
            throw e;
        }
        return made;
    }

    /** False when a file could not be deleted. */
    static boolean delete(List<Path> made) {
        boolean all = true;
        for (Path p : made) {
            for (int i = 0; ; i++) {
                try {
                    Files.deleteIfExists(p);
                    break;
                } catch (IOException e) { // Windows: a program that just ended may still hold it
                    if (i == 10) {
                        all = false;
                        break;
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException x) {
                        Thread.currentThread().interrupt();
                        i = 9;
                    }
                }
            }
        }
        return all;
    }
}
