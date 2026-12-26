package com.proofix.agent.polyglot;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A small app with a login for tests. As many real ones it answers 200 to a wrong password, wants its hidden token and
 * the name of the button that was pressed, and shows a search form and a form for new accounts on the same page.
 */
public final class LoginApp implements AutoCloseable {

    public static final String USER = "ann@example.test";
    public static final String PASSWORD = "Zq7&k%4\"+ v'<9";

    public final HttpServer server;
    public final String base;
    /** "GET /orders", with " +cookie" when one came along. */
    public final List<String> seen = new CopyOnWriteArrayList<>();
    public final Set<String> cookiesGiven = ConcurrentHashMap.newKeySet();
    public final Set<String> sessions = ConcurrentHashMap.newKeySet();
    public volatile String loginAddress = "/accounts/login/";
    public volatile String formAction = "";
    public volatile String extra = "";
    /** As with Flask's debug toolbar: a redirect is held back, and the visitor gets 200 and a link. */
    public volatile boolean toolbar;
    /** Shows its login form with status 200 in place of the page, and sends nobody anywhere. */
    public volatile boolean inPlace;
    /** No page links to another one. */
    public volatile boolean noLinks;
    /** After this many pages with a login, the app forgets every login. */
    public volatile int forgetsAfter = Integer.MAX_VALUE;
    public final java.util.concurrent.atomic.AtomicInteger opened = new java.util.concurrent.atomic.AtomicInteger();

    /** Prints what it gets and gives, in every way of writing it, as a careless app does. */
    private boolean prints;

    public LoginApp() throws Exception {
        this(0);
    }

    /** As a program of its own: the port. */
    public static void main(String[] args) throws Exception {
        new LoginApp(Integer.parseInt(args[0])).prints = true;
        System.out.println("ready");
    }

    private void print(String secret) {
        if (!prints) return;
        String form = java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8);
        String html = secret.replace("&", "&amp;").replace("\"", "&quot;").replace("'", "&#x27;").replace("<", "&lt;");
        String json = secret.replace("\\", "\\\\").replace("\"", "\\\"");
        System.out.println("PRINTED plain=" + secret + " form=" + form + " percent=" + form.replace("+", "%20") + " html=" + html + " json={\"p\":\"" + json + "\"} end");
    }

    private LoginApp(int port) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::answer);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public long posts() {
        return seen.stream().filter(s -> s.startsWith("POST")).count();
    }

    private void answer(HttpExchange x) throws java.io.IOException {
        String path = x.getRequestURI().getPath();
        String cookie = x.getRequestHeaders().getFirst("Cookie");
        seen.add(x.getRequestMethod() + " " + path + (cookie == null ? "" : " +cookie"));
        String session = cookie == null ? "" : cookie.replaceFirst("^.*?\\bsid=([^;]*).*$", "$1");
        boolean in = sessions.contains(session);
        if (path.equals("/accounts/login/") || inPlace && x.getRequestMethod().equals("POST")) {
            login(x, cookie);
        } else if (path.equals("/") || path.equals("/about")) {
            send(x, 200, noLinks ? "hello" : "<a href='/orders/A7/'>your last order</a>");
        } else if (path.equals("/reauth")) {
            send(x, 200, "<form method=post><input type=password name=again><button>Go on</button></form>");
        } else if (path.equals("/logout")) {
            sessions.clear();
            send(x, 200, "bye");
        } else if (path.equals("/staff") && in && toolbar) {
            send(x, 200, "<title>Redirect intercepted</title><a href=\"/about\">go on</a>");
        } else if (path.equals("/staff") && in) {
            send(x, 403, "not for you");
        } else if (!in && inPlace) {
            login(x, cookie);
        } else if (!in && toolbar) {
            send(x, 200, "<title>Redirect intercepted</title><a href=\"" + loginAddress + "?next=" + path + "\">go on</a>");
        } else if (!in) {
            x.getResponseHeaders().add("Location", loginAddress + (loginAddress.contains("?") ? "&" : "?") + "next=" + path);
            send(x, 302, "");
        } else {
            if (opened.incrementAndGet() >= forgetsAfter) sessions.clear();
            send(x, path.startsWith("/orders/") && !path.equals("/orders/A7/") ? 404 : 200, "<h1>" + path + "</h1>" + (noLinks ? "" : "<a href='/orders/A7/'>one order</a>"));
        }
    }

    private void login(HttpExchange x, String cookie) throws java.io.IOException {
        if (x.getRequestMethod().equals("GET")) {
            String csrf = "csrf-" + UUID.randomUUID();
            cookiesGiven.add(csrf);
            print(csrf);
            x.getResponseHeaders().add("Set-Cookie", "csrftoken=" + csrf + "; Path=/; SameSite=Lax");
            send(x, 200, "<title>Shop - Sign in</title>" + page(csrf, ""));
            return;
        }
        Map<String, String> f = new LinkedHashMap<>();
        for (String p : new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            String[] kv = p.split("=", 2);
            f.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length < 2 ? "" : URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        print(f.getOrDefault("login-password", ""));
        String csrf = f.getOrDefault("csrfmiddlewaretoken", "none");
        if (cookie == null || !cookie.contains("csrftoken=" + csrf)) {
            send(x, 403, "CSRF verification failed");
        } else if (!f.containsKey("login_submit")) {
            send(x, 200, page(csrf, "which form was it?"));
        } else if (!USER.equals(f.get("login-username")) || !PASSWORD.equals(f.get("login-password"))) {
            send(x, 200, page(csrf, "Please enter a correct name and password"));
        } else {
            String sid = "sid-" + UUID.randomUUID();
            sessions.add(sid);
            cookiesGiven.add(sid);
            print(sid);
            try {
                Thread.sleep(150); // the line is out before DevBuddy knows the cookie
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            x.getResponseHeaders().add("Set-Cookie", "sid=" + sid + "; HttpOnly; Path=/");
            x.getResponseHeaders().add("Location", "/");
            send(x, 302, "");
        }
    }

    private String page(String csrf, String message) {
        String hidden = "<input type=hidden name=csrfmiddlewaretoken value='" + csrf + "'>";
        return "<form action=/search><input name=q></form><p>" + message + "</p>"
                + "<form method=post action='" + formAction + "'>" + hidden + "<input name=login-username><input type=password name=login-password>" + extra
                + "<button name=login_submit value='Log In'>Log In</button></form>"
                + "<form method=post>" + hidden + "<input name=registration-email><input type=password name=registration-password1><input type=password name=registration-password2>"
                + "<button name=registration_submit value=Register>Register</button></form>";
    }

    private static void send(HttpExchange x, int status, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
        x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) x.getResponseBody().write(b);
        x.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
