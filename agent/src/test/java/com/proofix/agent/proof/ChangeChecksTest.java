package com.proofix.agent.proof;

import com.proofix.agent.FakeClock;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The checks on the change shown before a proof, the question itself, and the budget for two tests. */
class ChangeChecksTest {

    @TempDir
    Path tmp;

    @Test
    void countsAndFlagsFromARealDiff() throws Exception {
        TempRepo repo = new TempRepo(tmp.resolve("r"));
        repo.write("pom.xml", "<project/>\n").write("src/main/Service.java", "a\nb\nc\n")
                .write("src/test/ServiceTest.java", "t\n").write("src/main/resources/application.properties", "x=1\n");
        String before = repo.commit("first");
        String after = repo.branch("fix/x", c -> c.write("src/main/Service.java", "a\nB\nc\nd\n")
                .write("src/main/resources/application.properties", "x=2\n").write("pom.xml", "<project></project>\n")
                .write(".github/workflows/ci.yml", "on: push\n").write("src/main/New.java", "n\n")
                .delete("src/test/ServiceTest.java"));
        Git git = new Git(repo.dir, tmp.resolve("hooks"), new TreeMap<>(System.getenv()));
        ChangeChecks.Change c = ChangeChecks.of(git.nameStatus(before, after), git.stat(before, after));
        assertEquals(6, c.files());
        assertEquals(2, c.added());
        assertEquals(1, c.deleted());
        assertEquals(6, c.linesAdded());
        assertEquals(4, c.linesRemoved());
        assertEquals(List.of("build files changed (pom.xml)", "CI files changed (ci.yml)",
                "config files changed (application.properties)", "test files deleted (ServiceTest.java)"), c.flags());
        assertEquals("6 files changed (+6 -4), 2 added, 1 deleted", c.summary());
    }

    @Test
    void aPlainCodeChangeHasNoFlags() {
        ChangeChecks.Change c = ChangeChecks.of("M\tsrc/main/java/a/Service.java\nM\tsrc/main/java/a/Repo.java\n",
                " src/main/java/a/Repo.java    |  4 ++\n src/main/java/a/Service.java | 19 ++++----\n 2 files changed, 14 insertions(+), 9 deletions(-)\n");
        assertEquals("2 files changed (+14 -9)", c.summary());
        assertEquals(List.of(), c.flags());
        assertEquals("1 file changed (+1 -0)", ChangeChecks.of("M\tx.txt", " 1 file changed, 1 insertion(+)").summary());
    }

    @Test
    void manyNamesAreShortened() {
        ChangeChecks.Change c = ChangeChecks.of("M\ta/pom.xml\nM\tb/build.gradle.kts\nM\tmvnw\nM\tmvnw.cmd\nM\tsettings.gradle", "");
        assertEquals(List.of("build files changed (build.gradle.kts, mvnw, mvnw.cmd and 2 more)"), c.flags());
    }

    @Test
    void theQuestionSaysWhatWillHappen() {
        Approver.ProofProposal p = new Approver.ProofProposal("branch fix/faster", "abc1234", "2 files changed (+14 -9)", List.of(),
                true, "POST /orders", List.of(10, 25, 50, 100), 20, Duration.ofSeconds(204));
        assertEquals("Prove branch fix/faster against your current code (abc1234)? 2 files changed (+14 -9). DevBuddy will: run "
                + "your tests on both, restart your app on each, check POST /orders answers, and run the same test (10, 25, 50, "
                + "100 users, 20 s each) twice, about 3 min 24 s of testing plus builds and starts. Your folder is not changed. "
                + "[y/n] ", p.question());
        Approver.ProofProposal q = new Approver.ProofProposal("commit 1a2b3c4", "abc1234", "1 file changed (+1 -1)",
                List.of("config files changed (application.yml)"), false, "GET /a", List.of(5), 10, Duration.ofSeconds(23));
        assertEquals("Proving commit 1a2b3c4 against your current code (abc1234). 1 file changed (+1 -1). Note: config files "
                + "changed (application.yml). DevBuddy will: not run your tests (no --test-cmd), restart your app on each, check "
                + "GET /a answers, and run the same test (5 users, 10 s each) twice, about 23 s of testing plus builds and "
                + "starts. Your folder is not changed.", q.statement());
    }

    @Test
    void aProofNeedsTwoTestsOfTheBudget() {
        FakeClock clock = new FakeClock();
        assertNull(new Budget(clock, 3, Duration.ZERO).refusal(2, Duration.ofSeconds(204)));
        assertEquals("this needs 2 load tests but only 1 of the 5 tests per chat is left",
                new Budget(clock, 4, Duration.ZERO).refusal(2, Duration.ofSeconds(204)));
        assertEquals("the budget of 5 load tests per chat is used up", new Budget(clock, 5, Duration.ZERO).refusal(2, Duration.ofSeconds(1)));
        assertEquals("this test would take about 204 s but only 60 s of the 10-minute testing budget are left",
                new Budget(clock, 0, Duration.ofSeconds(540)).refusal(2, Duration.ofSeconds(204)));
    }
}
