package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.proof.Git;
import com.proofix.agent.proof.TempRepo;
import com.proofix.agent.ui.PageDriver;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The page's experiment and proof: "Test a fix" (/prove) runs prove_fix in code through the page's approval;
 * the proof's events (proofStart, the before and after flows, the proof card) and the experiment card;
 * /branches lists local branches with one preset git command and the proof's ref safety.
 */
class UiProofChatTest {

    @TempDir
    Path tmp;

    FakeApp fake;
    ScriptedExecutor executor;
    TempRepo repo;

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    PageDriver start(ScriptedLlm model, String... extra) throws Exception {
        repo = new TempRepo(tmp.resolve("app"));
        repo.write("src/Service.txt", "one call per record\n").write(".gitignore", "target/\n");
        repo.commit("first");
        repo.branch("fix/faster", c -> c.write("src/Service.txt", "one query\n"));
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":42}";
        ScriptedExecutor[] ex = new ScriptedExecutor[1];
        executor = new ScriptedExecutor(clock, users -> ex[0].calls() == 3
                ? ScriptedExecutor.result(1000, 0, 0, 100, 212) : ScriptedExecutor.result(1000, 0, 0, 420, 957));
        ex[0] = executor;
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.freshLevel(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        PageDriver page = new PageDriver();
        String java = ProcessHandle.current().info().command().orElse("java");
        String testCmd = "\"" + java + "\" -cp \"" + Path.of("target", "test-classes").toAbsolutePath() + "\" "
                + ProofChatTest.Tests.class.getName();
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), clock, paths, name -> model, clock::advance,
                executor, Schedulers.computation(), fake.host(new HashMap<>(System.getenv()), new ArrayList<>()), null, repo.dir,
                page.browser());
        List<String> args = new ArrayList<>(List.of("chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--target-p95-ms",
                "500", "--app-start", "run-app -PoolSize {pool_size}", "--test-cmd", testCmd, "--ui"));
        args.addAll(List.of(extra));
        return page.start(() -> ChatMain.run(args.toArray(String[]::new), env));
    }

    @Test
    void testAFixFromThePageRunsTheProofThroughThePagesApproval() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("submit_report", ProofChatTest.report(false))
                .reply("The report is above.");
        try (PageDriver page = start(model)) {
            assertEquals(List.of("fix/faster"), branches(page), "the current branch is the proof's before: not listed");
            page.ask("Can checkout handle 50 users within 500 ms?");
            page.approve(page.next("approval").get("id"), true);
            page.next("agent");
            page.idle(); // the page sends a proof only once DevBuddy is done with the question
            assertEquals(202, page.post("/prove", Map.of("ref", "fix/faster")).statusCode());
            assertEquals("Test my fix on fix/faster for POST /checkout (from the page)", page.next("user").get("text"));
            Map<String, Object> approval = page.next("approval");
            assertEquals("proof", approval.get("kind"));
            assertTrue(approval.get("question").toString().startsWith("Prove branch fix/faster against your current code ("), approval.toString());
            page.approve(approval.get("id"), true);
            Map<String, Object> start = page.next("proofStart");
            assertEquals("branch fix/faster", start.get("what"));
            assertEquals(repo.head().substring(0, 7), start.get("before"));
            Map<String, Object> beforeFlow = nextFlow(page, "before");
            assertEquals(false, beforeFlow.get("measured"), "the before copy's path from the map first");
            assertEquals(true, nextFlow(page, "before").get("measured"));
            assertEquals(false, nextFlow(page, "after").get("measured"), "the after copy's path from the map first");
            assertEquals(true, nextFlow(page, "after").get("measured"));
            Map<String, Object> proof = page.next("proof");
            assertEquals("PROVEN", proof.get("result"));
            assertEquals(957.0, proof.get("beforeP95Ms"));
            assertEquals(212.0, proof.get("afterP95Ms"));
            assertEquals(500, proof.get("targetP95Ms"));
            assertTrue(((List<?>) proof.get("lines")).contains("Your tests: 2 passed before, 2 passed after."), proof.toString());
            assertEquals("Proof (DevBuddy) - branch fix/faster: PROVEN", page.next("notice").get("text"));
            page.exitChat();
            page.drain();
        }
        assertEquals(3, executor.calls(), "the chat's step-up, then before and after");
    }

    static Map<String, Object> nextFlow(PageDriver page, String tag) throws Exception {
        while (true) {
            Map<String, Object> f = page.next("flow");
            if (tag.equals(f.get("tag"))) return f;
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> branches(PageDriver page) throws Exception {
        java.net.http.HttpResponse<String> r = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + page.link().getPort() + "/branches"))
                .header(com.proofix.agent.ui.UiServer.TOKEN_HEADER, page.link().getFragment()).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        return (List<String>) new com.fasterxml.jackson.databind.ObjectMapper().readValue(r.body(), Map.class).get("branches");
    }

    @Test
    void proveIsRefusedPlainlyWithABadRefOrBeforeAnyStepUp() throws Exception {
        try (PageDriver page = start(new ScriptedLlm())) {
            page.next("config");
            assertEquals(400, page.post("/prove", Map.of("ref", "--force")).statusCode());
            assertEquals(400, page.post("/prove", Map.of("ref", "a..b")).statusCode());
            assertEquals(400, page.post("/prove", Map.of()).statusCode());
            assertEquals(202, page.post("/prove", Map.of("ref", "fix/faster")).statusCode());
            assertEquals("Run a step-up of a page first (ask about it), or choose the page, then test a fix.", page.next("error").get("text"));
            page.exitChat();
            page.drain();
        }
        assertEquals(0, executor.calls());
    }

    @Test
    void branchesUseOnePresetCommandAndTheRefSafety() throws Exception {
        TempRepo r = new TempRepo(tmp.resolve("b"));
        List<String> commits = new ArrayList<>();
        for (int day = 1; day <= 12; day++) {
            r.write("a.txt", "day " + day + "\n");
            commits.add(r.commitAt("day " + day, String.format("2026-01-%02dT12:00:00Z", day)));
        }
        // b/NN at day NN's commit, made in name order: the newest-first order is neither the names' nor the making's
        for (int day = 1; day <= 11; day++) r.git("branch", String.format("b/%02d", day), commits.get(day - 1));
        r.git("branch", "fix#odd", commits.get(11)); // git allows it; a proof would not take it
        Git git = new Git(r.dir, tmp.resolve("hooks"), new TreeMap<>(System.getenv()));
        List<String> expected = new ArrayList<>();
        for (int day = 11; day >= 2; day--) expected.add(String.format("b/%02d", day));
        assertEquals(expected, git.branches(), "newest commit first, not main (current), not fix#odd, at most 10 (not b/01)");
        r.git("checkout", "-q", "b/05");
        assertFalse(git.branches().contains("b/05"), "whichever branch is current is left out");
        assertTrue(git.branches().contains("main"));
        assertEquals(List.of(), new Git(java.nio.file.Files.createDirectories(tmp.resolve("plain")), tmp.resolve("hooks"),
                new TreeMap<>(System.getenv())).branches(), "outside a repository: none");
    }

    @Test
    void anExperimentGivesItsCard() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("run_experiment", Map.of("page", "POST /checkout", "setting", "database connection pool size", "value", 50))
                .reply("Done.");
        try (PageDriver page = start(model)) {
            page.ask("Is it the pool?");
            page.approve(page.next("approval").get("id"), true);
            Map<String, Object> approval = page.next("approval");
            assertEquals("experiment", approval.get("kind"));
            page.approve(approval.get("id"), true);
            Map<String, Object> card = page.next("experiment");
            assertEquals(List.of("database connection pool size", 50, 10), List.of(card.get("setting"), card.get("value"), card.get("current")));
            assertTrue(card.get("summary") instanceof String s && !s.isBlank(), card.toString());
            assertTrue(card.get("classification") instanceof String, card.toString());
            assertEquals(500, card.get("targetP95Ms"));
            page.exitChat();
            page.drain();
        }
    }
}
