package com.proofix.agent.proof;

import com.proofix.agent.polyglot.OwnApps;
import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Whether the classes of a started copy of a Java app come from that copy. The running program is asked for its class path
 * (nothing is loaded into it and its start command stays as it is). A class belongs to the project when the copy has its
 * source file; such a class has to lie in the copy and be the same as one that was compiled there. So a jar in another
 * folder is seen, and a module that the build took from the local Maven store and packed into the copy's own jar as well.
 */
final class JavaCode {
    private JavaCode() {}

    static final String NOT_KNOWN = "DevBuddy couldn't check where this copy's classes come from, so it can't compare. "
            + "Let your start command run the app with Java on this computer, not in Docker or in a separate server, from the classes or the jar that the copy builds.";
    static final String NO_JDK = "DevBuddy couldn't check where this copy's classes come from, so it can't compare. Start DevBuddy with a JDK (21 or newer): your Java is only a JRE.";
    private static final String ANOTHER_FOLDER = "This copy is running classes from another folder, so DevBuddy can't compare. "
            + "Start the jar that each copy builds itself, with a path inside your project, for example \"java -jar target/app.jar\".";

    private static String part(String name) {
        return "This copy uses a part of your project that it didn't build itself (" + name + "), so DevBuddy can't compare. "
                + "Build all parts together from the top folder of your project, for example with \"mvnw package\", so that none comes from the local Maven store.";
    }

    /** {@code why}: null when all is the copy's own, else the reason there is no verdict; {@code from}: the class and its file (for the terminal only), or null. */
    record Seen(String why, String from) {}

    private static final Seen FINE = new Seen(null, null);
    /** Programs of other languages: a Node or Python app beside Java code is no Java app. */
    private static final Pattern OTHER_LANGUAGE = Pattern.compile("(python|node|ruby|php|dotnet|deno|bun|perl)[\\d.w]*(\\.exe)?");
    private static final Set<String> SKIPPED = Set.of(".git", "node_modules", ".venv", "venv");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)");
    private static final Pattern KOTLIN_TYPE = Pattern.compile("\\b(?:class|interface|object)\\s+(\\w+)");
    private static final Pattern PACKED = Pattern.compile("^(?:BOOT-INF/classes/|WEB-INF/classes/|META-INF/versions/\\d+/)");
    private static final Pattern PACKED_JAR = Pattern.compile("^(?:BOOT-INF|WEB-INF)/lib[^/]*/[^/]+\\.jar$");
    private static final String SOURCE_STARTER = "jdk.compiler/com.sun.tools.javac.launcher.";

    /** Looks at the program that answers at {@code port}. {@code started}: the start command's process; {@code committed}: {@link #committed}. */
    static Seen check(int port, long started, Path copy, Set<Path> committed) {
        try {
            if (sources(copy).isEmpty()) return FINE; // no Java app
            List<ProcessHandle> answer = OwnApps.answering(port);
            boolean known = !answer.isEmpty();
            if (!known) { // it can't be told who answers: everything the start command started
                answer = ProcessHandle.of(started).map(p -> Stream.concat(Stream.of(p), p.descendants()).toList()).orElse(List.of());
            }
            Set<String> java = new HashSet<>();
            for (VirtualMachineDescriptor d : VirtualMachine.list()) java.add(d.id());
            boolean fine = false;
            for (ProcessHandle p : answer) {
                String program = p.info().command().map(c -> Path.of(c).getFileName().toString().toLowerCase(Locale.ROOT)).orElse("");
                if (!java.contains(String.valueOf(p.pid())) && !program.matches("javaw?(\\.exe)?")) {
                    if (OTHER_LANGUAGE.matcher(program).matches()) return FINE;
                    continue;
                }
                Seen seen = look(properties(p.pid()), copy, committed);
                if (seen.why() == null) fine = true;
                else if (known || !seen.why().equals(NOT_KNOWN)) return seen; // else perhaps Maven or Gradle, which started the app
            }
            return fine ? FINE : new Seen(NOT_KNOWN, null);
        } catch (NoClassDefFoundError e) {
            return new Seen(NO_JDK, null);
        } catch (IOException | AttachNotSupportedException | RuntimeException | OutOfMemoryError e) {
            return new Seen(NOT_KNOWN, null);
        }
    }

    private static Properties properties(long pid) throws IOException, AttachNotSupportedException {
        VirtualMachine vm = VirtualMachine.attach(String.valueOf(pid));
        try {
            return vm.getSystemProperties();
        } finally {
            vm.detach();
        }
    }

    /** One class of the project as the app gets it: from which entry of the class path, from which jar inside that, and its content. */
    private record Found(Path entry, String inner, long content) {}

    static Seen look(Properties of, Path copy, Set<Path> committed) throws IOException {
        Path top = real(copy);
        Path at = path(of.getProperty("user.dir", ""), top);
        Set<String> own = sources(top);
        Map<String, Found> found = new TreeMap<>();
        for (Path entry : classPath(of, at == null ? top : at)) {
            if (Files.isDirectory(entry)) {
                walk(entry, f -> {
                    String name = name(entry.relativize(f).toString().replace('\\', '/'));
                    if (name != null && own.contains(outer(name)) && !found.containsKey(name)) found.put(name, new Found(entry, null, content(f)));
                });
            } else if (Files.isRegularFile(entry)) {
                jar(entry, own, found);
            }
        }
        if (found.isEmpty()) {
            String command = of.getProperty("sun.java.command", "");
            if (!command.startsWith(SOURCE_STARTER)) return new Seen(NOT_KNOWN, null);
            for (String word : command.split(" ")) { // "java src/App.java": compiled while it starts
                Path source = word.endsWith(".java") ? path(word, at) : null;
                if (source != null) return real(source).startsWith(top) ? FINE : new Seen(ANOTHER_FOLDER, source.toString());
            }
            return new Seen(NOT_KNOWN, null);
        }
        for (Map.Entry<String, Found> e : found.entrySet()) {
            Path file = e.getValue().entry();
            if (!file.startsWith(top)) return new Seen(store(file) ? part(file.getFileName().toString()) : ANOTHER_FOLDER, e.getKey() + " in " + file);
        }
        Map<String, Set<Long>> built = built(top, found.keySet(), committed);
        for (Map.Entry<String, Found> e : found.entrySet()) {
            Found f = e.getValue();
            if (!committed.contains(f.entry()) && built.getOrDefault(e.getKey(), Set.of()).contains(f.content())) continue;
            String jar = f.inner() == null ? f.entry().getFileName().toString() : f.inner();
            return new Seen(part(jar), e.getKey() + " in " + f.entry() + (f.inner() == null ? "" : ", " + f.inner()));
        }
        return FINE;
    }

    /** The class path in Java's order, with the jars that a jar's manifest names, the module path and Spring Boot's loader.path. */
    private static List<Path> classPath(Properties of, Path at) {
        Deque<Path> todo = new ArrayDeque<>();
        for (String word : of.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator))) add(todo, word, at, false);
        for (String word : of.getProperty("jdk.module.path", "").split(Pattern.quote(File.pathSeparator))) add(todo, word, at, true);
        for (String word : of.getProperty("loader.path", "").split(",")) add(todo, word, at, true);
        Set<Path> out = new LinkedHashSet<>();
        while (!todo.isEmpty()) {
            Path p = real(todo.pollFirst());
            if (!out.add(p) || !Files.isRegularFile(p)) continue;
            try (JarFile j = new JarFile(p.toFile())) {
                Manifest m = j.getManifest();
                String more = m == null ? null : m.getMainAttributes().getValue("Class-Path");
                List<Path> named = new ArrayList<>();
                if (more != null) for (String word : more.strip().split("\\s+")) if (!word.isEmpty()) {
                    URI u = p.toUri().resolve(word);
                    if ("file".equals(u.getScheme())) named.add(Path.of(u));
                }
                Collections.reverse(named);
                named.forEach(todo::addFirst);
            } catch (IOException | IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
                // not a jar, or a name that is no file: Java skips it too
            }
        }
        return List.copyOf(out);
    }

    /** {@code holdsJars}: a folder of the module path or loader.path stands for the jars in it as well. */
    private static void add(Deque<Path> to, String word, Path at, boolean holdsJars) {
        Path p = word.isBlank() ? null : path(word.strip(), at);
        if (p == null) return;
        to.addLast(p);
        if (holdsJars && Files.isDirectory(p)) jarsIn(p).forEach(to::addLast);
    }

    private static List<Path> jarsIn(Path folder) {
        try (Stream<Path> all = Files.list(folder)) {
            return all.filter(f -> f.getFileName().toString().endsWith(".jar")).sorted().map(JavaCode::real).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void jar(Path jar, Set<String> own, Map<String, Found> found) throws IOException {
        try (ZipFile z = new ZipFile(jar.toFile())) {
            List<ZipEntry> inner = new ArrayList<>();
            for (ZipEntry e : Collections.list(z.entries())) {
                if (PACKED_JAR.matcher(e.getName()).matches()) inner.add(e);
                String name = name(PACKED.matcher(e.getName()).replaceFirst(""));
                if (name != null && own.contains(outer(name))) found.putIfAbsent(name, new Found(jar, null, content(e.getSize(), e.getCrc())));
            }
            for (ZipEntry e : inner) {
                try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(z.getInputStream(e).readAllBytes()))) {
                    String file = e.getName().substring(e.getName().lastIndexOf('/') + 1);
                    for (ZipEntry n = in.getNextEntry(); n != null; n = in.getNextEntry()) {
                        String name = name(n.getName());
                        if (name == null || !own.contains(outer(name)) || found.containsKey(name)) continue;
                        found.put(name, new Found(jar, file, content(in)));
                    }
                }
            }
        }
    }

    /** What was compiled in the copy, by class name: Maven's target/classes, Gradle's build/classes and any other folder. */
    private static Map<String, Set<Long>> built(Path top, Set<String> names, Set<Path> committed) throws IOException {
        Map<String, Set<Long>> out = new HashMap<>();
        walk(top, f -> {
            if (!f.toString().endsWith(".class") || committed.contains(f)) return;
            String name = name(top.relativize(f).toString().replace('\\', '/'));
            for (int from = 0; from >= 0 && name != null; ) {
                String n = name.substring(from);
                if (names.contains(n)) {
                    out.computeIfAbsent(n, k -> new HashSet<>()).add(content(f));
                    return;
                }
                int dot = name.indexOf('.', from);
                from = dot < 0 ? -1 : dot + 1;
            }
        });
        return out;
    }

    /** The classes with a source file in the copy, by name; test code is left out, it never runs in the app. */
    static Set<String> sources(Path copy) throws IOException {
        Set<String> out = new HashSet<>();
        walk(copy, f -> {
            String file = f.getFileName().toString();
            int dot = file.lastIndexOf('.');
            String kind = dot < 0 ? "" : file.substring(dot + 1);
            if (!Set.of("java", "kt", "groovy", "scala").contains(kind) || copy.relativize(f).toString().replace('\\', '/').matches("(?:.*/)?src/(?:\\w*[tT]est\\w*|it)/.*")) return;
            String text = Files.readString(f, StandardCharsets.ISO_8859_1);
            Matcher p = PACKAGE.matcher(text);
            String in = p.find() ? p.group(1) + "." : "";
            String name = file.substring(0, dot);
            if (!name.equals("package-info") && !name.equals("module-info")) out.add(in + name);
            if (kind.equals("java")) return;
            out.add(in + Character.toUpperCase(name.charAt(0)) + name.substring(1) + "Kt");
            for (Matcher t = KOTLIN_TYPE.matcher(text); t.find(); ) out.add(in + t.group(1));
        });
        return out;
    }

    /** The jars and classes that are there before anything is built: they come from git, not from the copy's code. */
    static Set<Path> committed(Path copy) {
        Set<Path> out = new HashSet<>();
        try {
            walk(real(copy), f -> {
                if (f.toString().endsWith(".jar") || f.toString().endsWith(".war") || f.toString().endsWith(".class")) out.add(f);
            });
        } catch (IOException e) {
            // what is found counts
        }
        return out;
    }

    private interface Visit {
        void file(Path f) throws IOException;
    }

    private static void walk(Path top, Visit visit) throws IOException {
        Files.walkFileTree(top, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                return !d.equals(top) && SKIPPED.contains(d.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                if (a.isRegularFile()) visit.file(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** "com/acme/App$In.class" as "com.acme.App$In"; null for anything else. */
    private static String name(String file) {
        return file.endsWith(".class") ? file.substring(0, file.length() - 6).replace('/', '.') : null;
    }

    private static String outer(String name) {
        int dollar = name.indexOf('$', name.lastIndexOf('.') + 2);
        return dollar < 0 ? name : name.substring(0, dollar);
    }

    private static long content(long size, long crc) {
        return size << 32 | crc;
    }

    private static long content(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) {
            return content(in);
        }
    }

    private static long content(InputStream in) throws IOException {
        byte[] all = in.readAllBytes();
        CRC32 c = new CRC32();
        c.update(all);
        return content(all.length, c.getValue());
    }

    /** Maven's and Gradle's stores of downloaded and installed jars. */
    private static boolean store(Path file) {
        String f = file.toString().replace('\\', '/');
        return f.contains("/.m2/") || f.contains("/repository/") || f.contains("/.gradle/caches/");
    }

    private static Path path(String text, Path at) {
        try {
            return at == null ? Path.of(text).toAbsolutePath().normalize() : at.resolve(text).normalize();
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
}
