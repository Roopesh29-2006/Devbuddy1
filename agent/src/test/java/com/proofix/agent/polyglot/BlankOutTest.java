package com.proofix.agent.polyglot;

import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A password leaves no trace in an app's log, however the app writes it. */
class BlankOutTest {

    static final String PASSWORD = "Zq7&k%4\"+ v'<9\\/\u00e9";

    private static void gone(String written) {
        assertEquals("a *** b", BlankOut.clean(BlankOut.of(List.of(PASSWORD)), "a " + written + " b"), written);
    }

    /** A session cookie that the app changes on its own is known by its name only. */
    @Test
    void aNewValueOfAKnownCookieIsBlankedToo() {
        Pattern p = BlankOut.named(List.of("sid", "csrftoken"));
        assertEquals("Set-Cookie: sid=***; Path=/", BlankOut.cleanNamed(p, "Set-Cookie: sid=abcdef1234567; Path=/"));
        assertEquals("{'csrftoken': '***', \"sid\": \"***\"}", BlankOut.cleanNamed(p, "{'csrftoken': 'abcdef1234567', \"sid\": \"abc.def-1234567\"}"));
        assertEquals("inside=abcdef1234567 sid=en", BlankOut.cleanNamed(p, "inside=abcdef1234567 sid=en"));
    }

    @Test
    void everyWayOfWritingIt() throws Exception {
        String form = URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
        gone(PASSWORD);
        gone(form);
        gone(form.replace("+", "%20"));
        gone(form.toLowerCase(java.util.Locale.ROOT).replace("zq7", "Zq7"));
        gone(URLEncoder.encode(form, StandardCharsets.UTF_8)); // twice
        gone(form.replace("%27", "'").replace("%2F", "/")); // Python's and JavaScript's own ways
        gone("Zq7&amp;k%4&quot;+ v&#x27;&lt;9\\/\u00e9"); // Django's
        gone("Zq7&amp;k%4&#34;+ v&#39;&lt;9\\/\u00e9"); // Flask's
        gone("Zq7&amp;amp;k%4&amp;quot;+ v&amp;#39;&amp;lt;9\\/\u00e9");
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(PASSWORD);
        gone(json.substring(1, json.length() - 1));
        gone("Zq7\\u0026k%4\\u0022+ v\\u0027\\u003C9\\\\\\/\\u00e9");
        gone("Zq7&k%4\\\\\\\"+ v'<9\\\\\\\\/\\\\u00e9"); // JSON in JSON
        gone("Zq7&k%4\"+ v\\'<9\\\\/\\xc3\\xa9"); // Python bytes
        gone("Zq7&k%4\"+ v'<9\\/\uFFFD"); // printed in another alphabet
    }

    @Test
    void nothingElseIsTouched() {
        Pattern p = BlankOut.of(List.of("secret-1"));
        assertEquals("GET /items/7 200", BlankOut.clean(p, "GET /items/7 200"));
        assertEquals("secret-2 ***", BlankOut.clean(p, "secret-2 secret-1"));
        assertNull(BlankOut.of(List.of("")));
        assertEquals("x", BlankOut.clean(null, "x"));
    }

    @Test
    void linesWaitDuringALoginAndComeCleanAndInOrder() {
        List<String> out = new ArrayList<>();
        AppLog log = new AppLog(out::add, () -> { });
        log.line("before");
        log.hold();
        log.line("cookie abcdefgh1");
        assertEquals(List.of("before"), out);
        Pattern p = BlankOut.of(List.of("abcdefgh1"));
        boolean[] ended = {false};
        log.clean(l -> BlankOut.clean(p, l), () -> ended[0] = true);
        log.go();
        log.line("again abcdefgh1");
        log.hold();
        log.line("last abcdefgh1");
        assertFalse(ended[0]);
        log.end();
        assertTrue(ended[0], "only now the secret may be forgotten");
        log.line("after");
        assertEquals(List.of("before", "cookie ***", "again ***", "last ***", "after"), out);
    }
}
