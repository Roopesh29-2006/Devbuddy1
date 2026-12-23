package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Pattern;

/** Recognises a page that asks for a login, so the login redirect is never timed as if it were the page. */
public final class LoginGate {
    private LoginGate() {}

    public static final String MOST = "These pages need login; login support isn't built yet.";
    public static final String ONE = "This page needs login; login support isn't built yet.";

    private static final Pattern LOGIN_PATH = Pattern.compile("(?i)(?:^|[/_.-])(?:log-?_?in|sign-?_?in|sso|oauth2?|authorize)(?:$|[/_.-])");

    /** 401, 403, or a redirect whose address is a login page. */
    public static boolean asksForLogin(int status, String location) {
        if (status == 401 || status == 403) return true;
        if (status < 300 || status >= 400 || location == null) return false;
        try {
            String path = URI.create(location.strip()).getPath();
            return path != null && LOGIN_PATH.matcher(path).find();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** More than half of the pages that got a request. */
    public static boolean most(int needLogin, int asked) {
        return needLogin * 2 > asked;
    }

    /** One GET to a page on this machine: does it ask for a login? False when it does not answer. */
    public static boolean asksForLogin(String baseUrl, String path) {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            String url = baseUrl.replaceAll("/+$", "") + PolyglotRepoService.sanitizePathParams(path);
            LoopbackGuard.check(url);
            HttpResponse<Void> r = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return asksForLogin(r.statusCode(), r.headers().firstValue("Location").orElse(null));
        } catch (IOException | AngioException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
