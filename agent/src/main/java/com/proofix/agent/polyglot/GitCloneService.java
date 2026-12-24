package com.proofix.agent.polyglot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Thread-safe real-time Git repository cloning and local directory opening service.
 *
 * <p>On Windows, if default {@code git clone} fails with an schannel / SSL untrusted root error,
 * automatically retries with {@code git -c http.sslBackend=openssl clone}. Never disables SSL verification.
 */
public final class GitCloneService {

    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");
    private static final Duration CLONE_TIMEOUT = Duration.ofMinutes(4);

    public record CloneResult(
            Path localPath,
            String source,
            boolean cloned,
            boolean usedOpenSslFallback,
            String branch,
            String commitSha,
            long durationMs) {}

    private final Path clonesRoot;

    public GitCloneService(Path clonesRoot) {
        this.clonesRoot = clonesRoot.toAbsolutePath().normalize();
    }

    public Path clonesRoot() {
        return clonesRoot;
    }

    /**
     * Clones a Git URL (HTTPS/SSH) into the managed clones directory with real-time progress,
     * or opens an existing local directory path directly.
     */
    public CloneResult cloneOrOpen(String rawSource, Consumer<String> progressListener) throws IOException {
        if (rawSource == null || rawSource.isBlank()) {
            throw new IOException("Repository URL or local directory path is required.");
        }
        String source = rawSource.trim();
        String refusal = refusal(source);
        if (refusal != null) throw new IllegalArgumentException(refusal);
        long t0 = System.nanoTime();

        if (!isGitUrl(source)) {
            Path local = Path.of(source).toAbsolutePath().normalize();
            if (!Files.isDirectory(local)) {
                throw new IOException("Local directory does not exist: " + local);
            }
            emit(progressListener, "Opened local repository: " + local);
            String sha = readGitInfo(local, "rev-parse", "--short", "HEAD");
            String branch = readGitInfo(local, "rev-parse", "--abbrev-ref", "HEAD");
            return new CloneResult(local, source, false, false, branch, sha, elapsedMs(t0));
        }

        Files.createDirectories(clonesRoot);
        String slug = slugFromUrl(source);
        String hash = shortHash(source + "-" + System.currentTimeMillis());
        Path targetDir = clonesRoot.resolve(slug + "-" + hash);

        emit(progressListener, "Cloning " + source + " ...");
        List<String> primaryCmd = List.of("git", "clone", "--depth", "1", "--progress", "--", source, targetDir.toString());
        ExecResult first = runGitClone(primaryCmd, progressListener);

        if (first.exitCode == 0) {
            emit(progressListener, "Clone complete: " + targetDir.getFileName());
            String sha = readGitInfo(targetDir, "rev-parse", "--short", "HEAD");
            String branch = readGitInfo(targetDir, "rev-parse", "--abbrev-ref", "HEAD");
            return new CloneResult(targetDir, source, true, false, branch, sha, elapsedMs(t0));
        }

        if (IS_WINDOWS && isSchannelSslFailure(first.output)) {
            emit(progressListener, "Windows schannel SSL check failed; retrying with OpenSSL backend (SSL verification stays enabled)...");
            deleteQuietly(targetDir);
            List<String> retryCmd = List.of(
                    "git", "-c", "http.sslBackend=openssl",
                    "clone", "--depth", "1", "--progress", "--", source, targetDir.toString());
            ExecResult second = runGitClone(retryCmd, progressListener);
            if (second.exitCode == 0) {
                emit(progressListener, "Clone complete via OpenSSL backend: " + targetDir.getFileName());
                String sha = readGitInfo(targetDir, "rev-parse", "--short", "HEAD");
                String branch = readGitInfo(targetDir, "rev-parse", "--abbrev-ref", "HEAD");
                return new CloneResult(targetDir, source, true, true, branch, sha, elapsedMs(t0));
            }
            deleteQuietly(targetDir);
            throw new IOException("Git clone failed even with OpenSSL backend (exit " + second.exitCode + "): "
                    + summarizeError(second.output));
        }

        deleteQuietly(targetDir);
        throw new IOException("Git clone failed (exit " + first.exitCode + "): " + summarizeError(first.output));
    }

    static final String ONLY_HTTPS_OR_SSH = "Only https:// and SSH addresses (git@host:org/repo or ssh://) can be cloned: "
            + "other kinds are not encrypted or can run or read things on this machine.";
    static final String NO_CREDENTIALS = "The address holds a user name, password or token. Use the plain address and let git's "
            + "own credential manager (or an SSH key) sign in, so nothing secret is shown or saved.";

    private static final Pattern SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*)://.*", Pattern.DOTALL);
    /** git's {@code helper::address} form, which runs a program. */
    private static final Pattern HELPER = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9+.-]*::.*", Pattern.DOTALL);
    /** SCP-like SSH syntax: git@github.com:org/repo.git */
    private static final Pattern SCP = Pattern.compile("^[a-zA-Z0-9_][a-zA-Z0-9._-]*@[a-zA-Z0-9][a-zA-Z0-9.-]*:.+$");

    /** An address git may clone: https:// or SSH. Everything else is a folder, or refused by {@link #refusal}. */
    public static boolean isGitUrl(String source) {
        if (source == null) return false;
        String s = source.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("ssh://") || SCP.matcher(s).matches();
    }

    /** [SEC] Why {@code source} must not be given to git, or null. Never repeats the address: it may hold a secret. */
    public static String refusal(String source) {
        String s = source == null ? "" : source.trim();
        if (HELPER.matcher(s).matches()) return ONLY_HTTPS_OR_SSH;
        if (!SCHEME.matcher(s).matches()) return null;
        if (!isGitUrl(s)) return ONLY_HTTPS_OR_SSH;
        String authority = s.substring(s.indexOf("://") + 3).split("[/?#\\\\]", 2)[0];
        int at = authority.lastIndexOf('@');
        if (at < 0) return null;
        boolean https = s.toLowerCase(Locale.ROOT).startsWith("https://");
        return https || authority.substring(0, at).contains(":") ? NO_CREDENTIALS : null; // ssh://git@host names a user only
    }

    public static boolean isSchannelSslFailure(String output) {
        if (output == null || output.isBlank()) return false;
        String lower = output.toLowerCase(Locale.ROOT);
        return lower.contains("schannel")
                || lower.contains("sec_e_untrusted_root")
                || lower.contains("crypt_e_no_revocation_check")
                || lower.contains("crypt_e_revocation_offline")
                || lower.contains("ssl certificate problem")
                || lower.contains("unable to get local issuer certificate")
                || lower.contains("initializesecuritycontext");
    }

    public static String slugFromUrl(String url) {
        String s = url.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf(':'));
        String tail = slash >= 0 && slash + 1 < s.length() ? s.substring(slash + 1) : "repo";
        String clean = tail.replaceAll("[^a-zA-Z0-9._-]", "-");
        if (clean.isBlank() || clean.equals(".") || clean.equals("..")) return "repo";
        return clean.length() > 40 ? clean.substring(0, 40) : clean;
    }

    private record ExecResult(int exitCode, String output) {}

    private static ExecResult runGitClone(List<String> command, Consumer<String> progressListener) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_ALLOW_PROTOCOL", "https:ssh"); // a redirect or a rewritten address follows the same rule
        Process proc = pb.start();

        StringBuilder allOutput = new StringBuilder();
        Thread reader = Thread.ofVirtual().name("git-clone-reader").start(() -> {
            try (InputStream in = proc.getInputStream()) {
                StringBuilder line = new StringBuilder();
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                    for (int i = 0; i < chunk.length(); i++) {
                        char c = chunk.charAt(i);
                        if (c == '\r' || c == '\n') {
                            String text = line.toString().trim();
                            if (!text.isEmpty()) {
                                allOutput.append(text).append('\n');
                                emit(progressListener, text);
                            }
                            line.setLength(0);
                        } else {
                            line.append(c);
                        }
                    }
                }
                String tail = line.toString().trim();
                if (!tail.isEmpty()) {
                    allOutput.append(tail).append('\n');
                    emit(progressListener, tail);
                }
            } catch (IOException ignored) {
                // process closed
            }
        });

        try {
            boolean finished = proc.waitFor(CLONE_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                reader.join(2000);
                return new ExecResult(-1, allOutput + "\nTimed out after " + CLONE_TIMEOUT.toMinutes() + " minutes.");
            }
            reader.join(2000);
            return new ExecResult(proc.exitValue(), allOutput.toString());
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Git clone interrupted", e);
        }
    }

    private static String readGitInfo(Path repoDir, String... gitArgs) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("git");
            cmd.addAll(List.of(gitArgs));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(repoDir.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] bytes = p.getInputStream().readAllBytes();
            boolean ok = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
            return ok ? new String(bytes, StandardCharsets.UTF_8).trim() : "";
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return "";
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
            });
        } catch (IOException ignored) {
            // best effort cleanup
        }
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String summarizeError(String output) {
        if (output == null || output.isBlank()) return "unknown git error";
        String[] lines = output.strip().split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty()) return l.length() > 240 ? l.substring(0, 240) : l;
        }
        return "unknown git error";
    }

    private static void emit(Consumer<String> listener, String line) {
        if (listener == null || line == null || line.isBlank()) return;
        try {
            listener.accept(line);
        } catch (RuntimeException ignored) {
            // never let listener break cloning
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
