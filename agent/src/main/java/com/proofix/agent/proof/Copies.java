package com.proofix.agent.proof;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;

/**
 * The two safe copies of a proof: git worktrees of the person's repository, created detached at
 * "before" (the person's current commit, HEAD) and "after" (the branch or commit they named), under
 * {@code <DevBuddy data folder>/worktrees/<id>-before} and {@code -after}. The person's folder and
 * branches are never changed. {@link #close()} removes both copies and prunes; it is safe to call
 * more than once and from a shutdown hook (Ctrl+C).
 *
 * <p>{@link #check} does everything that can refuse before anything is created: the folder is in a
 * git repository, it is clean ({@code status --porcelain} empty), the ref is known, and it is not the
 * current commit.
 */
public final class Copies implements AutoCloseable {

    public static final String DIRTY = "Your folder has uncommitted changes; commit or stash them first, so 'before' is exactly "
            + "what is running.";
    public static final String NOT_A_REPO = "Your folder is not in a git repository, so DevBuddy cannot make copies of a branch.";

    /** Why a proof cannot run; the message is safe to show and save. */
    public static final class Refused extends Exception {
        public Refused(String message) {
            super(message);
        }
    }

    /** What the proof compares: the two commits, and the person's folder relative to the repository's top. */
    public record Plan(String ref, String before, String after, Path top, Path inRepo) {
        public String beforeShort() {
            return before.substring(0, 7);
        }

        public String afterShort() {
            return after.substring(0, 7);
        }
    }

    /** The changed and new files; a new folder that is a Python environment (.venv) is no change of the app's code. */
    public static List<String> changed(Git git, Path top) throws Git.GitException {
        List<String> out = new ArrayList<>();
        for (String line : git.status().split("\\R")) {
            if (line.isBlank() || line.length() < 4) continue;
            String name = line.substring(3).strip();
            boolean environment = line.startsWith("??") && name.endsWith("/") && !name.startsWith("\"")
                    && Files.isRegularFile(top.resolve(name).resolve("pyvenv.cfg"));
            if (!environment) out.add(name);
        }
        return out;
    }

    /** The checks before anything is created. */
    public static Plan check(Git git, Path folder, String ref) throws Refused, Git.GitException {
        if (!Git.safeRef(ref)) throw new Refused("\"" + ref + "\" does not look like a branch or commit name.");
        Path top = git.toplevel();
        if (top == null) throw new Refused(NOT_A_REPO);
        if (!changed(git, top).isEmpty()) throw new Refused(DIRTY);
        String after = git.commit(ref);
        if (after == null) throw new Refused("DevBuddy cannot find the branch or commit \"" + ref + "\" in your repository.");
        String before = git.commit("HEAD");
        if (before == null) throw new Refused("Your repository has no commit yet.");
        if (before.equals(after)) {
            throw new Refused(ref + " is the same commit as your current code (" + before.substring(0, 7) + "); there is "
                    + "nothing to compare.");
        }
        Path inRepo;
        try {
            inRepo = top.toRealPath().relativize(folder.toRealPath());
        } catch (IOException | IllegalArgumentException e) {
            inRepo = Path.of("");
        }
        return new Plan(ref, before, after, top, inRepo);
    }

    private final Git git;
    private final Plan plan;
    private final Path beforeRoot;
    private final Path afterRoot;
    private boolean closed;

    private Copies(Git git, Plan plan, Path beforeRoot, Path afterRoot) {
        this.git = git;
        this.plan = plan;
        this.beforeRoot = beforeRoot;
        this.afterRoot = afterRoot;
    }

    /**
     * Creates both copies under {@code worktrees} ({@code <id>-before}, {@code <id>-after}). If the second
     * cannot be made, the first is removed again.
     */
    public static Copies create(Git git, Plan plan, Path worktrees, String id) throws Refused, Git.GitException {
        Path b = worktrees.resolve(id + "-before");
        Path a = worktrees.resolve(id + "-after");
        try {
            Files.createDirectories(worktrees);
        } catch (IOException e) {
            throw new Refused("DevBuddy could not create its folder for the copies.");
        }
        for (Path p : new Path[] {b, a}) {
            if (Files.exists(p)) { // a leftover from a proof that could not clean up
                git.removeWorktree(p);
                git.prune();
                if (Files.exists(p)) throw new Refused("A copy from an earlier proof is still there (worktrees/" + p.getFileName()
                        + " in the DevBuddy data folder); remove that folder and try again.");
            }
        }
        Copies c = new Copies(git, plan, b, a);
        try {
            git.addWorktree(b, plan.before());
            git.addWorktree(a, plan.after());
        } catch (Git.GitException | RuntimeException e) {
            c.close();
            throw e;
        }
        return c;
    }

    public Plan plan() {
        return plan;
    }

    /** The folder of the "before" copy that matches the person's folder (where the app and the tests run). */
    public Path before() {
        return beforeRoot.resolve(plan.inRepo());
    }

    public Path after() {
        return afterRoot.resolve(plan.inRepo());
    }

    public Path beforeRoot() {
        return beforeRoot;
    }

    public Path afterRoot() {
        return afterRoot;
    }

    /** Removes both copies (their folders go with them) and prunes. */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        git.removeWorktree(afterRoot);
        git.removeWorktree(beforeRoot);
        git.prune();
    }

    public synchronized boolean gone() {
        return !Files.exists(beforeRoot) && !Files.exists(afterRoot);
    }
}
