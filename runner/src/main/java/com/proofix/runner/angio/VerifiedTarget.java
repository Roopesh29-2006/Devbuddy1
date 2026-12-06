package com.proofix.runner.angio;

import java.net.URI;

/**
 * [SEC] The only way to name where load goes: either this machine ({@link LoopbackGuard}) or a remote host whose
 * owner proved control of it ({@link RemoteHostCheck#verify}). The constructor is private, so a load generator
 * that takes a {@code VerifiedTarget} cannot be pointed anywhere else.
 */
public final class VerifiedTarget {

    public enum Kind { LOOPBACK, REMOTE }

    private final URI base;
    private final Kind kind;

    private VerifiedTarget(URI base, Kind kind) {
        this.base = base;
        this.kind = kind;
    }

    /** A target on this machine (refused unless loopback). */
    public static VerifiedTarget loopback(String baseUrl) throws AngioException {
        URI u = LoopbackGuard.check(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        if (u.getRawPath() != null && !u.getRawPath().isEmpty() || u.getRawQuery() != null) {
            throw new AngioException("the base URL must be scheme://host:port only (no path or query)");
        }
        return new VerifiedTarget(u, Kind.LOOPBACK);
    }

    /** A remote host, verified now (token file + the owner's flag). */
    public static VerifiedTarget remote(RemoteHostCheck check, String url, boolean iOwnThisHost) throws AngioException {
        return new VerifiedTarget(check.verify(url, iOwnThisHost), Kind.REMOTE);
    }

    public URI base() {
        return base;
    }

    public Kind kind() {
        return kind;
    }

    /** base + path (and query); the result keeps the verified scheme, host and port. */
    public URI resolve(String pathAndQuery) throws AngioException {
        if (pathAndQuery == null || !pathAndQuery.startsWith("/") || pathAndQuery.startsWith("//")) {
            throw new AngioException("a page path must start with a single /");
        }
        URI u;
        try {
            u = URI.create(base + pathAndQuery);
        } catch (IllegalArgumentException e) {
            throw new AngioException("a page path is not a valid URL path");
        }
        if (!base.getHost().equalsIgnoreCase(u.getHost()) || base.getPort() != u.getPort()
                || !base.getScheme().equalsIgnoreCase(u.getScheme()) || u.getRawUserInfo() != null) {
            throw new AngioException("refused: a page path may not change the host");
        }
        return u;
    }

    @Override
    public String toString() {
        return kind + " " + base.getHost();
    }
}
