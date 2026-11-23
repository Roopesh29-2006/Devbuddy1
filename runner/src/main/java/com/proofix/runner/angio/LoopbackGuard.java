package com.proofix.runner.angio;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * [SEC] The angiogram only sends load to this machine. A target is allowed when its host is
 * literally {@code localhost}, {@code 127.0.0.1} or {@code [::1]} AND every address that host
 * resolves to is a loopback address. Scheme http or https, no user info. There is no override.
 * The load generator also never follows redirects and never uses a proxy, so a response cannot
 * send the traffic anywhere else.
 */
public final class LoopbackGuard {
    private LoopbackGuard() {}

    /** Hosts as {@link URI#getHost()} returns them (IPv6 literals keep their brackets). */
    static final Set<String> ALLOWED_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    /** Resolves a host name to its addresses (a seam for tests). */
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final Resolver SYSTEM = InetAddress::getAllByName;

    /** The parsed base URL when it is a loopback target; otherwise a refusal naming the rule. */
    public static URI check(String baseUrl) throws AngioException {
        return check(baseUrl, SYSTEM);
    }

    static URI check(String baseUrl, Resolver resolver) throws AngioException {
        URI uri;
        try {
            uri = new URI(baseUrl);
        } catch (URISyntaxException e) {
            throw new AngioException("refused: the base URL is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new AngioException("refused: only http and https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) {
            throw new AngioException("refused: the base URL must not contain user info");
        }
        String host = uri.getHost();
        if (host == null || !ALLOWED_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
            throw new AngioException("refused: load is only sent to this machine (localhost, 127.0.0.1 or [::1]); got "
                    + (host == null ? "no host" : host));
        }
        String bare = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(bare);
        } catch (UnknownHostException e) {
            throw new AngioException("refused: " + host + " does not resolve");
        }
        if (addresses.length == 0) throw new AngioException("refused: " + host + " does not resolve");
        for (InetAddress a : addresses) {
            if (!a.isLoopbackAddress()) {
                throw new AngioException("refused: " + host + " resolves to a non-loopback address");
            }
        }
        return uri;
    }
}
