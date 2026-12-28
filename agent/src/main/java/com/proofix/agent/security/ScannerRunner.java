package com.proofix.agent.security;

import com.proofix.agent.app.RealAppLauncher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * Runs one scanner program: no shell, exactly the environment given, a time limit. Its output is kept in memory only,
 * never written to disk (a scanner's report can hold a secret). Tests use a stand-in.
 */
public interface ScannerRunner {

    /** {@code errors}: what the program wrote to its error stream; it may hold anything, so never show it. */
    record Output(int code, String out, String errors) {}

    Output run(List<String> words, Map<String, String> env, Path dir, Duration limit) throws ScanException;

    int MAX_OUTPUT = 64 * 1024 * 1024;

    ScannerRunner REAL = (words, env, dir, limit) -> {
        ProcessBuilder b = new ProcessBuilder(words).directory(dir.toFile());
        b.environment().clear();
        b.environment().putAll(env);
        Process p;
        try {
            p = b.start();
        } catch (IOException e) {
            throw new ScanException("the scanner could not be started");
        }
        try {
            p.getOutputStream().close();
            CompletableFuture<String> out = read(p.getInputStream());
            CompletableFuture<String> errors = read(p.getErrorStream());
            if (!p.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new ScanException("the scanner did not finish in " + limit.toSeconds() + " s");
            }
            return new Output(p.exitValue(), out.join(), errors.join());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScanException("interrupted");
        } catch (IOException | CompletionException e) {
            throw new ScanException("the scanner's answer could not be read");
        } finally {
            if (p.isAlive()) RealAppLauncher.of(p).stop(Duration.ZERO);
        }
    };

    private static CompletableFuture<String> read(InputStream in) {
        return CompletableFuture.supplyAsync(() -> {
            try (in) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                byte[] buf = new byte[1 << 16];
                boolean tooBig = false;
                int n;
                while ((n = in.read(buf)) > 0) { // read to the end even when too big, so the program is never blocked
                    if (all.size() + n > MAX_OUTPUT) tooBig = true;
                    else all.write(buf, 0, n);
                }
                if (tooBig) throw new IOException("output too large");
                return all.toString(StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, r -> Thread.ofVirtual().start(r));
    }
}
