package com.proofix.agent.ui;

import com.proofix.agent.polyglot.PolyglotRepoService;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "10000 users" was once overlooked, and the usual small test ran without a word about the question. */
class CapacityTest {

    @Test
    void theNumberIsUnderstood() {
        assertEquals(10_000, Capacity.users("can this app checkout 10000 users? if no what is the problem"));
        assertEquals(10_000, Capacity.users("can it handle 10,000 concurrent users"));
        assertEquals(10_000, Capacity.users("10k users?"));
        assertEquals(100_000, Capacity.users("will 1,00,000 people work"));
        assertEquals(200_000, Capacity.users("2 lakh users"));
        assertEquals(1_500_000, Capacity.users("1.5 million visitors"));
        assertEquals(50, Capacity.users("test 50 users"));
        assertEquals(0, Capacity.users("is p95 under 500 ms?"));
        assertEquals(Capacity.LEVELS, UiWorkbench.extractRampFromQuestion("10000 users"));
        List<Integer> two = UiWorkbench.extractRampFromQuestion("200 users");
        assertEquals(200, two.get(two.size() - 1));
        assertEquals(List.of(), UiWorkbench.extractRampFromQuestion("check this page"));
    }

    @Test
    void theAnswerIsYesNoOrNotKnown() {
        String yes = Capacity.answer(10_000, result(level(100, 900, 80), level(200, 1500, 150)), 1000, null);
        assertTrue(yes.contains("Probably yes") && yes.contains("about 1,000 requests per second"), yes);
        String no = Capacity.answer(10_000, result(level(10, 131.4, 105), level(25, 32.5, 1035)), 1000, null);
        assertTrue(no.contains("? No") && no.contains("at most 131 requests per second") && no.contains("With 25 users at once the slowest 5% took 1,035 ms"), no);
        String open = Capacity.answer(10_000, result(level(200, 400, 600)), 1000, null);
        assertTrue(open.contains("Not known") && open.contains("the most DevBuddy sends"), open);
    }

    /** The same page answered 89 requests per second with "gradlew bootRun" and 7,931 as the built jar. */
    @Test
    void developmentModeIsNoAnswer() {
        String instead = com.proofix.agent.polyglot.DevMode.instead("C:\\x\\gradlew.bat --init-script C:\\y\\a.gradle bootRun");
        String s = Capacity.answer(10_000, result(level(50, 88.6, 743), level(100, 99.4, 1337)), 1000, instead);
        assertTrue(s.contains("Not known yet") && s.contains("development mode") && s.contains("bootJar"), s);
        for (String c : List.of("mvnw.cmd spring-boot:run", "gradlew :web:bootRun", "python manage.py runserver 8000", "python -m flask run --port 5000", "npm.cmd run dev", "npx next dev", "nodemon app.js")) {
            org.junit.jupiter.api.Assertions.assertNotNull(com.proofix.agent.polyglot.DevMode.note(c), c);
        }
        for (String c : List.of("java -jar target/app.jar", "npm start", "node app.js", "waitress-serve app:app", "gradlew run", "go run .", "C:\\dev\\app.exe", "")) {
            org.junit.jupiter.api.Assertions.assertNull(com.proofix.agent.polyglot.DevMode.note(c), c);
        }
    }

    private static PolyglotRepoService.LevelSummary level(int users, double rps, double p95) {
        return new PolyglotRepoService.LevelSummary(users, 1000, 1000, 0, 0, 0, rps, p95 / 2, p95 / 2, p95, p95, p95);
    }

    private static PolyglotRepoService.QuickCheckResult result(PolyglotRepoService.LevelSummary... levels) {
        return new PolyglotRepoService.QuickCheckResult("http://127.0.0.1:1", "GET", "/", null, Arrays.asList(levels), null, null, null, "", "", 1, 0, 1, 1, 1);
    }
}
