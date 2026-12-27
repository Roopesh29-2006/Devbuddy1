package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** One GET to a page of the app on this computer, with the test login or without: what it answered, how large and how fast. */
public record PageLook(int status, boolean asksForLogin, boolean sentOn, long bytes, double ms) {

    /** No answer. */
    static final PageLook NONE = new PageLook(0, false, false, 0, 0);
    private static final Duration ONE_PAGE = Duration.ofSeconds(30);

    /** The page itself came, not a login or a way to another page. */
    public boolean works() {
        return status >= 200 && status < 300 && !asksForLogin && !sentOn;
    }

    public static HttpClient client() {
        return TestLogin.client();
    }

    /** {@code path}: an address of the app, without variable parts. */
    public static PageLook at(HttpClient http, String baseUrl, String path, TestLogin login) throws InterruptedException {
        try {
            LoopbackGuard.check(baseUrl);
            URI to = URI.create(baseUrl.replaceAll("/+$", "") + path);
            HttpRequest.Builder q = HttpRequest.newBuilder(to).timeout(ONE_PAGE).GET();
            if (login != null) login.apply(q, to);
            long begun = System.nanoTime();
            HttpResponse<InputStream> r = http.send(q.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = r.body()) {
                body = in.readAllBytes();
            }
            double ms = Math.round((System.nanoTime() - begun) / 1e5) / 10.0;
            if (login != null) login.learn(to, r.headers());
            String text = LoginGate.text(new java.io.ByteArrayInputStream(body));
            String location = r.headers().firstValue("Location").orElse(null);
            return new PageLook(r.statusCode(), LoginGate.asksForLogin(r.statusCode(), location, text, to),
                    r.statusCode() / 100 == 3 || LoginGate.heldBack(r.statusCode(), LoginGate.first(text)), body.length, ms);
        } catch (IOException | AngioException | IllegalArgumentException e) {
            return NONE;
        }
    }
}
