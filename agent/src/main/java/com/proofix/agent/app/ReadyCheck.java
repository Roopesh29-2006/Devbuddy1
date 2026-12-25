package com.proofix.agent.app;

import com.proofix.agent.Thresholds;
import com.proofix.agent.model.RetryingLlm;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * When the app counts as up: with a health URL ({@code need2xx}), a 2xx answer from it; otherwise (the
 * log-line fallback) any HTTP answer from base-url + ready path. When a ready-log text is given, a line of
 * this start's output must also contain it (the log file holds every start
 * of the chat, so only what was written after this start began counts). Polled every
 * {@link Thresholds#APP_READY_POLL} until the timeout; this is the only waiting DevBuddy does for the
 * app. Base URLs are loopback only (checked by the options).
 */
public final class ReadyCheck {
    private ReadyCheck() {}

    public enum Outcome { READY, EXITED, TIMED_OUT }

    /** One look: does the app answer HTTP at {@code url}? */
    public static boolean answers(String url) {
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Thresholds.APP_PROBE_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            c.send(HttpRequest.newBuilder(URI.create(url)).timeout(Thresholds.APP_PROBE_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** One look: does {@code url} answer 2xx (redirects are not followed, so a login redirect is not "up")? */
    public static boolean healthy(String url) {
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Thresholds.APP_PROBE_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            int s = c.send(HttpRequest.newBuilder(URI.create(url)).timeout(Thresholds.APP_PROBE_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
            return s >= 200 && s < 300;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** True when something already listens on the base URL's port (then DevBuddy starts nothing). */
    public static boolean portBusy(String baseUrl) {
        URI u = URI.create(baseUrl);
        int port = u.getPort() > 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
        String host = u.getHost() == null ? "127.0.0.1" : u.getHost().replace("[", "").replace("]", "");
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), (int) Thresholds.PORT_CHECK_TIMEOUT.toMillis());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Waits until the app is ready, has exited, or {@code timeout} passed (the whole log counts). */
    public static Outcome await(AppProcess app, String url, String logText, Path log, Duration timeout, Clock clock,
                                RetryingLlm.Sleeper sleeper) {
        return await(app, url, logText, log, 0, timeout, clock, sleeper);
    }

    /**
     * Waits until the app is ready, has exited, or {@code timeout} passed. Only the log from byte {@code from}
     * on (what this start wrote) can hold the ready text.
     */
    public static Outcome await(AppProcess app, String url, String logText, Path log, long from, Duration timeout, Clock clock,
                                RetryingLlm.Sleeper sleeper) {
        return await(app, url, false, logText, log, from, timeout, clock, sleeper);
    }

    /** {@code need2xx}: the URL is a health page that must answer 2xx (not just answer). */
    public static Outcome await(AppProcess app, String url, boolean need2xx, String logText, Path log, long from, Duration timeout,
                                Clock clock, RetryingLlm.Sleeper sleeper) {
        Instant end = clock.instant().plus(timeout);
        while (true) {
            if (!app.isAlive()) return Outcome.EXITED;
            if ((need2xx ? healthy(url) : answers(url)) && (logText == null || logHas(log, logText, from))) return Outcome.READY;
            if (!clock.instant().isBefore(end)) return Outcome.TIMED_OUT;
            try {
                sleeper.sleep(Thresholds.APP_READY_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Outcome.TIMED_OUT;
            }
        }
    }

    static boolean logHas(Path log, String text) {
        return logHas(log, text, 0);
    }

    /** True when the log, from byte {@code from} on, contains {@code text}. */
    static boolean logHas(Path log, String text, long from) {
        if (!Files.isRegularFile(log)) return false;
        try (java.nio.channels.SeekableByteChannel ch = Files.newByteChannel(log)) {
            long size = ch.size();
            if (size <= from) return false;
            ch.position(Math.max(0, from));
            java.io.InputStream in = java.nio.channels.Channels.newInputStream(ch);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).contains(text);
        } catch (IOException e) {
            return false;
        }
    }

    /** The log's size now (0 when it does not exist yet): where the next start's output begins. */
    public static long size(Path log) {
        try {
            return Files.isRegularFile(log) ? Files.size(log) : 0;
        } catch (IOException e) {
            return 0;
        }
    }
}
