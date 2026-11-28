package com.proofix.agent.proof;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The safe copies with a real git and a temp repository: detached, removed afterwards, the folder unchanged. */
class CopiesTest {

    @TempDir
    Path tmp;

    TempRepo repo;
    String first;
    String second;
    Git git;
    Path worktrees;

    @BeforeEach
    void setUp() throws Exception {
        repo = new TempRepo(tmp.resolve("app"));
        repo.write("app/src/Main.txt", "slow\n").write(".gitignore", "target/\n");
        first = repo.commit("first");
        second = repo.branch("fix/faster", c -> c.write("app/src/Main.txt", "fast\n"));
        worktrees = tmp.resolve("data").resolve("worktrees");
        git = new Git(repo.dir.resolve("app"), tmp.resolve("data").resolve("no-hooks"), new TreeMap<>(System.getenv()));
    }

    @Test
    void bothCopiesAreDetachedAtTheirCommitsAndGoAwayAfterwards() throws Exception {
        String headBefore = repo.head();
        String statusBefore = repo.git("status", "--porcelain");
        Map<String, String> filesBefore = repo.files();
        Copies.Plan plan = Copies.check(git, repo.dir.resolve("app"), "fix/faster");
        assertEquals(first, plan.before());
        assertEquals(second, plan.after());
        assertEquals(Path.of("app"), plan.inRepo());
        try (Copies c = Copies.create(git, plan, worktrees, "20261128-101500-abcd")) {
            assertEquals(worktrees.resolve("20261128-101500-abcd-before").resolve("app"), c.before());
            assertEquals("slow", Files.readString(c.before().resolve("src/Main.txt")).strip());
            assertEquals("fast", Files.readString(c.after().resolve("src/Main.txt")).strip());
            String list = repo.git("worktree", "list", "--porcelain");
            assertEquals(2, list.split("\ndetached", -1).length - 1, list);
            Files.writeString(c.after().resolve("build-output.txt"), "made in the copy");
        }
        assertFalse(Files.exists(worktrees.resolve("20261128-101500-abcd-before")));
        assertFalse(Files.exists(worktrees.resolve("20261128-101500-abcd-after")));
        assertFalse(repo.git("worktree", "list").contains("abcd"), "pruned");
        assertEquals(headBefore, repo.head());
        assertEquals("main", repo.git("branch", "--show-current").strip());
        assertEquals(statusBefore, repo.git("status", "--porcelain"));
        assertEquals(filesBefore, repo.files(), "no new or changed files in the person's folder");
        assertEquals(second, repo.git("rev-parse", "fix/faster").strip(), "the branch is unchanged");
    }

    @Test
    void theCopiesGoAwayWhenAStepThrows() throws Exception {
        Copies.Plan plan = Copies.check(git, repo.dir, "fix/faster");
        Copies[] made = new Copies[1];
        assertThrows(IllegalStateException.class, () -> {
            try (Copies c = Copies.create(git, plan, worktrees, "x")) {
                made[0] = c;
                throw new IllegalStateException("a step failed");
            }
        });
        assertTrue(made[0].gone());
        made[0].close(); // twice is fine
        assertEquals(Path.of(""), plan.inRepo());
        assertEquals("main", repo.git("branch", "--show-current").strip());
    }

    @Test
    void aDirtyFolderIsRefused() throws Exception {
        repo.write("app/src/Main.txt", "edited\n");
        assertEquals(Copies.DIRTY, assertThrows(Copies.Refused.class, () -> Copies.check(git, repo.dir, "fix/faster")).getMessage());
        repo.git("checkout", "--", ".");
        repo.write("notes.txt", "untracked\n");
        assertEquals(Copies.DIRTY, assertThrows(Copies.Refused.class, () -> Copies.check(git, repo.dir, "fix/faster")).getMessage());
    }

    @Test
    void unknownSameAndOddRefsAreRefused() throws Exception {
        assertEquals("DevBuddy cannot find the branch or commit \"fix/nothing\" in your repository.",
                assertThrows(Copies.Refused.class, () -> Copies.check(git, repo.dir, "fix/nothing")).getMessage());
        assertTrue(assertThrows(Copies.Refused.class, () -> Copies.check(git, repo.dir, "main")).getMessage()
                .startsWith("main is the same commit as your current code (" + first.substring(0, 7) + ")"));
        for (String odd : new String[] {"--output=x", "-p", "main..fix/faster", "a b", "fix;rm", "$(x)", ""}) {
            assertTrue(assertThrows(Copies.Refused.class, () -> Copies.check(git, repo.dir, odd)).getMessage()
                    .endsWith("does not look like a branch or commit name."), odd);
        }
        assertEquals(second, git.commit(second.substring(0, 10)), "a short commit id works");
    }

    @Test
    void aFolderOutsideARepositoryIsRefused() throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Git g = new Git(plain, tmp.resolve("no-hooks"), new TreeMap<>(System.getenv()));
        assertEquals(Copies.NOT_A_REPO, assertThrows(Copies.Refused.class, () -> Copies.check(g, plain, "main")).getMessage());
    }

    @Test
    void thePersonsHooksNeverRun() throws Exception {
        Path hook = repo.dir.resolve(".git/hooks/post-checkout");
        Path mark = tmp.resolve("hook-ran");
        Files.writeString(hook, "#!/bin/sh\necho ran > \"" + mark.toString().replace('\\', '/') + "\"\n");
        hook.toFile().setExecutable(true);
        Path probe = tmp.resolve("probe");
        repo.git("worktree", "add", "-q", "--detach", probe.toString(), "main"); // plain git: the hook runs
        repo.git("worktree", "remove", probe.toString());
        assumeTrue(Files.exists(mark), "hooks do not run on this machine at all");
        Files.delete(mark);
        try (Copies c = Copies.create(git, Copies.check(git, repo.dir, "fix/faster"), worktrees, "h")) {
            assertTrue(Files.isDirectory(c.after()));
        }
        assertFalse(Files.exists(mark), "DevBuddy's git ran no hook");
    }

    @Test
    void refNamesThatCouldBeOptionsOrRangesAreNotSafe() {
        assertTrue(Git.safeRef("fix/faster-query"));
        assertTrue(Git.safeRef("HEAD~1"));
        assertFalse(Git.safeRef("-x"));
        assertFalse(Git.safeRef("a..b"));
        assertFalse(Git.safeRef("x.lock"));
        assertFalse(Git.safeRef(null));
    }
}
