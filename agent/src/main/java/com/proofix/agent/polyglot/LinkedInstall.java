package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * An app installed as a link to the person's folder ("pip install -e", "uv sync"): its Python would load the person's
 * code in a copy too, and a fix would be judged by code that never ran. The copy's own folders are therefore put first
 * on Python's path, and Python itself is asked where it finds the code before anything is measured.
 *
 * @param roots the linked folders, inside the repository ("src", or "" for the repository itself); empty: no link
 */
record LinkedInstall(List<Path> roots, Path top, Path environment, String python) {

    private static final String LINK = "your app is installed in its Python environment as a link to your folder (pip install -e), and ";
    private static final String ADVICE = ". Run \"pip uninstall\" for it, or use an environment without it";
    /** 'package': 'folder' and ('package', 'folder'), as setuptools and hatch write them. */
    private static final Pattern MAPPED = Pattern.compile("(['\"])([\\w.]+)\\1\\s*[:,]\\s*(['\"])((?:(?!\\3).)+)\\3");
    private static final long MAX_FILE = 1_000_000;
    /** Prints every module of the linked folders that Python would still load from the person's folder. */
    private static final String ASK = """
            import importlib.util, os, sys
            sys.path[0] = os.getcwd()
            top, env = [os.path.normcase(os.path.realpath(p)) + os.sep for p in sys.argv[1:3]]
            for root in sys.argv[3:]:
                for n in sorted(os.listdir(root)):
                    full = os.path.join(root, n)
                    name = n[:-3] if n.endswith(".py") else n if os.path.isfile(os.path.join(full, "__init__.py")) else ""
                    if not name.isidentifier() or name in ("setup", "conftest"):
                        continue
                    try:
                        found = importlib.util.find_spec(name)
                    except Exception:
                        found = None
                    at = os.path.normcase(os.path.realpath(found.origin)) if found and found.origin else ""
                    if at.startswith(top) and not at.startswith(env):
                        print("mine " + name)
            print("asked")
            """;

    /** The links to {@code top} in the environment of {@code python}; refused when one can't be followed. */
    static LinkedInstall find(String python, Path top) throws RepoProof.Refused {
        LinkedInstall none = new LinkedInstall(List.of(), top, null, python);
        Path exe;
        try {
            exe = Path.of(python);
        } catch (InvalidPathException e) {
            return none;
        }
        if (!exe.isAbsolute() || exe.getParent() == null || exe.getParent().getParent() == null) return none;
        Path env = exe.getParent().getParent();
        if (!Files.exists(env.resolve("pyvenv.cfg"))) return none;
        Set<Path> found = new LinkedHashSet<>();
        boolean[] unknown = {false};
        try {
            Files.walkFileTree(env, Set.of(), 5, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    String n = f.getFileName().toString();
                    boolean lines = n.endsWith(".pth") || n.endsWith(".egg-link");
                    boolean code = n.endsWith(".py") && (n.startsWith("__editable__") || n.startsWith("_editable_impl_"));
                    if ((lines || code) && a.size() < MAX_FILE && !read(Files.readString(f, StandardCharsets.ISO_8859_1), code, top, env, found)) unknown[0] = true;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            unknown[0] = true;
        }
        if (unknown[0]) throw new RepoProof.Refused(LINK + "DevBuddy can't follow that link, so the copies would run your folder's code instead of the fix" + ADVICE);
        String program = exe.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (!found.isEmpty() && !program.startsWith("python")) { // "flask", "myapp": the Python next to it
            Path beside = exe.resolveSibling(program.endsWith(".exe") ? "python.exe" : "python");
            if (!Files.exists(beside)) throw new RepoProof.Refused(LINK + "DevBuddy found no Python in " + exe.getParent() + ADVICE);
            return new LinkedInstall(List.copyOf(found), top, env, beside.toString());
        }
        return new LinkedInstall(List.copyOf(found), top, env, python);
    }

    /** Adds the folders one file links to; false when it names the person's folder in a way DevBuddy doesn't know. */
    private static boolean read(String text, boolean code, Path top, Path env, Set<Path> found) {
        boolean known = true;
        if (!code) {
            for (String line : text.split("\\R")) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                if (l.startsWith("import ") || l.startsWith("import\t")) {
                    known &= !plain(l).contains(plain(top.toString()) + "/");
                    continue;
                }
                Path p = path(l);
                if (p != null && inside(p, top, env)) found.add(top.relativize(p));
            }
            return known;
        }
        int links = 0;
        Matcher m = MAPPED.matcher(text);
        while (m.find()) {
            Path p = path(m.group(4).replace("\\\\", "\\"));
            if (p == null || !inside(p, top, env)) continue;
            links++;
            Path root = root(m.group(2), p);
            if (root == null || !root.startsWith(top)) known = false;
            else found.add(top.relativize(root));
        }
        return known && (links > 0 || !plain(text).contains(plain(top.toString()) + "/"));
    }

    /** The folder that has to be on the path for {@code name} to be found at {@code p}; null when the names don't match. */
    private static Path root(String name, Path p) {
        Path at = p.getFileName().toString().equals("__init__.py") ? p.getParent() : p;
        String[] parts = name.split("\\.");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (at == null || at.getFileName() == null) return null;
            String file = at.getFileName().toString();
            if (!file.equals(parts[i]) && !(i == parts.length - 1 && file.equals(parts[i] + ".py"))) return null;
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

    private static boolean inside(Path p, Path top, Path env) {
        return p.startsWith(top) && !p.startsWith(env);
    }

    private static String plain(String path) {
        return path.replace('\\', '/').replaceAll("/+", "/").toLowerCase(java.util.Locale.ROOT);
    }

    /** The environment with the copy's folders first on Python's path; nothing changes when there is no link. */
    Map<String, String> env(Path copy, Map<String, String> inherited) {
        if (roots.isEmpty()) return inherited;
        Map<String, String> out = AppEnv.forApp(inherited, Map.of());
        out.put("PYTHONPATH", first(copy) + (blank(out.get("PYTHONPATH")) ? "" : File.pathSeparator + out.get("PYTHONPATH")));
        return out;
    }

    /** The copy's folders as one path; "" when there is no link. */
    String first(Path copy) {
        return String.join(File.pathSeparator, roots.stream().map(r -> copy.resolve(r).normalize().toString()).toList());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** Asks Python where it finds the linked code when it works in {@code copy}; refused unless all of it is the copy's. */
    void check(Path copy, Path dir, Map<String, String> inherited) throws RepoProof.Refused {
        if (roots.isEmpty()) return;
        List<String> args = new ArrayList<>(List.of(top.toString(), environment.toString()));
        for (Path r : roots) {
            if (!Files.isDirectory(copy.resolve(r))) throw new RepoProof.Refused(LINK + "the linked folder (" + r + ") is not in git, so the copies don't have it" + ADVICE);
            args.add(top.resolve(r).toString());
        }
        String said;
        Path folder = null;
        try {
            folder = Files.createTempDirectory("devbuddy-linked");
            Path script = Files.writeString(folder.resolve("ask.py"), ASK);
            Path file = folder.resolve("said.txt");
            List<String> command = new ArrayList<>(List.of(python, script.toString()));
            command.addAll(args);
            ProcessBuilder b = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(file.toFile());
            b.environment().clear();
            b.environment().putAll(env(copy, inherited));
            b.environment().put("PYTHONDONTWRITEBYTECODE", "1");
            Process p = b.start();
            p.getOutputStream().close();
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly().waitFor();
            said = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            said = "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            said = "";
        } finally {
            try {
                if (folder != null) {
                    Files.deleteIfExists(folder.resolve("ask.py"));
                    Files.deleteIfExists(folder.resolve("said.txt"));
                    Files.deleteIfExists(folder);
                }
            } catch (IOException e) {
                // a small file with module names stays in the temporary folder
            }
        }
        List<String> lines = said.lines().map(String::strip).toList();
        if (!lines.contains("asked")) throw new RepoProof.Refused(LINK + "Python couldn't say where it finds the code in a copy" + ADVICE);
        try (Stream<String> mine = lines.stream().filter(l -> l.startsWith("mine "))) {
            List<String> names = mine.map(l -> l.substring(5)).toList();
            if (!names.isEmpty()) {
                throw new RepoProof.Refused(LINK + "a copy would still use " + String.join(", ", names.subList(0, Math.min(3, names.size()))) + " from your folder" + ADVICE);
            }
        }
    }
}
