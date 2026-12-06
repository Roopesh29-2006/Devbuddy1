package com.proofix.runner.angio;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * [SEC] Load may go to a host other than this machine only when its owner proved control of it:
 * <ol>
 *   <li>{@code devbuddy verify-host <url>} creates a random token for that host (kept in DevBuddy's data folder,
 *       one file per host; the same token is shown again until it is used);</li>
 *   <li>the owner publishes it at {@code https://<host>/.well-known/devbuddy-verify.txt};</li>
 *   <li>each run fetches that file over https (no redirects, no proxy, 10 s, at most 1 KB) and needs an exact
 *       match, AND the person passes {@code --i-own-this-host}.</li>
 * </ol>
 * Anything else is refused with a plain reason. http is never accepted for a remote host; the URL may carry no
 * user info, path, query or fragment. The token is not a secret (it is published), but it is never logged.
 */
public final class RemoteHostCheck {

    public static final String WELL_KNOWN = "/.well-known/devbuddy-verify.txt";
    public static final String FLAG = "--i-own-this-host";
    static final int MAX_BYTES = 1024;
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern TOKEN = Pattern.compile("devbuddy-verify-[0-9a-f]{32}");
    private static final Pattern HOST = Pattern.compile("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?|\\[[0-9a-f:.]+]");

    private final Path store;
    private final HttpClient client;

    /** {@code store}: the folder holding one token file per host. */
    public RemoteHostCheck(Path store) {
        this(store, HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY).build());
    }

    /** Tests give a client that trusts their own certificate. */
    public RemoteHostCheck(Path store, HttpClient client) {
        this.store = store;
        this.client = client;
    }

    /** The https base URL (scheme://host[:port]) when it is well formed, else a refusal. */
    public static URI parse(String url) throws AngioException {
        URI u;
        try {
            u = new URI(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        } catch (URISyntaxException e) {
            throw new AngioException("refused: the remote URL is not a valid URL");
        }
        if (!"https".equalsIgnoreCase(u.getScheme())) {
            throw new AngioException("refused: a remote host must use https:// (so the verify file cannot be faked on the way)");
        }
        if (u.getRawUserInfo() != null) throw new AngioException("refused: the remote URL must not contain user info");
        if (u.getHost() == null || !HOST.matcher(u.getHost().toLowerCase(Locale.ROOT)).matches()) {
            throw new AngioException("refused: the remote URL has no valid host");
        }
        if ((u.getRawPath() != null && !u.getRawPath().isEmpty()) || u.getRawQuery() != null || u.getRawFragment() != null) {
            throw new AngioException("refused: the remote URL must be https://host[:port] only (no path or query)");
        }
        return u;
    }

    /** The token for this host: the stored one, or a new random one (stored). */
    public String token(String url) throws AngioException {
        URI u = parse(url);
        Path f = file(u);
        try {
            if (Files.isRegularFile(f)) {
                String t = Files.readString(f, StandardCharsets.UTF_8).strip();
                if (TOKEN.matcher(t).matches()) return t;
            }
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            String t = "devbuddy-verify-" + HexFormat.of().formatHex(b);
            Files.createDirectories(store);
            Files.writeString(f, t + "\n", StandardCharsets.UTF_8);
            return t;
        } catch (IOException e) {
            throw new AngioException("the host token could not be stored in DevBuddy's data folder");
        }
    }

    /**
     * The verified base URL, or a refusal saying what is missing. Needs a stored token for the host, the
     * flag, and the published file matching it.
     */
    public URI verify(String url, boolean iOwnThisHost) throws AngioException {
        URI u = parse(url);
        Path f = file(u);
        String expected;
        try {
            expected = Files.isRegularFile(f) ? Files.readString(f, StandardCharsets.UTF_8).strip() : null;
        } catch (IOException e) {
            expected = null;
        }
        if (expected == null || !TOKEN.matcher(expected).matches()) {
            throw new AngioException("refused: " + u.getHost() + " was never set up for testing; run `devbuddy verify-host "
                    + u + "` and publish the token it shows at " + u + WELL_KNOWN);
        }
        if (!iOwnThisHost) {
            throw new AngioException("refused: sending load to " + u.getHost() + " needs " + FLAG
                    + " (you confirm you own it and may load-test it)");
        }
        String published = fetch(u);
        if (published == null) {
            throw new AngioException("refused: " + u + WELL_KNOWN + " could not be read (it must answer 200 over https, without a redirect)");
        }
        if (!published.strip().equals(expected)) {
            throw new AngioException("refused: the token at " + u + WELL_KNOWN + " does not match the one DevBuddy made for "
                    + u.getHost() + " (run `devbuddy verify-host " + u + "` to see it)");
        }
        // the host must not be this machine's loopback disguised by DNS: then attach mode is the honest mode
        try {
            for (InetAddress a : InetAddress.getAllByName(u.getHost().replace("[", "").replace("]", ""))) {
                if (a.isAnyLocalAddress()) throw new AngioException("refused: " + u.getHost() + " resolves to a wildcard address");
            }
        } catch (java.net.UnknownHostException e) {
            throw new AngioException("refused: " + u.getHost() + " does not resolve");
        }
        return u;
    }

    private String fetch(URI base) {
        try {
            HttpResponse<InputStream> r = client.send(HttpRequest.newBuilder(base.resolve(WELL_KNOWN)).timeout(TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                if (r.statusCode() != 200) return null;
                byte[] b = in.readNBytes(MAX_BYTES + 1);
                return b.length > MAX_BYTES ? null : new String(b, StandardCharsets.UTF_8);
            }
        } catch (IOException | IllegalArgumentException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** One file per host and port, with a safe name. */
    private Path file(URI u) {
        String name = u.getHost().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.-]", "_") + (u.getPort() > 0 ? "_" + u.getPort() : "");
        return store.resolve(name + ".token");
    }
}
