package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How load requests log in: none; a fixed header whose value comes from an environment variable; or one
 * login request per run (body filled from {@code ${env:NAME}} placeholders), whose cookie or token is then sent
 * with every request, and which is repeated once after the first 401.
 *
 * <p>[SEC] Values are read from the environment only when the run starts, kept in memory, and registered with
 * {@link Secrets}; they are never printed, logged or stored. Messages name environment variables, never values.
 * The login goes to the same verified target as the load.
 */
public final class RequestAuth {

    public enum TokenFrom { COOKIE, JSON, HEADER }

    /** The login request: {@code body} may hold {@code ${env:NAME}}; the token comes from {@code tokenFrom}. */
    public record LoginSpec(String method, String path, String contentType, String body, TokenFrom tokenFrom,
                            String tokenField, String sendHeader, String sendPrefix) {}

    static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]{0,127})}");
    static final Duration LOGIN_TIMEOUT = Duration.ofSeconds(30);
    static final int MAX_LOGIN_BODY = 64 * 1024;

    private final String kind;
    private final LoginSpec login;
    private final UnaryOperator<String> env;
    private final Secrets secrets;
    private final HttpClient client;
    private final VerifiedTarget target;
    private volatile String headerName;
    private volatile String headerValue;
    private int relogins;
    private int logins;

    private RequestAuth(String kind, LoginSpec login, UnaryOperator<String> env, Secrets secrets, HttpClient client,
                        VerifiedTarget target) {
        this.kind = kind;
        this.login = login;
        this.env = env;
        this.secrets = secrets;
        this.client = client;
        this.target = target;
    }

    public static RequestAuth none() {
        return new RequestAuth("none", null, null, new Secrets(), null, null);
    }

    /** {@code name: prefix + $envName}; refused when the variable is not set. */
    public static RequestAuth header(String name, String prefix, String envName, UnaryOperator<String> env, Secrets secrets)
            throws AngioException {
        String v = env.apply(envName);
        if (v == null || v.isBlank()) {
            throw new AngioException("auth: the environment variable " + envName + " is not set (it holds the header's value)");
        }
        secrets.add(v);
        RequestAuth a = new RequestAuth("header " + name, null, env, secrets, null, null);
        a.headerName = name;
        a.headerValue = (prefix == null ? "" : prefix) + v;
        secrets.add(a.headerValue);
        return a;
    }

    /** Logs in now (once); refused with a reason (never a value) when that fails. */
    public static RequestAuth login(LoginSpec spec, UnaryOperator<String> env, Secrets secrets, HttpClient client,
                                    VerifiedTarget target) throws AngioException {
        RequestAuth a = new RequestAuth("login-request " + spec.method() + " " + spec.path(), spec, env, secrets, client, target);
        a.logIn();
        return a;
    }

    /** What is used, without any value: "none", "header Authorization", "login-request POST /login". */
    public String describe() {
        return kind;
    }

    public Secrets secrets() {
        return secrets;
    }

    /** Adds the credential (if any) to a load request. */
    public void apply(HttpRequest.Builder b) {
        String n = headerName;
        String v = headerValue;
        if (n != null && v != null) b.setHeader(n, v);
    }

    /**
     * After a 401: logs in again, once per run. True when a new login happened (the caller may then go on);
     * false for no login type, after the one retry, or when the login failed.
     */
    public synchronized boolean onUnauthorized() {
        if (login == null || relogins >= 1) return false;
        relogins++;
        try {
            logIn();
            return true;
        } catch (AngioException e) {
            return false;
        }
    }

    public synchronized int logins() {
        return logins;
    }

    private synchronized void logIn() throws AngioException {
        String body = login.body() == null ? null : fill(login.body());
        HttpRequest.Builder b = HttpRequest.newBuilder(target.resolve(login.path())).timeout(LOGIN_TIMEOUT);
        if (body != null) b.header("Content-Type", login.contentType());
        b.method(login.method(), body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<byte[]> r;
        try {
            r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new AngioException("auth: the login request could not be sent (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AngioException("auth: the login was interrupted");
        }
        int st = r.statusCode();
        boolean ok = st >= 200 && st < 300 || (login.tokenFrom() == TokenFrom.COOKIE && st >= 300 && st < 400);
        if (!ok) throw new AngioException("auth: the login answered HTTP " + st + " (check the credentials' environment variables)");
        String name;
        String value;
        switch (login.tokenFrom()) {
            case COOKIE -> {
                List<String> pairs = new ArrayList<>();
                for (String c : r.headers().allValues("Set-Cookie")) {
                    String pair = c.split(";", 2)[0].strip();
                    if (pair.contains("=")) pairs.add(pair);
                }
                if (pairs.isEmpty()) throw new AngioException("auth: the login answered without a cookie");
                name = "Cookie";
                value = String.join("; ", pairs);
                for (String p : pairs) secrets.add(p.substring(p.indexOf('=') + 1));
            }
            case JSON -> {
                if (r.body().length > MAX_LOGIN_BODY) throw new AngioException("auth: the login answer is too large");
                String token;
                try {
                    JsonNode n = new ObjectMapper().readTree(r.body());
                    for (String part : login.tokenField().split("\\.")) n = n == null ? null : n.get(part);
                    token = n == null || !n.isValueNode() ? null : n.asText();
                } catch (IOException e) {
                    token = null;
                }
                if (token == null || token.isBlank()) {
                    throw new AngioException("auth: the login answer has no field " + login.tokenField());
                }
                secrets.add(token);
                name = login.sendHeader();
                value = (login.sendPrefix() == null ? "" : login.sendPrefix()) + token;
            }
            case HEADER -> {
                String token = r.headers().firstValue(login.tokenField()).orElse(null);
                if (token == null || token.isBlank()) throw new AngioException("auth: the login answer has no header " + login.tokenField());
                secrets.add(token);
                name = login.sendHeader();
                value = (login.sendPrefix() == null ? "" : login.sendPrefix()) + token;
            }
            default -> throw new IllegalStateException();
        }
        secrets.add(value);
        headerName = name;
        headerValue = value;
        logins++;
    }

    /** ${env:NAME} -> the variable's value (registered as a secret); refused when one is not set. */
    String fill(String template) throws AngioException {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String v = env.apply(m.group(1));
            if (v == null) throw new AngioException("auth: the environment variable " + m.group(1) + " is not set (used in the login body)");
            secrets.add(v);
            m.appendReplacement(out, Matcher.quoteReplacement(v));
        }
        m.appendTail(out);
        return out.toString();
    }

    @Override
    public String toString() {
        return "RequestAuth[" + kind + "]";
    }

    /** The values as a map for tests (names only). */
    Map<String, Boolean> state() {
        return Map.of("hasHeader", headerName != null, "relogged", relogins > 0);
    }
}
