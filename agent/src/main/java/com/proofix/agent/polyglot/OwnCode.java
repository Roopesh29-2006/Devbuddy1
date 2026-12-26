package com.proofix.agent.polyglot;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Whether a started copy of a Python app runs the copy's own code. An app installed as a link to another folder, or a
 * PYTHONPATH, can make both copies run the same other code: the fix would be judged without ever running. So the running
 * app itself is asked for the files of its loaded modules ({@code devbuddy_code.py}): after the start, and again after
 * the page was opened, because some code is loaded only then. One start of one copy; other languages are not asked.
 */
final class OwnCode implements AutoCloseable {

    static final String OTHER_FOLDER = "This copy is running code from another folder, so DevBuddy can't compare.";
    static final String NOT_KNOWN = "DevBuddy couldn't check which folder this copy's code comes from, so it can't compare. "
            + "Start the app with its own Python and without the options -E and -I";
    static final String STARTED = "started";
    static final String OPENED = "opened";
    private static final Duration FIRST_ANSWER = Duration.ofSeconds(15);
    /** After the first answer: the time for the app's other processes. */
    private static final Duration MORE_ANSWERS = Duration.ofMillis(600);
    private static final Set<String> INSTALLED = Set.of("site-packages", "dist-packages");

    /** A module of the app that came from {@code file}, outside the copy. */
    record Stranger(String module, Path file) {}

    /** What the processes of the app said. {@code own}: some code came from the copy. */
    record Seen(boolean own, List<Stranger> strangers) {}

    private final Path boot;
    private final Path folder;
    private final Path copy;
    private final Path appDir;

    /** {@code copy}: the top of the copy; {@code appDir}: the app's folder in it. */
    OwnCode(Path data, Path copy, Path appDir) throws IOException {
        this.copy = copy;
        this.appDir = appDir;
        boot = Files.createDirectories(data.resolve("code-check").resolve("boot"));
        try (InputStream in = OwnCode.class.getResourceAsStream("/python/devbuddy_code.py")) {
            if (in == null) throw new IOException("missing from this build: devbuddy_code.py");
            Files.copy(in, boot.resolve("sitecustomize.py"), StandardCopyOption.REPLACE_EXISTING);
        }
        folder = Files.createDirectories(data.resolve("code-check").resolve("asked").resolve(UUID.randomUUID().toString()));
    }

    /** The environment of the start; {@code first}: folders that go before the app's own PYTHONPATH, or "". */
    Map<String, String> env(String first) {
        Map<String, String> out = new HashMap<>();
        out.put("DEVBUDDY_CODE_CHECK", folder.toString());
        out.put("PYTHONPATH", boot + (first.isEmpty() ? "" : File.pathSeparator + first));
        return out;
    }

    /** Asks the running app. Null: only the copy's own code; else the reason there is no verdict, and {@code details} for the page. */
    String ask(String question, java.util.function.Consumer<Stranger> details) {
        List<String> said;
        try {
            Files.writeString(folder.resolve(question), "");
            said = answers(question);
        } catch (IOException e) {
            return NOT_KNOWN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return NOT_KNOWN;
        }
        if (said.isEmpty()) return NOT_KNOWN;
        Seen seen = look(said, copy, appDir);
        if (!seen.strangers().isEmpty()) {
            details.accept(seen.strangers().get(0));
            return OTHER_FOLDER;
        }
        return seen.own() ? null : OTHER_FOLDER;
    }

    private List<String> answers(String question) throws IOException, InterruptedException {
        long end = System.nanoTime() + FIRST_ANSWER.toNanos();
        List<Path> there = List.of();
        while (true) {
            try (Stream<Path> all = Files.list(folder)) {
                List<Path> now = all.filter(f -> f.getFileName().toString().matches(question + "\\.\\d+\\.txt")).toList();
                if (now.size() > there.size()) {
                    there = now;
                    end = System.nanoTime() + MORE_ANSWERS.toNanos();
                }
            }
            if (System.nanoTime() >= end) break;
            Thread.sleep(50);
        }
        List<String> out = new ArrayList<>();
        for (Path f : there) out.add(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        return out;
    }

    /** {@code said}: one text for each process. */
    static Seen look(List<String> said, Path copy, Path appDir) {
        Path top = real(copy);
        Path app = real(appDir);
        boolean own = false;
        List<Stranger> strangers = new ArrayList<>();
        for (String text : said) {
            Path library = null;
            Set<Path> roots = new LinkedHashSet<>(List.of(top, top.resolve("src"), app, app.resolve("src")));
            Map<String, Path> outside = new HashMap<>();
            for (String line : text.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab < 0) continue;
                String name = line.substring(0, tab);
                Path file = path(line.substring(tab + 1).strip());
                if (file == null || name.equals("end") || name.equals("sitecustomize") || name.equals("usercustomize")) continue;
                if (name.equals("library")) {
                    library = real(file);
                    continue;
                }
                Path at = real(file);
                if (at.startsWith(top)) {
                    own = true;
                    Path root = root(name, at);
                    if (root != null && root.startsWith(top)) roots.add(root);
                } else {
                    outside.put(name, at);
                }
            }
            for (Map.Entry<String, Path> e : outside.entrySet()) {
                boolean installed = false;
                for (Path part : e.getValue()) installed |= INSTALLED.contains(part.toString());
                if (!installed && library != null && e.getValue().startsWith(library)) continue; // Python's own
                if (inCopy(e.getKey(), e.getValue(), roots, top)) strangers.add(new Stranger(e.getKey().replaceFirst("^__main__ ", ""), e.getValue()));
            }
        }
        strangers.sort(java.util.Comparator.comparing(Stranger::module));
        return new Seen(own, strangers);
    }

    /** True when the copy has this module too: the app should have loaded that one. */
    private static boolean inCopy(String name, Path file, Set<Path> roots, Path top) {
        Path root = root(name, file);
        if (root == null) return false;
        Path module = root.relativize(file);
        List<Path> places = new ArrayList<>(roots);
        for (int i = 0; i < root.getNameCount(); i++) places.add(top.resolve(root.subpath(i, root.getNameCount()).toString())); // the same folders in another copy of the project
        String form = module.toString().replaceFirst("([\\\\/]__init__)?\\.pyc?$", "");
        for (Path p : places) {
            if (Files.isRegularFile(p.resolve(form + ".py")) || Files.isRegularFile(p.resolve(form).resolve("__init__.py"))) return true;
        }
        return false;
    }

    /** The folder on Python's path that {@code name} was found in; null for a script or a file with another name. */
    private static Path root(String name, Path file) {
        String[] parts = name.replaceFirst("^__main__ ", "").split("\\.");
        String last = file.getFileName().toString().replaceFirst("\\.pyc?$", "");
        Path at = last.equals("__init__") ? file.getParent() : file.resolveSibling(last);
        for (int i = parts.length - 1; i >= 0; i--) {
            if (at == null || at.getFileName() == null || !at.getFileName().toString().equals(parts[i])) return null;
            at = at.getParent();
        }
        return at;
    }

    private static Path path(String text) {
        try {
            Path p = Path.of(text);
            return p.isAbsolute() ? p.normalize() : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /** Deletes the questions and answers: they hold folder names of this computer. */
    @Override
    public void close() {
        for (int i = 0; i < 20 && Files.exists(folder); i++) {
            try (Stream<Path> all = Files.walk(folder)) {
                for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
            } catch (IOException | java.io.UncheckedIOException e) { // an answer is still being written
                try {
                    Thread.sleep(50);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
