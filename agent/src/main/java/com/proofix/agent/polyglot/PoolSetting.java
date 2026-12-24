package com.proofix.agent.polyglot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a Python app sets the size of its database connection pool. {@code variable}: the environment variable it reads the
 * size from, or null when the number stands in the code. {@code current}: the size of the next start (null: not known).
 */
public record PoolSetting(String variable, Integer current, String file, int line, boolean mayOverflow) {

    private static final int MAX_FILES = 3000;
    private static final long MAX_BYTES = 1_000_000;
    private static final Set<String> SKIPPED = Set.of(".git", ".venv", "venv", "env", "node_modules", "__pycache__", "site-packages",
            ".tox", "tests", "test", "migrations", "build", "dist");
    /** SQLAlchemy's {@code pool_size}, Flask-SQLAlchemy's older name, and {@code max_size} of psycopg's pool. */
    private static final Pattern SIZE = Pattern.compile("(?<![\\w.])([\"']?)(pool_size|max_size|SQLALCHEMY_POOL_SIZE)\\1\\]?\\s*[:=](?!=)\\s*(.+)");
    private static final Pattern READ = Pattern.compile("(?:environ\\.get|getenv|environ\\s*\\[|env(?:\\.int)?|config)\\s*\\(?\\s*[\"']([A-Za-z_][A-Za-z0-9_]{0,80})[\"']"
            + "(?:\\s*,\\s*(?:default\\s*=\\s*)?[\"']?(\\d{1,5})[\"']?)?");
    private static final Pattern NUMBER = Pattern.compile("^(\\d{1,5})\\b(?!\\s*[*+/.-])");
    private static final Pattern NAME = Pattern.compile("^(?:int\\s*\\(\\s*)?(?:\\w+\\.)?([A-Za-z_]\\w*)\\s*(?:[),}\\]]|$)");

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("variable", variable);
        m.put("current", current);
        m.put("file", file);
        m.put("line", line);
        return m;
    }

    /** Every pool size in the app's own Python files; {@code env}: what the app's next start inherits. */
    static List<PoolSetting> find(Path repo, Path appDir, Map<String, String> env) throws IOException {
        List<PoolSetting> out = new ArrayList<>();
        int[] files = {0};
        Files.walkFileTree(repo, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                boolean skip = !dir.equals(repo) && SKIPPED.contains(dir.getFileName().toString()) || Files.exists(dir.resolve("pyvenv.cfg"));
                return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                String n = f.getFileName().toString();
                if (!a.isRegularFile() || !n.endsWith(".py") || n.startsWith("test_") || a.size() > MAX_BYTES) return FileVisitResult.CONTINUE;
                if (++files[0] > MAX_FILES) return FileVisitResult.TERMINATE;
                try {
                    String text = Files.readString(f, StandardCharsets.UTF_8);
                    for (PoolSetting s : in(text, repo.relativize(f).toString().replace('\\', '/'), v -> value(v, repo, appDir, env))) {
                        if (s.variable() == null || out.stream().noneMatch(o -> s.variable().equals(o.variable()))) out.add(s);
                    }
                } catch (IOException e) {
                    // not text: no setting
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    static List<PoolSetting> in(String text, String file, java.util.function.Function<String, Integer> valueOf) {
        List<PoolSetting> out = new ArrayList<>();
        String[] lines = text.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String code = lines[i].replaceAll("(^|\\s)#.*$", "");
            Matcher m = SIZE.matcher(code);
            while (m.find()) {
                if (m.group(2).equals("max_size") && !nearPool(lines, i)) continue;
                String value = m.group(3).strip();
                Matcher name = NAME.matcher(value);
                if (!READ.matcher(value).find() && name.find()) value = assigned(lines, name.group(1));
                // SQLAlchemy opens up to 10 more than pool_size unless max_overflow says otherwise
                boolean overflow = !m.group(2).equals("max_size") && !Pattern.compile("max_overflow[\"']?\\]?\\s*[:=]\\s*0\\b|MAX_OVERFLOW[\"']?\\]?\\s*[:=]\\s*0\\b").matcher(text).find();
                Matcher read = value == null ? null : READ.matcher(value);
                if (read != null && read.find()) {
                    Integer now = valueOf.apply(read.group(1));
                    if (now == null && read.group(2) != null) now = Integer.valueOf(read.group(2));
                    out.add(new PoolSetting(read.group(1), now, file, i + 1, overflow));
                } else if (value != null) {
                    Matcher number = NUMBER.matcher(value);
                    if (number.find()) out.add(new PoolSetting(null, Integer.valueOf(number.group(1)), file, i + 1, overflow));
                }
                break;
            }
        }
        return out;
    }

    private static boolean nearPool(String[] lines, int at) {
        for (int i = Math.max(0, at - 5); i <= at; i++) if (lines[i].toLowerCase(java.util.Locale.ROOT).contains("pool")) return true;
        return false;
    }

    /** What the same file gives {@code name}; null when that isn't seen. */
    private static String assigned(String[] lines, String name) {
        Pattern p = Pattern.compile("^\\s*(?:self\\.)?" + Pattern.quote(name) + "\\s*(?::\\s*\\w+\\s*)?=(?!=)\\s*(.+)");
        for (String l : lines) {
            Matcher m = p.matcher(l);
            if (m.find()) return m.group(1).strip();
        }
        return null;
    }

    /** The number the next start would see: DevBuddy's own environment, else the app's .env file. Only this one key is read. */
    private static Integer value(String variable, Path repo, Path appDir, Map<String, String> env) {
        String own = env.get(variable);
        if (own != null) return own.strip().matches("\\d{1,5}") ? Integer.valueOf(own.strip()) : null;
        Pattern line = Pattern.compile("^\\s*(?:export\\s+)?" + Pattern.quote(variable) + "\\s*=\\s*[\"']?(\\d{1,5})[\"']?\\s*(?:#.*)?$");
        for (Path dir : appDir.equals(repo) ? List.of(repo) : List.of(appDir, repo)) {
            Path f = dir.resolve(".env");
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    Matcher m = line.matcher(l);
                    if (m.matches()) return Integer.valueOf(m.group(1));
                }
            } catch (IOException e) {
                // the default counts
            }
        }
        return null;
    }
}
