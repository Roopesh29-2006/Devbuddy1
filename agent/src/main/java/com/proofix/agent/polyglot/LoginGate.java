package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Recognises a page that asks for a login, so the login redirect is never timed as if it were the page. */
public final class LoginGate {
    private LoginGate() {}

    public static final String PAGE = "This page needs a login.";
    public static final String ONE = "This page needs a login. Quick Check can't use a test account yet.";

    /** "3 pages need a login." */
    public static String need(int pages) {
        return pages == 1 ? "1 page needs a login." : pages + " pages need a login.";
    }

    private static final Pattern LOGIN_PATH = Pattern.compile("(?i)(?:^|[/_.-])(?:log-?_?in|sign-?_?in|re-?_?auth(?:enticate)?|sso|oauth2?|authorize)(?:$|[/_.-])");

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

    private static final Pattern HELD_BACK = Pattern.compile("(?is)<title>\\s*(?:Redirect intercepted|Django Debug Toolbar Redirects Panel:[^<]*)</title>.*?<a\\b[^>]*\\bhref=\"([^\"]*)\"");
    private static final int BEGINNING = 8192;

    /**
     * Whether an answer asks for a login. Flask's and Django's debug toolbars can hold back a redirect: the page is then a
     * normal one (200) with a link to the address.
     */
    public static boolean asksForLogin(int status, String location, String beginning) {
        if (status == 200 && beginning != null) {
            Matcher m = HELD_BACK.matcher(beginning);
            return m.find() && asksForLogin(302, m.group(1).replace("&amp;", "&"));
        }
        return asksForLogin(status, location);
    }

    /** Whether a debug toolbar shows a link instead of the redirect the app wanted: the page itself was not opened. */
    public static boolean heldBack(int status, String beginning) {
        return status == 200 && beginning != null && HELD_BACK.matcher(beginning).find();
    }

    /** The address of the login page an answer leads to; null when it names none. */
    public static String address(int status, String location, String beginning) {
        if (status >= 300 && status < 400) return location;
        Matcher m = beginning == null ? null : HELD_BACK.matcher(beginning);
        return status == 200 && m != null && m.find() ? m.group(1).replace("&amp;", "&") : null;
    }

    /** The first part of an answer as text; the rest is read too, so its time counts. */
    public static String beginning(InputStream body) throws IOException {
        try (body) {
            String s = new String(body.readNBytes(BEGINNING), StandardCharsets.UTF_8);
            body.transferTo(OutputStream.nullOutputStream());
            return s;
        }
    }

    /** One GET to a page on this machine: does it ask for a login? False when it does not answer. */
    public static boolean asksForLogin(String baseUrl, String path) {
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            String url = baseUrl.replaceAll("/+$", "") + PolyglotRepoService.sanitizePathParams(path);
            LoopbackGuard.check(url);
            HttpResponse<InputStream> r = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            return asksForLogin(r.statusCode(), r.headers().firstValue("Location").orElse(null), beginning(r.body()));
        } catch (IOException | AngioException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
