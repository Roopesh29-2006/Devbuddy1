package com.proofix.agent.proof;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the change between "before" and "after" touches, from {@code git diff --name-status} and the
 * last line of {@code git diff --stat}: files changed, added and deleted, lines added and removed, and
 * flags worth a look (shown in the approval question, never blocking): build files, CI files, config
 * files changed, test files deleted. Only file names (no folders, no contents) are shown.
 */
public final class ChangeChecks {
    private ChangeChecks() {}

    /** The change: counts and flags ("build files changed (pom.xml)"). */
    public record Change(int files, int added, int deleted, int linesAdded, int linesRemoved, List<String> flags) {
        public Change {
            flags = List.copyOf(flags);
        }

        /** "2 files changed (+14 -9)", plus added and deleted counts when there are any. */
        public String summary() {
            StringBuilder s = new StringBuilder().append(files).append(files == 1 ? " file" : " files").append(" changed (+")
                    .append(linesAdded).append(" -").append(linesRemoved).append(')');
            if (added > 0 || deleted > 0) {
                s.append(", ").append(added).append(" added, ").append(deleted).append(" deleted");
            }
            return s.toString();
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("filesChanged", files);
            m.put("filesAdded", added);
            m.put("filesDeleted", deleted);
            m.put("linesAdded", linesAdded);
            m.put("linesRemoved", linesRemoved);
            m.put("flags", flags);
            return m;
        }
    }

    static final int MAX_NAMES = 3;
    private static final Pattern INSERTIONS = Pattern.compile("(\\d+) insertions?\\(\\+\\)");
    private static final Pattern DELETIONS = Pattern.compile("(\\d+) deletions?\\(-\\)");

    public static Change of(String nameStatus, String stat) {
        int files = 0;
        int added = 0;
        int deleted = 0;
        TreeSet<String> build = new TreeSet<>();
        TreeSet<String> ci = new TreeSet<>();
        TreeSet<String> config = new TreeSet<>();
        TreeSet<String> testsGone = new TreeSet<>();
        for (String line : nameStatus.split("\\R")) {
            String[] parts = line.split("\t");
            if (parts.length < 2 || parts[0].isBlank()) continue;
            char kind = parts[0].charAt(0);
            String path = parts[parts.length - 1].strip().replace('\\', '/');
            files++;
            if (kind == 'A') added++;
            if (kind == 'D') deleted++;
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (isBuild(path, name)) build.add(name);
            if (isCi(path, name)) ci.add(name);
            if (isConfig(name)) config.add(name);
            if (kind == 'D' && isTest(path, name)) testsGone.add(name);
        }
        int plus = 0;
        int minus = 0;
        String[] lines = stat.strip().split("\\R");
        String last = lines.length == 0 ? "" : lines[lines.length - 1];
        Matcher i = INSERTIONS.matcher(last);
        if (i.find()) plus = Integer.parseInt(i.group(1));
        Matcher d = DELETIONS.matcher(last);
        if (d.find()) minus = Integer.parseInt(d.group(1));
        List<String> flags = new ArrayList<>();
        flag(flags, "build files changed", build);
        flag(flags, "CI files changed", ci);
        flag(flags, "config files changed", config);
        flag(flags, "test files deleted", testsGone);
        return new Change(files, added, deleted, plus, minus, flags);
    }

    private static void flag(List<String> flags, String what, TreeSet<String> names) {
        if (names.isEmpty()) return;
        List<String> shown = new ArrayList<>(names).subList(0, Math.min(MAX_NAMES, names.size()));
        String more = names.size() > MAX_NAMES ? " and " + (names.size() - MAX_NAMES) + " more" : "";
        flags.add(what + " (" + String.join(", ", shown) + more + ")");
    }

    static boolean isBuild(String path, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("pom.xml") || n.startsWith("build.gradle") || n.startsWith("settings.gradle") || n.startsWith("mvnw")
                || n.startsWith("gradlew") || path.startsWith(".mvn/") || path.contains("/.mvn/") || n.equals("gradle.properties");
    }

    static boolean isCi(String path, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return path.startsWith(".github/") || path.startsWith(".circleci/") || n.equals(".gitlab-ci.yml") || n.equals("jenkinsfile")
                || n.equals("azure-pipelines.yml") || n.equals(".travis.yml") || n.equals("bitbucket-pipelines.yml");
    }

    static boolean isConfig(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.matches("(application|bootstrap)([-.][^/]*)?\\.(ya?ml|properties)");
    }

    static boolean isTest(String path, String name) {
        return path.contains("src/test/") || name.matches(".*(Test|Tests|IT)\\.(java|kt|groovy)");
    }
}
