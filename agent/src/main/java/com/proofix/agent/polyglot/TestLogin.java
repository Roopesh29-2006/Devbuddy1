package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * One test account of an app on this computer, logged in through the app's own login form.
 *
 * <p>[SEC] The password and the cookies are only in this object, never in a text, an event or a file; {@link #forget}
 * drops them. Cookies go only to the app's own address and port. The login is the only POST and is sent once.
 * A second account is a second object; a login by a pasted token would only fill what {@link #apply} adds.
 */
public final class TestLogin {

    public static final String WRONG = "The app didn't accept this email or password. Nothing was tested.";
    public static final String OTHER_SITE = "This app logs in through another site. DevBuddy can't do that yet.";
    public static final String CAPTCHA = LoginForm.CAPTCHA;
    public static final String LOST = "The login was lost";

    private static final int HOPS = 4;
    private static final int MOST_BYTES = 2 * 1024 * 1024;
    private static final Duration ONE_PAGE = Duration.ofSeconds(10);
    private static final Duration ONE_LOGIN = Duration.ofSeconds(30);
    /** A shorter cookie value says nothing secret ("en"), and blanking it out would spoil the app's log. */
    private static final int SECRET_COOKIE = 8;

    /** One GET with the login. {@code asks}: the page still asks for a login; {@code ms}: until the whole page was here. */
    public record Look(int status, boolean asks, double ms) {
        public boolean opens() {
            return status >= 200 && status < 300 && !asks;
        }
    }

    /** The answer to the login: it only helps to choose the words when no page opens, and never proves a login. */
    private record Said(int status, String location, String text) {}

    private record Cookie(String name, String value, String path) {
        boolean goesTo(String to) {
            return to.equals(path) || to.startsWith(path.endsWith("/") ? path : path + "/");
        }
    }

    private final URI base;
    private String user;
    private String password;
    private final Map<String, Cookie> cookies = new LinkedHashMap<>();
    private final List<String> oldCookies = new ArrayList<>();
    private Pattern secrets;
    private String form;
    private String proof;

    public TestLogin(String baseUrl, String user, String password) throws AngioException {
        this.base = LoopbackGuard.check(baseUrl.replaceAll("/+$", "") + "/");
        this.user = user;
        this.password = password;
        secrets();
    }

    /**
     * Logs in, once. {@code loginPages}: where the app sent visitors who must log in, all of them read until one has a login
     * form (a page that only asks a known person for the password again has none); {@code asked}: pages that asked for a
     * login before. Null when one of them opens now, else what to tell the person. The status of the login itself proves
     * nothing: after a wrong password many apps answer 200.
     */
    public String logIn(List<String> loginPages, List<String> asked) throws InterruptedException {
        try (HttpClient http = client()) {
            Page page = null;
            for (String address : loginPages) {
                Page p = loginPage(http, address);
                if (page == null || p.form() != null || CAPTCHA.equals(p.why())) page = p;
                if (p.form() != null) break;
            }
            if (page == null || page.form() == null) return page == null ? NO_PAGE : page.why();
            URI to = page.form().action();
            form = to.getPath();
            Said said = send(to, page.at(), page.form());
            if (said == null) return "The app gave no answer to the login, and DevBuddy never sends it twice. Nothing was tested.";
            boolean known = said.status() >= 300 && said.status() < 400 && said.location() != null && !LoginGate.asksForLogin(said.status(), said.location());
            for (String one : asked) {
                Look look = look(http, one, true);
                if (look.status() == 0 || look.asks() && look.status() != 403) continue;
                Look without = look(http, one, false);
                if (!without.asks() || look.asks() && without.status() == 403) continue; // says nothing about the login
                if (look.opens()) {
                    proof = one;
                    return null;
                }
                known = true;
            }
            if (known) return "The app may have accepted the login, but no page that asked for a login opens with this account. Nothing was tested.";
            return CAPTCHA.equals(LoginForm.find(said.text(), to).why()) ? CAPTCHA : WRONG;
        } catch (IOException | IllegalArgumentException e) {
            return "DevBuddy couldn't open the login page (" + e.getClass().getSimpleName() + "). Nothing was tested.";
        }
    }

    private static final String NO_PAGE = "DevBuddy couldn't open the login page. Nothing was tested.";

    /** A login page and its form, or why there is none to use. */
    private record Page(URI at, LoginForm form, String why) {}

    private Page loginPage(HttpClient http, String address) throws IOException, InterruptedException {
        URI at = base.resolve(address.strip());
        for (int hop = 0; ; hop++) {
            if (!mine(at)) return new Page(at, null, OTHER_SITE);
            if (hop > HOPS || RealAddresses.acts(at.getPath())) return new Page(at, null, NO_PAGE);
            HttpResponse<InputStream> r = http.send(request(at, ONE_PAGE).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            learn(at, r.headers());
            String to = r.headers().firstValue("Location").orElse(null);
            String text = text(r);
            if (r.statusCode() < 300 || r.statusCode() >= 400 || to == null) {
                LoginForm.Found found = LoginForm.find(text, at);
                if (found.form() != null && !mine(found.form().action())) return new Page(at, null, OTHER_SITE);
                return new Page(at, found.form(), found.why());
            }
            at = at.resolve(to.strip());
        }
    }

    /** The only POST, on a connection of its own, so that nothing sends it a second time. Null: no answer. */
    private Said send(URI to, URI from, LoginForm f) throws InterruptedException {
        String name;
        String word;
        synchronized (this) {
            name = user;
            word = password;
        }
        if (word == null) return null;
        try (HttpClient once = client()) {
            HttpResponse<InputStream> r = once.send(request(to, ONE_LOGIN).header("Content-Type", "application/x-www-form-urlencoded").header("Referer", here(from).toString())
                    .POST(HttpRequest.BodyPublishers.ofString(f.body(name, word), StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofInputStream());
            learn(to, r.headers());
            return new Said(r.statusCode(), r.headers().firstValue("Location").orElse(null), text(r));
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether the page that proved the login still opens: else it was lost, not only refused for one page. */
    public boolean works(HttpClient http) throws InterruptedException {
        return proof != null && look(http, proof, true).opens();
    }

    public Look look(HttpClient http, String path) throws InterruptedException {
        return look(http, path, true);
    }

    private Look look(HttpClient http, String path, boolean loggedIn) throws InterruptedException {
        try {
            URI to = base.resolve(path);
            if (!mine(to)) return new Look(0, false, 0);
            HttpRequest q = loggedIn ? request(to, ONE_PAGE).GET().build() : HttpRequest.newBuilder(here(to)).timeout(ONE_PAGE).GET().build();
            long t0 = System.nanoTime();
            HttpResponse<InputStream> r = http.send(q, HttpResponse.BodyHandlers.ofInputStream());
            String text = text(r);
            double ms = Math.round((System.nanoTime() - t0) / 1e5) / 10.0;
            if (loggedIn) learn(to, r.headers());
            boolean asks = LoginGate.asksForLogin(r.statusCode(), r.headers().firstValue("Location").orElse(null), text);
            return new Look(LoginGate.heldBack(r.statusCode(), text) ? 302 : r.statusCode(), asks || r.statusCode() == 200 && text.contains("<form") && showsLogin(text, to), ms);
        } catch (IOException | IllegalArgumentException e) {
            return new Look(0, false, 0);
        }
    }

    /** The app shows its login form instead of the page, with status 200. */
    private boolean showsLogin(String html, URI at) {
        LoginForm f = LoginForm.find(html, at).form();
        return f != null && form != null && form.equals(f.action().getPath());
    }

    static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    private HttpRequest.Builder request(URI to, Duration most) {
        HttpRequest.Builder b = HttpRequest.newBuilder(here(to)).timeout(most);
        apply(b, to);
        return b;
    }

    /** The app's own address and port, whatever name of this computer is used. */
    private boolean mine(URI to) {
        if (!base.getScheme().equalsIgnoreCase(to.getScheme()) || port(to) != port(base)) return false;
        try {
            LoopbackGuard.check(to.getScheme() + "://" + to.getRawAuthority());
            return true;
        } catch (AngioException e) {
            return false;
        }
    }

    private static int port(URI u) {
        return u.getPort() >= 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    /** The same page by the name the person gave: "localhost" and "127.0.0.1" may be two different programs. */
    private URI here(URI to) {
        String path = to.getRawPath() == null || to.getRawPath().isEmpty() ? "/" : to.getRawPath();
        return URI.create(base.getScheme() + "://" + base.getRawAuthority() + path + (to.getRawQuery() == null ? "" : "?" + to.getRawQuery()));
    }

    /** Adds the login to a request to the app; a request to anywhere else stays as it is. */
    public synchronized void apply(HttpRequest.Builder b, URI to) {
        if (cookies.isEmpty() || !mine(to)) return;
        String path = to.getPath() == null || to.getPath().isEmpty() ? "/" : to.getPath();
        String all = cookies.values().stream().filter(c -> c.goesTo(path)).map(c -> c.name() + "=" + c.value()).collect(Collectors.joining("; "));
        if (!all.isEmpty()) b.setHeader("Cookie", all);
    }

    /** Keeps the cookies of an answer, as a browser does. */
    synchronized void learn(URI from, HttpHeaders headers) {
        if (password == null || !mine(from)) return;
        boolean any = false;
        for (String line : headers.allValues("Set-Cookie")) {
            String[] parts = line.split(";");
            int is = parts[0].indexOf('=');
            if (is <= 0) continue;
            String p = from.getPath() == null ? "/" : from.getPath();
            String path = p.lastIndexOf('/') <= 0 ? "/" : p.substring(0, p.lastIndexOf('/'));
            boolean gone = false;
            boolean foreign = false;
            boolean age = false;
            for (int i = 1; i < parts.length; i++) {
                String[] a = parts[i].strip().split("=", 2);
                String v = a.length < 2 ? "" : a[1].strip();
                switch (a[0].strip().toLowerCase(Locale.ROOT)) {
                    case "path" -> path = v.startsWith("/") ? v : path;
                    case "domain" -> foreign = !v.isEmpty() && !v.replaceFirst("^\\.", "").equalsIgnoreCase(base.getHost());
                    case "max-age" -> {
                        age = true;
                        gone = v.matches("0+|-\\d+");
                    }
                    case "expires" -> gone = age ? gone : past(v);
                    default -> { }
                }
            }
            if (foreign) continue;
            Cookie c = new Cookie(parts[0].substring(0, is).strip(), parts[0].substring(is + 1).strip(), path);
            Cookie old = gone ? cookies.remove(c.name() + " " + path) : cookies.put(c.name() + " " + path, c);
            if (old != null && !old.value().equals(c.value())) {
                oldCookies.add(old.value());
                if (oldCookies.size() > 50) oldCookies.remove(0);
            }
            any = true;
        }
        if (any) secrets();
    }

    private static boolean past(String date) {
        try {
            return ZonedDateTime.parse(date.replace('-', ' '), DateTimeFormatter.RFC_1123_DATE_TIME).isBefore(ZonedDateTime.now());
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private void secrets() {
        List<String> all = new ArrayList<>();
        all.add(password);
        for (Cookie c : cookies.values()) if (c.value().length() >= SECRET_COOKIE) all.add(c.value());
        for (String old : oldCookies) if (old.length() >= SECRET_COOKIE) all.add(old);
        secrets = BlankOut.of(all);
    }

    /** The text without the password and the cookies. */
    public String clean(String text) {
        Pattern p;
        synchronized (this) {
            p = secrets;
        }
        return BlankOut.clean(p, text);
    }

    /** The login can't be used any more. What must not reach the app's log stays known until {@link #forget}. */
    public synchronized void end() {
        password = null;
        user = null;
        cookies.clear();
        oldCookies.clear();
        proof = null;
    }

    public synchronized void forget() {
        end();
        secrets = null;
    }

    /** Whether an address the app sent its visitors to belongs to the app itself. */
    public static boolean own(String baseUrl, String address) {
        try {
            TestLogin l = new TestLogin(baseUrl, "", "");
            return l.mine(l.base.resolve(address.strip()));
        } catch (AngioException | IllegalArgumentException e) {
            return false;
        }
    }

    public synchronized boolean ended() {
        return password == null;
    }

    private static String text(HttpResponse<InputStream> r) throws IOException {
        try (InputStream in = r.body()) {
            String s = new String(in.readNBytes(MOST_BYTES), StandardCharsets.UTF_8);
            in.transferTo(OutputStream.nullOutputStream());
            return s;
        }
    }

    @Override
    public String toString() {
        return "TestLogin";
    }
}
