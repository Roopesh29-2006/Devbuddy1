package com.proofix.runner.angio;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * [SEC] The pinned OpenTelemetry Java agent. The same values are in
 * {@code tools/angio/otel-agent.properties}, which the download script reads
 * ({@code OtelAgentTest} fails if they drift apart). The SHA-256 was checked against both the
 * GitHub release-asset digest and Maven Central's {@code .sha256}. A jar is used only after
 * {@link #verify} accepts it: a regular file (not a link), the pinned size and the pinned hash.
 * The jar itself is never committed.
 */
public final class OtelAgent {
    private OtelAgent() {}

    public static final String VERSION = "2.33.1";
    public static final String URL = "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v"
            + VERSION + "/opentelemetry-javaagent.jar";
    public static final String SHA256 = "e43a270df53c6f423e0ab157be9c27ccc01d5dc3232e162fe54777573db2f149";
    public static final long SIZE = 26_507_624L;

    public static void verify(Path jar) throws AngioException {
        verify(jar, SHA256, SIZE);
    }

    static void verify(Path jar, String sha256, long size) throws AngioException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(jar, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new AngioException("refused: agent jar not found; run tools\\angio\\fetch-agent.ps1");
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
            throw new AngioException("refused: agent jar is not a regular file");
        }
        if (attrs.size() != size) throw new AngioException("refused: agent jar has the wrong size");
        String have;
        try {
            have = sha256(jar);
        } catch (IOException e) {
            throw new AngioException("refused: agent jar could not be read");
        }
        if (!have.equals(sha256)) {
            throw new AngioException("refused: agent jar SHA-256 does not match the pinned value");
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
