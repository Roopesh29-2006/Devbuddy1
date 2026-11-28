package com.proofix.agent.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The page's server: Host and Origin checks on every request, the token on every data endpoint, only the
 * shipped files, strict headers. Requests are written by hand on a socket so the Host header can be wrong.
 */
class UiServerTest {

    UiServer ui;

    @BeforeEach
    void setUp() throws Exception {
        ui = UiServer.start(0);
        ui.endpoint("/ping", x -> UiServer.json(x, 200, java.util.Map.of("ok", true)));
    }

    @AfterEach
    void tearDown() {
        ui.close();
    }

    record Answer(int status, String head, String body) {}

    Answer raw(String method, String path, String... headers) throws Exception {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), ui.port())) {
            StringBuilder r = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            boolean host = false;
            for (String h : headers) {
                r.append(h).append("\r\n");
                if (h.toLowerCase().startsWith("host:")) host = true;
            }
            if (!host) r.append("Host: 127.0.0.1:").append(ui.port()).append("\r\n");
            r.append("Connection: close\r\nContent-Length: 0\r\n\r\n");
            OutputStream o = s.getOutputStream();
            o.write(r.toString().getBytes(StandardCharsets.US_ASCII));
            o.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            in.transferTo(all);
            String text = all.toString(StandardCharsets.UTF_8);
            int split = text.indexOf("\r\n\r\n");
            String head = split < 0 ? text : text.substring(0, split);
            String body = split < 0 ? "" : text.substring(split + 4);
            return new Answer(Integer.parseInt(head.split(" ")[1]), head, body);
        }
    }

    /** A response header's value, its name in any case (the JDK server rewrites the case). */
    static String header(Answer a, String name) {
        for (String line : a.head().split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).equalsIgnoreCase(name)) return line.substring(c + 1).strip();
        }
        return null;
    }

        String token() {
        return "X-DevBuddy-Token: " + ui.token();
    }

    @Test
    void thePageItselfNeedsOnlyTheRightHost() throws Exception {
        Answer a = raw("GET", "/");
        assertEquals(200, a.status());
        assertTrue(a.body().contains("<title>DevBuddy</title>"), a.body());
        assertEquals(UiServer.CSP, header(a, "Content-Security-Policy"));
        assertEquals("nosniff", header(a, "X-Content-Type-Options"));
        assertEquals("no-store", header(a, "Cache-Control"));
        assertEquals("no-referrer", header(a, "Referrer-Policy"));
        assertFalse(a.head().toLowerCase().contains("access-control"), "no CORS headers: " + a.head());
        assertEquals(200, raw("GET", "/app.css").status());
        assertEquals(200, raw("GET", "/", "Host: localhost:" + ui.port()).status());
    }

    @Test
    void aWrongHostIsForbiddenEverywhere() throws Exception {
        for (String host : List.of("Host: evil.example:" + ui.port(), "Host: 127.0.0.1:1", "Host: 127.0.0.1", "Host: 10.0.0.1:" + ui.port())) {
            assertEquals(403, raw("GET", "/", host).status(), host);
            assertEquals(403, raw("GET", "/ping", host, token()).status(), host);
        }
    }

    @Test
    void aForeignOriginIsForbidden() throws Exception {
        assertEquals(403, raw("GET", "/ping", token(), "Origin: http://evil.example").status());
        assertEquals(403, raw("GET", "/ping", token(), "Origin: http://127.0.0.1:1").status());
        assertEquals(403, raw("GET", "/", "Origin: null").status());
        assertEquals(200, raw("GET", "/ping", token(), "Origin: http://127.0.0.1:" + ui.port()).status());
    }

    @Test
    void dataNeedsTheTokenInTheHeader() throws Exception {
        assertEquals(403, raw("GET", "/ping").status(), "no token");
        assertEquals(403, raw("GET", "/ping", "X-DevBuddy-Token: wrong").status(), "wrong token");
        assertEquals(403, raw("GET", "/ping?token=" + ui.token()).status(), "not in the URL");
        assertEquals(403, raw("GET", "/ping", "Cookie: X-DevBuddy-Token=" + ui.token()).status(), "not as a cookie");
        Answer ok = raw("GET", "/ping", token());
        assertEquals(200, ok.status());
        assertEquals("{\"ok\":true}", ok.body());
    }

    @Test
    void onlyTheShippedFilesAreServed() throws Exception {
        for (String p : List.of("/index.html", "/ui/app.css", "/../pom.xml", "/%2e%2e/pom.xml", "/com/proofix/agent/ChatMain.class",
                "/app.css/", "/secret")) {
            assertEquals(404, raw("GET", p).status(), p);
        }
        assertEquals(405, raw("POST", "/").status());
    }

    @Test
    void theTokenIsLongAndTheLinkCarriesItInTheFragment() {
        assertTrue(UiServer.newToken().length() >= 43, "at least 256 bits, base64url");
        assertFalse(UiServer.newToken().equals(UiServer.newToken()));
        assertEquals("http://127.0.0.1:" + ui.port() + "/#" + ui.token(), ui.link().toString());
    }
}
