package com.proofix.agent.proof;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

/** A throwaway git repository for tests: the test itself runs git here (DevBuddy never commits). */
public final class TempRepo {
    public final Path dir;

    public TempRepo(Path dir) throws IOException, InterruptedException {
        this.dir = Files.createDirectories(dir);
        git("init", "-q", "-b", "main");
    }

    private TempRepo(Path dir, boolean existing) {
        this.dir = dir;
    }

    /** A folder that already is a git working tree (for example a worktree the test made). */
    public static TempRepo existing(Path dir) {
        return new TempRepo(dir, true);
    }

    /** Runs git in the repo with a fixed author; its output. */
    public String git(String... args) throws IOException, InterruptedException {
        List<String> w = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=Test", "-c",
                "user.email=test@example.invalid", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false"));
        w.addAll(List.of(args));
        Process p = new ProcessBuilder(w).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException("git " + String.join(" ", args) + " failed: " + out);
        return out;
    }

    /** Commits everything with author and committer date {@code isoDate}; the new commit id. */
    public String commitAt(String message, String isoDate) throws IOException, InterruptedException {
        git("add", "-A");
        List<String> w = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=Test", "-c",
                "user.email=test@example.invalid", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false",
                "commit", "-q", "-m", message));
        ProcessBuilder b = new ProcessBuilder(w).redirectErrorStream(true);
        b.environment().put("GIT_AUTHOR_DATE", isoDate);
        b.environment().put("GIT_COMMITTER_DATE", isoDate);
        Process p = b.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException("git commit failed: " + out);
        return head();
    }

    public TempRepo write(String path, String text) throws IOException {
        Path f = dir.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
        return this;
    }

    public TempRepo delete(String path) throws IOException {
        Files.delete(dir.resolve(path));
        return this;
    }

    /** Commits everything; the new commit id. */
    public String commit(String message) throws IOException, InterruptedException {
        git("add", "-A");
        git("commit", "-q", "-m", message);
        return head();
    }

    public String head() throws IOException, InterruptedException {
        return git("rev-parse", "HEAD").strip();
    }

    /**
     * Makes branch {@code name} from the current commit with {@code change} applied and committed, without
     * leaving the current branch (through a temporary worktree). Its commit id.
     */
    public String branch(String name, Change change) throws Exception {
        Path side = dir.resolveSibling(dir.getFileName() + "-side-" + name.replace('/', '-'));
        git("worktree", "add", "-q", "-b", name, side.toString());
        TempRepo s = existing(side);
        change.apply(s);
        String id = s.commit("change on " + name);
        git("worktree", "remove", side.toString());
        return id;
    }

    public interface Change {
        void apply(TempRepo copy) throws Exception;
    }

    /** Every file outside .git, with its content: to show the folder is unchanged. */
    public TreeMap<String, String> files() throws IOException {
        TreeMap<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                String rel = dir.relativize(f).toString().replace('\\', '/');
                if (rel.startsWith(".git/")) continue;
                m.put(rel, Files.readString(f));
            }
        }
        return m;
    }
}
