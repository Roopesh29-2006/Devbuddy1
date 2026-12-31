package com.proofix.agent.consistency;

import com.proofix.agent.consistency.DatabaseReset.ResetFailed;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A saved state of the files in the app's safe copy: uploads, a cache in files and the like. The databases are left to their
 * own reset. Works for an app in any language; links are never followed, so nothing outside the copy is touched.
 */
final class FileReset implements AutoCloseable {

    private record Stamp(long size, FileTime changed) {}

    private record State(Map<Path, Stamp> files, Set<Path> folders) {}

    private static final Set<String> NEVER = Set.of(".git", ".devbuddy-state");
    /** What belongs to a database file. */
    private static final List<String> ENDS = List.of("", "-wal", "-shm", "-journal");

    private final Path root;
    private final Path saved;
    private final SqlitePlace.Ask<List<Path>> databases;
    /** Where the saved content of each file is; what an earlier state has already is not copied again. */
    private final Map<Path, Path> kept = new java.util.HashMap<>();
    private final Set<Path> not = new TreeSet<>();
    private final State before;
    private final Set<String> changed;
    private final Set<String> stuck;

    private FileReset(Path root, Path saved, SqlitePlace.Ask<List<Path>> databases, FileReset earlier, Set<String> changed, Set<String> stuck) throws IOException, ResetFailed {
        this.root = root.toRealPath();
        this.saved = saved;
        this.changed = changed;
        this.stuck = stuck;
        this.databases = databases;
        this.before = look();
        for (Path f : before.files().keySet()) {
            if (earlier != null && before.files().get(f).equals(earlier.before.files().get(f))) {
                kept.put(f, earlier.kept.get(f));
                continue;
            }
            Path to = saved.resolve(f.toString());
            kept.put(f, to);
            Files.createDirectories(to.getParent());
            Files.copy(this.root.resolve(f), to, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
        }
    }

    /**
     * {@code saved}: a new folder outside {@code root}. {@code databases}: left alone, also those that the app opens later.
     * {@code earlier}: a state that is kept longer than this one, or null. {@code changed}, {@code stuck}: filled with
     * the places where files were put back, or could not be; folders only, because a file's name may be somebody's data.
     */
    static FileReset take(Path root, Path saved, SqlitePlace.Ask<List<Path>> databases, FileReset earlier, Set<String> changed, Set<String> stuck) throws ResetFailed {
        try {
            return new FileReset(root, saved, databases, earlier, changed, stuck);
        } catch (IOException e) {
            throw new ResetFailed("the files of the copy could not be saved (" + e.getClass().getSimpleName() + ")");
        }
    }

    private State look() throws IOException, ResetFailed {
        for (Path d : databases.get()) for (String end : ENDS) not.add(d.toRealPath().resolveSibling(d.toRealPath().getFileName() + end));
        State now = new State(new TreeMap<>(), new TreeSet<>());
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                if (d.equals(root)) return FileVisitResult.CONTINUE;
                if (d.getParent().equals(root) && NEVER.contains(d.getFileName().toString()) || a.isOther()) return FileVisitResult.SKIP_SUBTREE; // a junction is "other"
                now.folders().add(root.relativize(d));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                boolean git = f.getParent().equals(root) && NEVER.contains(f.getFileName().toString()); // in a worktree it is a file
                if (a.isRegularFile() && !git && !not.contains(f)) now.files().put(root.relativize(f), new Stamp(a.size(), a.lastModifiedTime()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE; // it went while we looked
            }
        });
        return now;
    }

    /** Puts back what changed, takes away what is new, and looks again. What an app keeps open may stay; it is named, not hidden. */
    void reset() throws ResetFailed {
        try {
            State now = look();
            if (now.equals(before)) return;
            for (Path f : now.files().keySet()) {
                if (before.files().containsKey(f)) continue;
                changed.add(place(f));
                quietly(() -> Files.deleteIfExists(root.resolve(f)));
            }
            List<Path> folders = new ArrayList<>(now.folders());
            Collections.reverse(folders); // the inner ones first
            for (Path d : folders) if (!before.folders().contains(d)) quietly(() -> Files.deleteIfExists(root.resolve(d)));
            for (Path d : before.folders()) if (!now.folders().contains(d)) Files.createDirectories(root.resolve(d));
            for (Map.Entry<Path, Stamp> f : before.files().entrySet()) {
                if (f.getValue().equals(now.files().get(f.getKey())) || not.contains(root.resolve(f.getKey()))) continue;
                changed.add(place(f.getKey()));
                quietly(() -> Files.copy(kept.get(f.getKey()), root.resolve(f.getKey()), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES));
            }
            State end = look();
            for (Path f : end.files().keySet()) if (!end.files().get(f).equals(before.files().get(f))) stuck.add(place(f));
            for (Path f : before.files().keySet()) if (!end.files().containsKey(f) && !not.contains(root.resolve(f))) stuck.add(place(f));
        } catch (IOException e) {
            throw new ResetFailed("the files of the copy could not be put back (" + e.getClass().getSimpleName() + ")");
        }
    }

    private interface Step {
        void go() throws IOException;
    }

    /** What didn't work is seen by looking again. */
    private static void quietly(Step s) {
        try {
            s.go();
        } catch (IOException e) {
            // see above
        }
    }

    private static String place(Path f) {
        Path folder = f.getParent();
        return folder == null ? "the top folder" : folder.subpath(0, Math.min(2, folder.getNameCount())).toString().replace('\\', '/');
    }

    @Override
    public void close() {
        if (!Files.isDirectory(saved)) return;
        quietly(() -> Files.walkFileTree(saved, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        }));
    }
}
