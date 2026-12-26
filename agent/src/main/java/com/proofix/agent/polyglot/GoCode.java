package com.proofix.agent.polyglot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether the program of a started copy of a Go app was built from the copy's own code. A Go program holds the paths of its
 * source files (Go prints them when it crashes) and a list of its modules with the folders go.mod replaced them by. A copy's
 * folder is new for every proof, so a program with paths of that folder was built from it. The commit Go can write into a
 * program is not used: "go run" doesn't write it.
 */
final class GoCode {
    private GoCode() {}

    private static final String OTHER_FOLDER = "This copy is running code from another folder, so DevBuddy can't compare. "
            + "go.mod or go.work points to a folder outside this project. Put that code inside the project, or use a published version of it.";
    private static final byte[] END = ".go\0".getBytes(StandardCharsets.US_ASCII);
    private static final int LONGEST_PATH = 1_000;
    /** Every Go program has this file of Go itself: what stands before it is Go's own folder. */
    private static final String GO_ITSELF = "/src/runtime/proc.go";
    /** "/pkg/mod/github.com/x/y@v1.2.3/": a published version, the same for both copies. */
    private static final Pattern PUBLISHED = Pattern.compile("/[^/]+@v\\d[^/]*/");
    private static final Pattern MODULE = Pattern.compile("(?m)^module\\s+\"?([^\\s\"]+)");
    /** One line of the module list: what it is, the module or folder, its version ("(devel)" or nothing: no published one). */
    private static final Pattern LISTED = Pattern.compile("(?m)^(mod|dep|=>)\t([^\t\n]+)(?:\t([^\t\n]*))?(?:\t[^\n]*)?$");

    /** {@code why}: null when the program is the copy's own, else the reason there is no verdict; {@code from}: a file or folder of other code, or null. */
    record Seen(String why, String from) {}

    /** {@code start}: the start command to advise. */
    static Seen look(byte[] program, Path copy, String start) {
        Path top = real(copy);
        Set<String> files = files(program);
        String go = files.stream().filter(f -> absolute(f) && f.endsWith(GO_ITSELF)).map(f -> f.substring(0, f.length() - GO_ITSELF.length() + 1)).findFirst().orElse(null);
        boolean own = false;
        String other = null;
        for (String f : files) {
            if (!absolute(f) || go != null && f.startsWith(go) || PUBLISHED.matcher(f).find()) continue;
            if (inside(f, top)) own = true;
            else if (other == null) other = f;
        }
        if (!own && other == null) {
            return new Seen("DevBuddy couldn't check which code this copy was built from, so it can't compare. Use \"" + start + "\" as the start command, without -trimpath.", null);
        }
        if (!own) {
            return new Seen("This copy is running a program that wasn't built from its own code, so DevBuddy can't compare. Use \"" + start
                    + "\" as the start command, so each copy builds its own code.", other);
        }
        if (other == null) other = replaced(new String(program, StandardCharsets.ISO_8859_1), top);
        return other == null ? new Seen(null, null) : new Seen(OTHER_FOLDER, other);
    }

    /** The paths of source files: they stand one after the other, each with a zero byte at its end. */
    private static Set<String> files(byte[] b) {
        Set<String> out = new TreeSet<>();
        for (int i = 0; i + END.length <= b.length; i++) {
            if (b[i] != '.' || b[i + 1] != 'g' || b[i + 2] != 'o' || b[i + 3] != 0) continue;
            int from = i;
            while (from > 0 && b[from - 1] != 0 && i - from < LONGEST_PATH) from--;
            out.add(new String(b, from, i + 3 - from, StandardCharsets.UTF_8));
        }
        return out;
    }

    /** A module that comes from a folder outside the copy, or null. Code so small that Go copies it into its caller leaves no path, but its module is listed. */
    private static String replaced(String program, Path top) {
        Map<String, Path> modules = null;
        Path main = null;
        String module = null;
        Matcher m = LISTED.matcher(program);
        while (m.find()) {
            String what = m.group(1);
            String name = m.group(2);
            boolean published = m.group(3) != null && m.group(3).startsWith("v");
            if (what.equals("=>") && published) {
                module = null;
                continue;
            }
            if (module != null && !what.equals("=>")) return module; // no published version and no folder: a module of a go.work outside the copy
            module = null;
            if (published && !what.equals("=>")) continue;
            if (modules == null) modules = modules(top);
            if (what.equals("=>")) {
                if (absolute(name) ? !inside(name, top) : !name.startsWith(".") || main == null || !main.resolve(name).normalize().startsWith(top)) return name;
            } else if (what.equals("mod")) {
                main = modules.get(name);
            } else if (!modules.containsKey(name)) {
                module = name; // the next line may say which folder it is
            }
        }
        return module;
    }

    /** The modules in the copy with their folders. */
    private static Map<String, Path> modules(Path top) {
        Map<String, Path> out = new HashMap<>();
        try {
            Files.walkFileTree(top, Set.of(), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    String n = d.getFileName().toString();
                    return n.equals("node_modules") || n.equals(".git") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    if (f.getFileName().toString().equals("go.mod")) {
                        Matcher m = MODULE.matcher(Files.readString(f, StandardCharsets.ISO_8859_1));
                        if (m.find()) out.putIfAbsent(m.group(1), f.getParent());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // a module that isn't found counts as another folder's
        }
        return out;
    }

    private static boolean absolute(String path) {
        return path.startsWith("/") || path.matches("(?s)[A-Za-z]:[/\\\\].*");
    }

    private static boolean inside(String file, Path top) {
        try {
            return real(Path.of(file)).startsWith(top);
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /** The start command to advise: DevBuddy's own when it builds the code, for example "go run ./cmd/api". */
    static String advice(String suggested) {
        return suggested != null && suggested.startsWith("go run ") ? suggested : "go run .";
    }

    /** Looks at every program that answers for the copy; one that isn't its own is enough. */
    static Seen look(List<Path> programs, Path copy, String start) {
        Seen last = null;
        for (Path p : new LinkedHashSet<>(programs)) {
            try {
                last = look(Files.readAllBytes(p), copy, start);
            } catch (IOException | OutOfMemoryError e) {
                last = look(new byte[0], copy, start);
            }
            if (last.why() != null) return last;
        }
        return last == null ? look(new byte[0], copy, start) : last;
    }
}
