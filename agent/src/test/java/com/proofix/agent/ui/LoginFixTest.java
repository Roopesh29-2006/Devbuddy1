package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.polyglot.LoginProofTest;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.proof.TempRepo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Test a fix" with a test account through the page: the card's number of logins, and the login afterwards. */
class LoginFixTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;
    private final Events events = new Events();
    private final TelemetryCollector telemetry = new TelemetryCollector(0);
    private String question = "";
    private boolean answer = true;

    private Map<String, Object> next(UiWorkbench wb, String type, int had) throws Exception {
        long until = System.currentTimeMillis() + 150_000;
        while ((events.of(type).size() <= had || Boolean.TRUE.equals(wb.state().get("checkRunning"))) && System.currentTimeMillis() < until) Thread.sleep(30);
        assertEquals(had + 1, events.of(type).size(), type);
        return events.of(type).get(had);
    }

    @Test
    void theCardAnnouncesEveryLoginAndTheOwnAppIsLoggedInAgain() throws Exception {
        TempRepo r = LoginProofTest.repo(dir.resolve("shop"));
        int port = LoginProofTest.freePort();
        String base = "http://127.0.0.1:" + port;
        Path logins = dir.resolve("logins.txt");
        String start = "java Server.java " + port + " " + logins.toString().replace('\\', '/');
        try (UiWorkbench wb = new UiWorkbench(events, telemetry, new PolyglotRepoService(dir.resolve("data")))) {
            wb.approver(ask -> {
                question = ask.question();
                return answer;
            });
            wb.cloneAndAnalyze(r.dir.toString());
            assertEquals(true, wb.startOrAttach(false, start, base, "/health", "", false).get("ok"));
            wb.startCheckAll(JSON.valueToTree(Map.of("baseUrl", base, "levels", List.of(1))), null);
            assertEquals(true, next(wb, "sweep_done", 0).get("canLogIn"));
            wb.startLogin(JSON.valueToTree(Map.of("user", LoginProofTest.USER, "password", LoginProofTest.PASSWORD, "testAccount", true)));
            assertEquals(true, next(wb, "login_done", 0).get("ok"));
            assertEquals(1, Files.readAllLines(logins).size());

            Map<String, Object> fix = Map.of("ref", "fix/good", "method", "GET", "path", "/items/{id}", "addresses", List.of("/items/1"),
                    "levels", List.of(2), "secondsPerLevel", 2, "command", start, "baseUrl", base, "healthPath", "/health", "testCommand", "java Check.java");
            answer = false;
            wb.startProof(JSON.valueToTree(fix));
            assertEquals("NOT RUN", next(wb, "proof", 0).get("result"));
            assertEquals(true, wb.state().get("loggedIn"), "a no changes nothing");

            answer = true;
            wb.startProof(JSON.valueToTree(fix));
            Map<String, Object> proof = next(wb, "proof", 1);
            assertEquals("PROVEN", proof.get("result"), proof.toString());
            assertTrue(question.contains("at most 4 times, or 6 when the first runs leave a doubt, and once more when your own app starts again."), question);
            int copies = (Integer) proof.get("logins");
            assertTrue(copies == 4 || copies == 6, "logins " + copies);
            assertEquals(1 + copies + 1, Files.readAllLines(logins).size(), "the first login, the copies, the own app");
            assertEquals(true, wb.state().get("loggedIn"));
            assertTrue(String.valueOf(wb.generateProofCard().get("card")).contains("All users shared one test account."));

            Map<String, Object> loses = new java.util.HashMap<>(fix);
            loses.put("ref", "fix/loses");
            wb.startProof(JSON.valueToTree(loses));
            Map<String, Object> lost = next(wb, "proof", 2);
            assertEquals("NOT RUN", lost.get("result"));
            assertEquals(true, lost.get("lost"));
            assertEquals(false, wb.generateProofCard().get("ok"));
            assertEquals(false, wb.state().get("loggedIn"), "after a lost login DevBuddy doesn't try again by itself");
            assertEquals(1 + copies + 1 + 2, Files.readAllLines(logins).size());
            for (String type : List.of("notice", "repo_progress", "proof", "error")) assertFalse(events.of(type).toString().contains(LoginProofTest.PASSWORD), type);
        } finally {
            telemetry.close();
        }
    }
}
