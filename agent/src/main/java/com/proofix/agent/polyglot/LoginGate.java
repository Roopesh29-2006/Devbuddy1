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
    public static final String ONE = "This page needs a login. Press Check All Endpoints and log in with a test account first.";
    /** A page that the test account can't see although its login works. */
    public static final String NOT_ALLOWED = "This test account may not open this page.";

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
    private static final int MOST_BYTES = 2 * 1024 * 1024;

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

    private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>([^<]*)</title>");
    private static final Pattern SAYS_LOGIN = Pattern.compile("(?i)\\b(?:log|sign)[\\s_-]?(?:in|on)\\b");

    /** Whether a page is itself the login page, by its address. */
    static boolean loginPage(String path) {
        return LOGIN_PATH.matcher(path.split("[?#]", 2)[0]).find();
    }

    /**
     * An app that shows its login form in place of the page, with status 200: the title says so and the form is there. A page
     * with a small login form at its top has a title of its own.
     */
    static boolean instead(String html, URI at) {
        if (html == null || loginPage(String.valueOf(at.getPath()))) return false;
        Matcher m = TITLE.matcher(html);
        if (!m.find() || !SAYS_LOGIN.matcher(m.group(1)).find()) return false;
        LoginForm.Found f = LoginForm.find(html, at);
        return f.form() != null || LoginForm.CAPTCHA.equals(f.why());
    }

    /** As {@link #asksForLogin(int, String, String)}, with the whole {@code text} of the page {@code at}. */
    public static boolean asksForLogin(int status, String location, String text, URI at) {
        return asksForLogin(status, location, first(text)) || status == 200 && instead(text, at);
    }

    /** {@link #address(int, String, String)}, or the page itself when it shows the login form. */
    public static String address(int status, String location, String text, URI at) {
        String to = address(status, location, first(text));
        return to == null && status == 200 && instead(text, at) ? at.toString() : to;
    }

    public static String first(String text) {
        return text.substring(0, Math.min(text.length(), BEGINNING));
    }

    /** The address of the login page an answer leads to; null when it names none. */
    public static String address(int status, String location, String beginning) {
        if (status >= 300 && status < 400) return location;
        Matcher m = beginning == null ? null : HELD_BACK.matcher(beginning);
        return status == 200 && m != null && m.find() ? m.group(1).replace("&amp;", "&") : null;
    }

    /** An answer as text; what is too long is read too, so its time counts. */
    public static String text(InputStream body) throws IOException {
        try (body) {
            String s = new String(body.readNBytes(MOST_BYTES), StandardCharsets.UTF_8);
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
            return asksForLogin(r.statusCode(), r.headers().firstValue("Location").orElse(null), text(r.body()), URI.create(url));
        } catch (IOException | AngioException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
