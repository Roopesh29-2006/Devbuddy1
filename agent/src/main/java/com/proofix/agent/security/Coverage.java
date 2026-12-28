package com.proofix.agent.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the dependency files whose libraries Trivy could not (fully) see. Trivy says nothing about these: without this an
 * app with no lock file, or whose Maven libraries are not on this machine, would look free of vulnerable libraries.
 */
final class Coverage {
    private Coverage() {}

    /** A library Trivy saw; {@code own}: the app itself or one of its modules, not a library. */
    record Seen(String name, String version, boolean own) {}

    /** A dependency file that was not fully checked: {@code why}, and what the person can do. */
    record Gap(String file, String why, String todo) {}

    /** A dependency file, the lock files that list its exact versions, what its text must contain to matter, and the advice. */
    private record Kind(String manifest, List<String> locks, String needs, String todo) {}

    private static final List<Kind> KINDS = List.of(
            new Kind("build.gradle", List.of("gradle.lockfile"), "dependencies", "turn on Gradle dependency locking and commit gradle.lockfile"),
            new Kind("build.gradle.kts", List.of("gradle.lockfile"), "dependencies", "turn on Gradle dependency locking and commit gradle.lockfile"),
            new Kind("pyproject.toml", List.of("poetry.lock", "uv.lock", "requirements.txt"), "dependencies", "make a lock file (poetry lock, or uv lock)"),
            new Kind("Pipfile", List.of("Pipfile.lock"), "[packages]", "run: pipenv lock"),
            new Kind("composer.json", List.of("composer.lock"), "\"require\"", "run: composer update --lock"),
            new Kind("Gemfile", List.of("Gemfile.lock"), "gem ", "run: bundle lock"),
            new Kind("Cargo.toml", List.of("Cargo.lock"), "dependencies]", "run: cargo generate-lockfile"));
    private static final List<String> NODE_LOCKS = List.of("package-lock.json", "yarn.lock", "pnpm-lock.yaml", "bun.lock");

    /** Not the app's own files: installed libraries and build output. */
    private static final Set<String> SKIPPED = Set.of(".git", "node_modules", "vendor", "target", "build", "dist", "out", ".gradle", ".venv", "venv",
            "site-packages");
    private static final long MAX_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param seen       the libraries Trivy listed, by dependency file (relative to {@code app}, with "/")
     * @param mavenCache Maven's local repository (~/.m2/repository)
     */
    static List<Gap> gaps(Path app, Map<String, List<Seen>> seen, Path mavenCache) throws ScanException {
        Set<String> own = new HashSet<>();
        for (List<Seen> l : seen.values()) for (Seen s : l) if (s.own()) own.add(s.name());
        List<Gap> out = new ArrayList<>();
        try {
            Files.walkFileTree(app, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return !dir.equals(app) && SKIPPED.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile()) {
                        Gap g = gap(app, f, attrs.size(), seen, own, mavenCache);
                        if (g != null) out.add(g);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    out.add(new Gap(relative(app, f), "it could not be read", "check its permissions"));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new ScanException("the app's folder could not be read");
        }
        out.sort(Comparator.comparing(Gap::file));
        return out;
    }

    private static Gap gap(Path app, Path f, long size, Map<String, List<Seen>> seen, Set<String> own, Path mavenCache) throws IOException {
        String name = f.getFileName().toString();
        boolean requirements = name.matches("requirements.*\\.txt");
        boolean project = name.endsWith(".csproj");
        Kind kind = KINDS.stream().filter(k -> k.manifest().equals(name)).findFirst().orElse(null);
        if (kind == null && !requirements && !project && !name.equals("package.json") && !name.equals("pom.xml")) return null;
        String file = relative(app, f);
        if (size > MAX_BYTES) return new Gap(file, "it is too large to check", "look at it by hand");
        String text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);

        if (name.equals("pom.xml")) return maven(file, text, seen.getOrDefault(file, List.of()), own, mavenCache);
        if (requirements) return python(file, name, text);
        if (name.equals("package.json")) {
            return !nodeDependencies(text) || locked(app, f, NODE_LOCKS) ? null
                    : new Gap(file, "it has no lock file, so its exact library versions are not known", "run: npm install, then scan again");
        }
        if (project) {
            return !text.contains("<PackageReference") || locked(app, f, List.of("packages.lock.json")) ? null
                    : new Gap(file, "it has no packages.lock.json, so its exact library versions are not known",
                    "run: dotnet restore --use-lock-file, then scan again");
        }
        return !text.contains(kind.needs()) || locked(app, f, kind.locks()) ? null
                : new Gap(file, "it has no lock file, so its exact library versions are not known", kind.todo() + ", then scan again");
    }

    /** Offline, Trivy follows a library's own libraries only through Maven's local repository, and leaves out what is not there. */
    private static Gap maven(String file, String text, List<Seen> seen, Set<String> own, Path mavenCache) {
        if (!text.contains("<dependency>")) return null;
        long missing = seen.stream().filter(s -> !s.own() && !own.contains(s.name()) && !cached(s, mavenCache)).count();
        if (missing == 0 && seen.stream().anyMatch(s -> !s.own())) return null;
        return new Gap(file, missing == 0 ? "none of its libraries could be read"
                : "libraries missing on this machine: " + missing + "; they and the libraries they bring in were not checked",
                "build the app once (mvnw package, or mvn package), then scan again");
    }

    private static boolean cached(Seen s, Path mavenCache) {
        String[] id = s.name().split(":");
        if (id.length != 2 || s.version().isBlank()) return false;
        try {
            return Files.isRegularFile(mavenCache.resolve(id[0].replace('.', '/')).resolve(id[1]).resolve(s.version())
                    .resolve(id[1] + "-" + s.version() + ".pom"));
        } catch (java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    private static Gap python(String file, String name, String text) {
        List<String> libraries = text.lines().map(l -> l.replaceFirst("(^|\\s)#.*", "").strip()).filter(l -> !l.isEmpty() && !l.startsWith("-")).toList();
        if (libraries.isEmpty()) return null;
        if (!name.equals("requirements.txt")) {
            return new Gap(file, "only files named requirements.txt are checked", "scan a copy named requirements.txt");
        }
        long loose = libraries.stream().filter(l -> !l.contains("==")).count();
        return loose == 0 ? null : new Gap(file, loose + " of its " + libraries.size() + " libraries have no exact version, so they were not checked",
                "pin them (pip freeze shows the versions you have), then scan again");
    }

    private static boolean nodeDependencies(String text) {
        try {
            JsonNode n = JSON.readTree(text);
            return n != null && !n.path("dependencies").isEmpty();
        } catch (IOException e) {
            return true; // not readable: say it was not checked
        }
    }

    /** One of {@code locks} is next to the file or in a folder above it, inside the app (workspaces share the top one). */
    private static boolean locked(Path app, Path f, List<String> locks) {
        for (Path d = f.getParent(); d != null && d.startsWith(app); d = d.getParent()) {
            for (String l : locks) if (Files.isRegularFile(d.resolve(l))) return true;
        }
        return false;
    }

    private static String relative(Path app, Path f) {
        return app.relativize(f).toString().replace('\\', '/');
    }
}
