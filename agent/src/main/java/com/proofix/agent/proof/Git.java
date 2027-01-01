package com.proofix.agent.proof;

import com.proofix.agent.app.AppEnv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The only git commands DevBuddy runs, preset in this class: {@code rev-parse}, {@code status --porcelain},
 * {@code diff --stat}, {@code diff --name-status}, {@code worktree add --detach}, {@code worktree remove
 * --force}, {@code worktree prune}, {@code ls-files --others --ignored} and {@code for-each-ref --sort=-committerdate --format=%(HEAD) %(refname:short)
 * refs/heads} (the local branch names, for the page). Never a command that switches, resets, commits, merges or pushes, or
 * anything else that changes a branch of the person's folder. Every command runs as {@code git -C <folder> -c core.hooksPath=<an empty
 * folder of DevBuddy's> ...}, so the person's git hooks never run, with the filtered environment
 * ({@link AppEnv}: no KEY, SECRET, TOKEN or PASSWORD variables) and no prompts.
 */
public final class Git {

    /** A git command that failed; the message is safe to show (no output of git, no path). */
    public static final class GitException extends Exception {
        public GitException(String message) {
            super(message);
        }
    }

    /** A branch, tag or commit as the person (or the model) names it: no option, no range, no path tricks. */
    static final Pattern REF = Pattern.compile("[A-Za-z0-9._/@^~-]{1,200}");

    static final Duration TIMEOUT = Duration.ofSeconds(120);
    static final int MAX_OUTPUT = 1024 * 1024;

    private final Path folder;
    private final Path noHooks;
    private final Map<String, String> env;

    /** {@code noHooks}: an empty folder of DevBuddy's, used as the hooks folder (created if missing). */
    public Git(Path folder, Path noHooks, Map<String, String> inheritedEnv) {
        this.folder = folder;
        this.noHooks = noHooks;
        Map<String, String> extra = new java.util.TreeMap<>();
        extra.put("GIT_TERMINAL_PROMPT", "0");
        extra.put("GIT_OPTIONAL_LOCKS", "0"); // status must not write the index of the person's folder
        this.env = AppEnv.forApp(inheritedEnv, extra);
    }

    /** True when {@code ref} is safe to hand to git as a revision. */
    public static boolean safeRef(String ref) {
        return ref != null && REF.matcher(ref).matches() && !ref.startsWith("-") && !ref.contains("..") && !ref.endsWith(".lock");
    }

    /** The top folder of the repository, or null when the folder is not in one. */
    public Path toplevel() throws GitException {
        Result r = run(List.of("rev-parse", "--show-toplevel"));
        if (r.code() != 0 || r.out().isBlank()) return null;
        return Path.of(r.out().strip());
    }

    /** Git refuses this folder because another user of the computer owns it. Its advice names the setting in every language. */
    public boolean ownedByAnother() throws GitException {
        Result r = run(List.of("rev-parse", "--show-toplevel"));
        return r.code() != 0 && r.out().contains("safe.directory");
    }

    /** The full commit id of {@code ref}, or null when the repository has no such branch or commit. */
    public String commit(String ref) throws GitException {
        if (!safeRef(ref)) return null;
        Result r = run(List.of("rev-parse", "--verify", "--quiet", "--end-of-options", ref + "^{commit}"));
        String sha = r.out().strip();
        return r.code() == 0 && sha.matches("[0-9a-f]{40,64}") ? sha : null;
    }

    /** {@code status --porcelain}: empty when nothing is changed or untracked. */
    public String status() throws GitException {
        return ok(run(List.of("status", "--porcelain")), "status").out();
    }

    /** {@code diff --name-status a b}: one line per changed file. */
    public String nameStatus(String a, String b) throws GitException {
        return ok(run(List.of("diff", "--name-status", "--no-renames", a, b, "--")), "diff").out();
    }

    /** {@code diff --stat a b}: its last line counts the files and lines. */
    public String stat(String a, String b) throws GitException {
        return ok(run(List.of("diff", "--stat", a, b, "--")), "diff").out();
    }

    /** {@code worktree add --detach <where> <commit>}: a copy at that commit, on no branch. */
    public void addWorktree(Path where, String commit) throws GitException {
        if (!commit.matches("[0-9a-f]{40,64}")) throw new GitException("not a commit id");
        ok(run(List.of("worktree", "add", "--detach", where.toAbsolutePath().toString(), commit)), "worktree add");
    }

    /** {@code worktree remove --force <where>}; false when git could not remove it. */
    public boolean removeWorktree(Path where) {
        try {
            return run(List.of("worktree", "remove", "--force", where.toAbsolutePath().toString())).code() == 0;
        } catch (GitException e) {
            return false;
        }
    }

    /** The files and folders git ignores here ({@code ls-files --others --ignored --exclude-standard --directory}), a folder with "/" at the end. */
    public List<String> ignored() throws GitException {
        return ok(run(List.of("ls-files", "--others", "--ignored", "--exclude-standard", "--directory")), "ls-files").out().lines().toList();
    }

    /** At most this many branch names are listed (the newest). */
    static final int MAX_BRANCHES = 10;

    /**
     * The local branches, newest commit first ({@code for-each-ref --sort=-committerdate --format=%(HEAD)
     * %(refname:short) refs/heads}), without the current one (the "before" of a proof), at most
     * {@value #MAX_BRANCHES}, only names that are safe to hand to git as a ref ({@link #safeRef}); empty outside a
     * repository.
     */
    public List<String> branches() throws GitException {
        Result r = run(List.of("for-each-ref", "--sort=-committerdate", "--format=%(HEAD) %(refname:short)", "refs/heads"));
        List<String> out = new ArrayList<>();
        if (r.code() != 0) return out;
        for (String line : r.out().split("\\R")) {
            if (line.length() < 3 || line.charAt(0) == '*') continue; // "* name": the current branch
            String b = line.substring(2).strip();
            if (safeRef(b) && out.size() < MAX_BRANCHES) out.add(b);
        }
        return out;
    }

    /** {@code worktree prune}: forgets copies whose folder is gone. */
    public void prune() {
        try {
            run(List.of("worktree", "prune"));
        } catch (GitException e) {
            // nothing to do: a later prune cleans up
        }
    }

    record Result(int code, String out) {}

    private static Result ok(Result r, String what) throws GitException {
        if (r.code() != 0) throw new GitException("git " + what + " failed (exit " + r.code() + ")");
        return r;
    }

    private Result run(List<String> args) throws GitException {
        try {
            Files.createDirectories(noHooks);
        } catch (IOException e) {
            throw new GitException("DevBuddy could not prepare its git settings");
        }
        List<String> words = new ArrayList<>(List.of("git", "-C", folder.toAbsolutePath().toString(), "-c",
                "core.hooksPath=" + noHooks.toAbsolutePath(), "-c", "core.quotePath=false"));
        words.addAll(args);
        ProcessBuilder b = new ProcessBuilder(words);
        b.environment().clear();
        b.environment().putAll(env);
        b.redirectErrorStream(true);
        Process p;
        try {
            p = b.start();
        } catch (IOException e) {
            throw new GitException("git could not be run (is it installed?)");
        }
        try {
            p.getOutputStream().close();
            byte[] out = read(p.getInputStream());
            if (!p.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new GitException("git did not finish in " + TIMEOUT.toSeconds() + " s");
            }
            return new Result(p.exitValue(), new String(out, StandardCharsets.UTF_8));
        } catch (IOException e) {
            p.destroyForcibly();
            throw new GitException("git's answer could not be read");
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new GitException("interrupted");
        }
    }

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() < MAX_OUTPUT) out.write(buf, 0, Math.min(n, MAX_OUTPUT - out.size()));
        }
        return out.toByteArray();
    }
}
