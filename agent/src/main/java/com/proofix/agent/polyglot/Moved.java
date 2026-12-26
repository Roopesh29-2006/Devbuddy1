package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Where a page sends its visitors ("/topic/7" to "/topic/7/hello"): load on the first address would only time redirects.
 * Stays in the person's app, and never goes to an address whose name says it does something.
 */
public final class Moved {
    private Moved() {}

    private static final int HOPS = 4;

    /** {@code path}: the page that answers itself, or null when nothing was followed; {@code why}: null, or why there is nothing to test. */
    public record To(String path, String why) {
        static final To NOWHERE = new To(null, null);
    }

    /** The same page with or without the "/" at its end. */
    static boolean samePage(String a, String b) {
        return a.replaceAll("/+$", "").equals(b.replaceAll("/+$", ""));
    }

    public static To follow(String baseUrl, String path) {
        return follow(baseUrl, path, null);
    }

    /** {@code login}: the test account that opens the page; null: nobody. */
    public static To follow(String baseUrl, String path, TestLogin login) {
        String first = PolyglotRepoService.sanitizePathParams(path);
        String at = first;
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            LoopbackGuard.check(baseUrl);
            URI root = URI.create(baseUrl.replaceAll("/+$", "") + "/");
            for (int hop = 0; hop <= HOPS; hop++) {
                URI here = root.resolve(at);
                HttpRequest.Builder q = HttpRequest.newBuilder(here).timeout(Duration.ofSeconds(10)).GET();
                if (login != null) login.apply(q, here);
                HttpResponse<Void> r = http.send(q.build(), HttpResponse.BodyHandlers.discarding());
                if (login != null) login.learn(here, r.headers());
                String location = r.headers().firstValue("Location").orElse(null);
                if (r.statusCode() < 300 || r.statusCode() >= 400 || location == null) return at.equals(first) ? To.NOWHERE : new To(at, null);
                if (LoginGate.asksForLogin(r.statusCode(), location)) return new To(null, LoginGate.ONE);
                URI next = here.resolve(location.strip());
                String host = next.getHost() == null ? "" : next.getHost();
                if (!sameApp(root, next)) return new To(null, "This page only sends visitors to another address (" + host + "), so there is nothing to test here.");
                String to = next.getRawPath() == null || next.getRawPath().isEmpty() ? "/" : next.getRawPath();
                if (RealAddresses.acts(to) && !samePage(to, first)) return new To(null, "This page sends visitors to " + to + ", which may change something, so DevBuddy doesn't go there.");
                if (to.equals(at)) return To.NOWHERE; // only the query differs: the address as it is
                at = to;
            }
            return new To(null, "This page keeps sending visitors on to other addresses, so there is nothing to test.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return To.NOWHERE;
        } catch (IOException | AngioException | RuntimeException e) {
            return To.NOWHERE; // the check itself says what is wrong
        }
    }

    /** The same port of this computer, whatever name it is called by. */
    private static boolean sameApp(URI root, URI next) {
        if (!"http".equalsIgnoreCase(next.getScheme()) || next.getPort() != root.getPort()) return false;
        try {
            LoopbackGuard.check("http://" + next.getRawAuthority());
            return true;
        } catch (AngioException e) {
            return false;
        }
    }
}
