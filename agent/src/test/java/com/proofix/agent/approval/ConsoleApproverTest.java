package com.proofix.agent.approval;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleApproverTest {

    private static final Approver.Proposal P = new Approver.Proposal("POST /checkout", List.of(10, 25), 30, Duration.ofSeconds(76));

    private static boolean answer(String typed, ByteArrayOutputStream out) {
        return new ConsoleApprover(new BufferedReader(new StringReader(typed)),
                new PrintStream(out, true, StandardCharsets.UTF_8)).approve(P);
    }

    private static boolean answer(String typed) {
        return answer(typed, new ByteArrayOutputStream());
    }

    @Test
    void onlyAClearYesRuns() {
        assertTrue(answer("y\n"));
        assertTrue(answer(" YES \n"));
        assertFalse(answer("n\n"));
        assertFalse(answer("no\n"));
        assertFalse(answer(""), "end of input is a no");
        assertTrue(answer("maybe\ny\n"));
        assertFalse(answer("a\nb\nc\ny\n"), "three unclear answers are a no");
    }

    @Test
    void theQuestionSaysWhatAndHowLong() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        answer("maybe\nn\n", out);
        assertEquals("Run a step-up test on POST /checkout: 10, 25 users, 30 s each (about 1 min 16 s)? [y/n] "
                + "Please answer y or n: ", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void roughly() {
        assertEquals("45 s", Approver.roughly(Duration.ofSeconds(45)));
        assertEquals("2 min", Approver.roughly(Duration.ofSeconds(120)));
        assertEquals("2 min 10 s", Approver.roughly(Duration.ofSeconds(130)));
    }
}
